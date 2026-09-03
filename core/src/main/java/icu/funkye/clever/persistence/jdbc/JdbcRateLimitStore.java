package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.ratelimit.RateLimitResult;
import icu.funkye.clever.ratelimit.RateLimitStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Savepoint;
import java.sql.SQLException;
import javax.sql.DataSource;

/** Portable JDBC implementation of exact fixed-window counters across Clever replicas. */
public final class JdbcRateLimitStore implements RateLimitStore {
    private final DataSource dataSource;

    public JdbcRateLimitStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public RateLimitResult acquire(String policyId, String scopeHash, long windowStartEpochSecond,
                                   long resetAtEpochSecond, int limit) throws Exception {
        validate(policyId, scopeHash, windowStartEpochSecond, resetAtEpochSecond, limit);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                RateLimitResult result = acquireInTransaction(connection, policyId, scopeHash,
                        windowStartEpochSecond, resetAtEpochSecond, limit);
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

    private static RateLimitResult acquireInTransaction(Connection connection, String policyId, String scopeHash,
                                                        long windowStart, long resetAt, int limit) throws SQLException {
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
            // PostgreSQL marks a transaction failed after a uniqueness error. Roll back to a savepoint before
            // inspecting the row that a concurrent replica inserted, then retry the same atomic increment.
            connection.rollback(savepoint);
            if (incrementIfAllowed(connection, policyId, scopeHash, windowStart, resetAt, limit) == 1) {
                return allowed(readCount(connection, policyId, scopeHash, windowStart), resetAt, limit);
            }
            existing = readCount(connection, policyId, scopeHash, windowStart);
            if (existing != null) return new RateLimitResult(false, 0, resetAt);
            // The failed INSERT was not a first-writer race; preserve the real database error.
            throw insertFailure;
        }
    }

    private static int incrementIfAllowed(Connection connection, String policyId, String scopeHash,
                                          long windowStart, long resetAt, int limit) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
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

    private static void insertFirst(Connection connection, String policyId, String scopeHash,
                                    long windowStart, long resetAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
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
        try (PreparedStatement statement = connection.prepareStatement("""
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
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM clever_rate_limit_window WHERE expires_at <= ?")) {
            statement.setLong(1, nowEpochSecond);
            return statement.executeUpdate();
        }
    }

    private static RateLimitResult allowed(Long count, long resetAt, int limit) {
        if (count == null || count < 1) throw new IllegalStateException("rate-limit counter disappeared during transaction");
        return new RateLimitResult(true, Math.max(0, limit - count), resetAt);
    }

    private static void validate(String policyId, String scopeHash, long windowStart, long resetAt, int limit) {
        if (policyId == null || policyId.isBlank() || policyId.length() > 128
                || !policyId.matches("[A-Za-z0-9._:-]+")) {
            throw new IllegalArgumentException("invalid rate-limit policy id");
        }
        if (scopeHash == null || !scopeHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("rate-limit scope hash must be lowercase SHA-256 hex");
        }
        if (windowStart < 0 || resetAt <= windowStart) throw new IllegalArgumentException("invalid rate-limit window");
        if (limit < 1) throw new IllegalArgumentException("rate-limit limit must be positive");
    }
}
