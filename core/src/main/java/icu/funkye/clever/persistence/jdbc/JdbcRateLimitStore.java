package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.ratelimit.RateLimitAlgorithm;
import icu.funkye.clever.ratelimit.RateLimitResult;
import icu.funkye.clever.ratelimit.RateLimitStore;

import javax.sql.DataSource;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.UUID;

/** Portable JDBC implementation of exact distributed rate-limit algorithms across Clever replicas. */
public final class JdbcRateLimitStore implements RateLimitStore {
    private static final long TOKEN_MICROS = 1_000_000L;
    private static final int MAX_LIMIT = 10_000_000;
    private static final long MAX_PERIOD_MILLIS = 86_400_000L;

    private final DataSource dataSource;

    public JdbcRateLimitStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public RateLimitResult acquire(
            String policyId, String scopeHash, long windowStartEpochSecond, long resetAtEpochSecond, int limit)
            throws Exception {
        validateFixed(policyId, scopeHash, windowStartEpochSecond, resetAtEpochSecond, limit);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                RateLimitResult result = acquireFixedInTransaction(
                        connection, policyId, scopeHash, windowStartEpochSecond, resetAtEpochSecond, limit);
                connection.commit();
                return result;
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public RateLimitResult acquire(
            String policyId,
            String scopeHash,
            long nowEpochMilli,
            int limit,
            long periodMillis,
            RateLimitAlgorithm algorithm)
            throws Exception {
        return acquire(policyId, scopeHash, nowEpochMilli, limit, periodMillis, limit, algorithm);
    }

    @Override
    public RateLimitResult acquire(
            String policyId,
            String scopeHash,
            long nowEpochMilli,
            int limit,
            long periodMillis,
            int burst,
            RateLimitAlgorithm algorithm)
            throws Exception {
        validateAlgorithm(policyId, scopeHash, nowEpochMilli, limit, periodMillis, burst, algorithm);
        if (algorithm == RateLimitAlgorithm.FIXED_WINDOW) {
            long nowSeconds = Math.floorDiv(nowEpochMilli, 1000L);
            long periodSeconds = periodMillis / 1000L;
            long windowStart = Math.floorDiv(nowSeconds, periodSeconds) * periodSeconds;
            return acquire(policyId, scopeHash, windowStart, Math.addExact(windowStart, periodSeconds), limit);
        }

        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                RateLimitResult result =
                        switch (algorithm) {
                            case SLIDING_WINDOW ->
                                acquireSlidingInTransaction(
                                        connection, policyId, scopeHash, nowEpochMilli, limit, periodMillis);
                            case TOKEN_BUCKET ->
                                acquireTokenBucketInTransaction(
                                        connection, policyId, scopeHash, nowEpochMilli, limit, periodMillis, burst);
                            case FIXED_WINDOW ->
                                throw new IllegalStateException("fixed window dispatched unexpectedly");
                        };
                connection.commit();
                return result;
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static RateLimitResult acquireFixedInTransaction(
            Connection connection, String policyId, String scopeHash, long windowStart, long resetAt, int limit)
            throws SQLException {
        if (incrementIfAllowed(connection, policyId, scopeHash, windowStart, resetAt, limit) == 1) {
            return allowed(readCount(connection, policyId, scopeHash, windowStart), resetAt, limit);
        }

        Long existing = readCount(connection, policyId, scopeHash, windowStart);
        if (existing != null) {
            if (existing < limit
                    && incrementIfAllowed(connection, policyId, scopeHash, windowStart, resetAt, limit) == 1) {
                return allowed(readCount(connection, policyId, scopeHash, windowStart), resetAt, limit);
            }
            return new RateLimitResult(false, 0, resetAt);
        }

        Savepoint savepoint = connection.setSavepoint();
        try {
            insertFirst(connection, policyId, scopeHash, windowStart, resetAt);
            return new RateLimitResult(true, Math.max(0, limit - 1L), resetAt);
        } catch (SQLException insertFailure) {
            connection.rollback(savepoint);
            if (incrementIfAllowed(connection, policyId, scopeHash, windowStart, resetAt, limit) == 1) {
                return allowed(readCount(connection, policyId, scopeHash, windowStart), resetAt, limit);
            }
            existing = readCount(connection, policyId, scopeHash, windowStart);
            if (existing != null) return new RateLimitResult(false, 0, resetAt);
            throw insertFailure;
        }
    }

    private static RateLimitResult acquireSlidingInTransaction(
            Connection connection, String policyId, String scopeHash, long nowMillis, int limit, long periodMillis)
            throws SQLException {
        long expiresAt = toEpochSecondCeil(Math.addExact(nowMillis, Math.multiplyExact(periodMillis, 2L)));
        lockState(connection, policyId, scopeHash, RateLimitAlgorithm.SLIDING_WINDOW, 0L, nowMillis, expiresAt);

        long cutoff = nowMillis - periodMillis;
        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM clever_rate_limit_event
                 WHERE policy_id=? AND scope_hash=? AND occurred_at <= ?
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            statement.setLong(3, cutoff);
            statement.executeUpdate();
        }

        WindowStats stats = readSlidingStats(connection, policyId, scopeHash);
        if (stats.count() >= limit) {
            long resetMillis = stats.earliestMillis() == null
                    ? Math.addExact(nowMillis, periodMillis)
                    : Math.addExact(stats.earliestMillis(), periodMillis);
            touchState(connection, policyId, scopeHash, 0L, nowMillis, expiresAt);
            return new RateLimitResult(false, 0, toEpochSecondCeil(resetMillis));
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO clever_rate_limit_event
                  (policy_id,scope_hash,event_id,occurred_at,expires_at)
                VALUES (?,?,?,?,?)
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            statement.setString(3, UUID.randomUUID().toString());
            statement.setLong(4, nowMillis);
            statement.setLong(5, expiresAt);
            statement.executeUpdate();
        }
        long count = stats.count() + 1L;
        long earliest = stats.earliestMillis() == null ? nowMillis : stats.earliestMillis();
        touchState(connection, policyId, scopeHash, 0L, nowMillis, expiresAt);
        return new RateLimitResult(
                true, Math.max(0, limit - count), toEpochSecondCeil(Math.addExact(earliest, periodMillis)));
    }

    private static RateLimitResult acquireTokenBucketInTransaction(
            Connection connection,
            String policyId,
            String scopeHash,
            long nowMillis,
            int rate,
            long periodMillis,
            int burst)
            throws SQLException {
        long capacityMicros = Math.multiplyExact((long) burst, TOKEN_MICROS);
        long rateMicros = Math.multiplyExact((long) rate, TOKEN_MICROS);
        long expiresAt = toEpochSecondCeil(Math.addExact(nowMillis, Math.multiplyExact(periodMillis, 2L)));
        State state = lockState(
                connection, policyId, scopeHash, RateLimitAlgorithm.TOKEN_BUCKET, capacityMicros, nowMillis, expiresAt);

        long elapsed = Math.max(0L, nowMillis - state.lastRefillAt());
        long refill = scaledFloor(elapsed, rateMicros, periodMillis);
        long available = Math.min(capacityMicros, saturatedAdd(state.balanceMicros(), refill));

        if (available < TOKEN_MICROS) {
            long needed = TOKEN_MICROS - available;
            long waitMillis = scaledCeil(needed, periodMillis, rateMicros);
            touchState(connection, policyId, scopeHash, available, nowMillis, expiresAt);
            return new RateLimitResult(false, 0, toEpochSecondCeil(Math.addExact(nowMillis, waitMillis)));
        }

        long remainingMicros = available - TOKEN_MICROS;
        touchState(connection, policyId, scopeHash, remainingMicros, nowMillis, expiresAt);
        long missingToFull = capacityMicros - remainingMicros;
        long refillToFullMillis = scaledCeil(missingToFull, periodMillis, rateMicros);
        return new RateLimitResult(
                true,
                Math.floorDiv(remainingMicros, TOKEN_MICROS),
                toEpochSecondCeil(Math.addExact(nowMillis, refillToFullMillis)));
    }

    private static State lockState(
            Connection connection,
            String policyId,
            String scopeHash,
            RateLimitAlgorithm algorithm,
            long initialBalanceMicros,
            long nowMillis,
            long expiresAt)
            throws SQLException {
        State existing = selectStateForUpdate(connection, policyId, scopeHash);
        if (existing == null) {
            Savepoint savepoint = connection.setSavepoint();
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO clever_rate_limit_state
                          (policy_id,scope_hash,algorithm,balance_micros,last_refill_at,expires_at)
                        VALUES (?,?,?,?,?,?)
                        """)) {
                    statement.setString(1, policyId);
                    statement.setString(2, scopeHash);
                    statement.setString(3, algorithm.wireName());
                    statement.setLong(4, initialBalanceMicros);
                    statement.setLong(5, nowMillis);
                    statement.setLong(6, expiresAt);
                    statement.executeUpdate();
                }
            } catch (SQLException race) {
                connection.rollback(savepoint);
            }
            existing = selectStateForUpdate(connection, policyId, scopeHash);
        }
        if (existing == null) throw new SQLException("rate-limit state row could not be created");
        if (!existing.algorithm().equals(algorithm.wireName())) {
            throw new SQLException("rate-limit state algorithm mismatch");
        }
        return existing;
    }

    private static State selectStateForUpdate(Connection connection, String policyId, String scopeHash)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT algorithm,balance_micros,last_refill_at
                  FROM clever_rate_limit_state
                 WHERE policy_id=? AND scope_hash=?
                 FOR UPDATE
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                return new State(rows.getString(1), rows.getLong(2), rows.getLong(3));
            }
        }
    }

    private static void touchState(
            Connection connection,
            String policyId,
            String scopeHash,
            long balanceMicros,
            long lastRefillAt,
            long expiresAt)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_rate_limit_state
                   SET balance_micros=?, last_refill_at=?, expires_at=?
                 WHERE policy_id=? AND scope_hash=?
                """)) {
            statement.setLong(1, balanceMicros);
            statement.setLong(2, lastRefillAt);
            statement.setLong(3, expiresAt);
            statement.setString(4, policyId);
            statement.setString(5, scopeHash);
            if (statement.executeUpdate() != 1) throw new SQLException("rate-limit state disappeared");
        }
    }

    private static WindowStats readSlidingStats(Connection connection, String policyId, String scopeHash)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT COUNT(*), MIN(occurred_at)
                  FROM clever_rate_limit_event
                 WHERE policy_id=? AND scope_hash=?
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return new WindowStats(0L, null);
                long count = rows.getLong(1);
                long earliest = rows.getLong(2);
                return new WindowStats(count, rows.wasNull() ? null : earliest);
            }
        }
    }

    private static int incrementIfAllowed(
            Connection connection, String policyId, String scopeHash, long windowStart, long resetAt, int limit)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_rate_limit_window
                   SET request_count=request_count+1, expires_at=?
                 WHERE policy_id=? AND scope_hash=? AND window_start=? AND request_count < ?
                """)) {
            statement.setLong(1, resetAt);
            statement.setString(2, policyId);
            statement.setString(3, scopeHash);
            statement.setLong(4, windowStart);
            statement.setLong(5, limit);
            return statement.executeUpdate();
        }
    }

    private static void insertFirst(
            Connection connection, String policyId, String scopeHash, long windowStart, long resetAt)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO clever_rate_limit_window
                  (policy_id,scope_hash,window_start,request_count,expires_at)
                VALUES (?,?,?,?,?)
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            statement.setLong(3, windowStart);
            statement.setLong(4, 1L);
            statement.setLong(5, resetAt);
            statement.executeUpdate();
        }
    }

    private static Long readCount(Connection connection, String policyId, String scopeHash, long windowStart)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT request_count FROM clever_rate_limit_window
                 WHERE policy_id=? AND scope_hash=? AND window_start=?
                """)) {
            statement.setString(1, policyId);
            statement.setString(2, scopeHash);
            statement.setLong(3, windowStart);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }

    @Override
    public int deleteExpired(long nowEpochSecond) throws Exception {
        if (nowEpochSecond <= 0) throw new IllegalArgumentException("rate-limit cleanup time must be positive");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                int deleted = deleteExpired(connection, "clever_rate_limit_event", nowEpochSecond);
                deleted += deleteExpired(connection, "clever_rate_limit_state", nowEpochSecond);
                deleted += deleteExpired(connection, "clever_rate_limit_window", nowEpochSecond);
                connection.commit();
                return deleted;
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static int deleteExpired(Connection connection, String table, long nowEpochSecond) throws SQLException {
        try (PreparedStatement statement =
                connection.prepareStatement("DELETE FROM " + table + " WHERE expires_at <= ?")) {
            statement.setLong(1, nowEpochSecond);
            return statement.executeUpdate();
        }
    }

    private static RateLimitResult allowed(Long count, long resetAt, int limit) {
        if (count == null || count < 1)
            throw new IllegalStateException("rate-limit counter disappeared during transaction");
        return new RateLimitResult(true, Math.max(0, limit - count), resetAt);
    }

    private static void validateFixed(String policyId, String scopeHash, long windowStart, long resetAt, int limit) {
        validateIdentity(policyId, scopeHash);
        if (windowStart < 0 || resetAt <= windowStart) throw new IllegalArgumentException("invalid rate-limit window");
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("rate-limit limit is out of range");
    }

    private static void validateAlgorithm(
            String policyId,
            String scopeHash,
            long nowMillis,
            int limit,
            long periodMillis,
            int burst,
            RateLimitAlgorithm algorithm) {
        validateIdentity(policyId, scopeHash);
        if (nowMillis <= 0) throw new IllegalArgumentException("rate-limit time must be positive");
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("rate-limit limit is out of range");
        if (burst < 1 || burst > MAX_LIMIT) throw new IllegalArgumentException("rate-limit burst is out of range");
        if (periodMillis < 1000 || periodMillis > MAX_PERIOD_MILLIS || periodMillis % 1000 != 0) {
            throw new IllegalArgumentException("rate-limit period must be whole seconds between 1 second and 1 day");
        }
        if (algorithm == null) throw new IllegalArgumentException("rate-limit algorithm is required");
    }

    private static void validateIdentity(String policyId, String scopeHash) {
        if (policyId == null
                || policyId.isBlank()
                || policyId.length() > 128
                || !policyId.matches("[A-Za-z0-9._:-]+")) {
            throw new IllegalArgumentException("invalid rate-limit policy id");
        }
        if (scopeHash == null || !scopeHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("rate-limit scope hash must be lowercase SHA-256 hex");
        }
    }

    private static long toEpochSecondCeil(long epochMillis) {
        return Math.floorDiv(Math.addExact(epochMillis, 999L), 1000L);
    }

    private static long scaledFloor(long left, long right, long divisor) {
        if (left < 0 || right < 0 || divisor <= 0) throw new IllegalArgumentException("positive scaling required");
        return BigInteger.valueOf(left)
                .multiply(BigInteger.valueOf(right))
                .divide(BigInteger.valueOf(divisor))
                .longValueExact();
    }

    private static long scaledCeil(long left, long right, long divisor) {
        if (left < 0 || right < 0 || divisor <= 0) throw new IllegalArgumentException("positive scaling required");
        if (left == 0 || right == 0) return 0L;
        BigInteger numerator = BigInteger.valueOf(left).multiply(BigInteger.valueOf(right));
        BigInteger denominator = BigInteger.valueOf(divisor);
        return numerator
                .add(denominator)
                .subtract(BigInteger.ONE)
                .divide(denominator)
                .longValueExact();
    }

    private static long saturatedAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }

    private record State(String algorithm, long balanceMicros, long lastRefillAt) {}

    private record WindowStats(long count, Long earliestMillis) {}
}
