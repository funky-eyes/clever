package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.LoginProtectionStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/** JDBC login lockout store. The clever_user row is the durable mutex shared by all replicas. */
public final class JdbcLoginProtectionStore implements LoginProtectionStore {
    private final DataSource dataSource;

    public JdbcLoginProtectionStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public boolean isLocked(String userId, long nowEpochMillis) throws Exception {
        requireUserId(userId);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement =
                        connection.prepareStatement("SELECT locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getLong(1) > nowEpochMillis;
            }
        }
    }

    @Override
    public LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis)
            throws Exception {
        requireUserId(userId);
        if (maxFailedAttempts < 1) throw new IllegalArgumentException("maxFailedAttempts must be positive");
        if (lockoutMillis <= 0) throw new IllegalArgumentException("lockoutMillis must be positive");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!lockUser(connection, userId)) {
                    connection.rollback();
                    return new LoginFailure(maxFailedAttempts, Math.addExact(nowEpochMillis, lockoutMillis));
                }
                FailureState current = state(connection, userId);
                if (current != null && current.lockedUntil > nowEpochMillis) {
                    connection.commit();
                    return new LoginFailure(current.failedCount, current.lockedUntil);
                }
                int nextCount;
                if (current == null || current.lockedUntil > 0) {
                    nextCount = 1;
                } else {
                    nextCount = Math.min(maxFailedAttempts, Math.addExact(current.failedCount, 1));
                }
                long lockedUntil = nextCount >= maxFailedAttempts ? Math.addExact(nowEpochMillis, lockoutMillis) : 0L;
                if (current == null) insert(connection, userId, nextCount, lockedUntil, nowEpochMillis);
                else update(connection, userId, nextCount, lockedUntil, nowEpochMillis);
                connection.commit();
                return new LoginFailure(nextCount, lockedUntil);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLoginProtectionStore.java:61", e);
                rollbackQuietly(connection);
                throw e;
            }
        }
    }

    @Override
    public boolean acceptSuccess(String userId, long nowEpochMillis) throws Exception {
        return acceptSuccessDecision(userId, nowEpochMillis) == SuccessDecision.ACCEPTED;
    }

    @Override
    public SuccessDecision acceptSuccessDecision(String userId, long nowEpochMillis) throws Exception {
        requireUserId(userId);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (!lockUser(connection, userId)) {
                    connection.rollback();
                    return SuccessDecision.REJECTED;
                }
                FailureState current = state(connection, userId);
                if (current != null && current.lockedUntil > nowEpochMillis) {
                    connection.commit();
                    return SuccessDecision.LOCKED;
                }
                try (PreparedStatement delete =
                        connection.prepareStatement("DELETE FROM clever_login_failure WHERE user_id=?")) {
                    delete.setString(1, userId);
                    delete.executeUpdate();
                }
                connection.commit();
                return SuccessDecision.ACCEPTED;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLoginProtectionStore.java:92", e);
                rollbackQuietly(connection);
                throw e;
            }
        }
    }

    private static boolean lockUser(Connection connection, String userId) throws Exception {
        try (PreparedStatement statement =
                connection.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static FailureState state(Connection connection, String userId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT failed_count,locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? new FailureState(rs.getInt(1), rs.getLong(2)) : null;
            }
        }
    }

    private static void insert(Connection connection, String userId, int failedCount, long lockedUntil, long updatedAt)
            throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO clever_login_failure(user_id,failed_count,locked_until,updated_at) VALUES (?,?,?,?)")) {
            statement.setString(1, userId);
            statement.setInt(2, failedCount);
            statement.setLong(3, lockedUntil);
            statement.setLong(4, updatedAt);
            statement.executeUpdate();
        }
    }

    private static void update(Connection connection, String userId, int failedCount, long lockedUntil, long updatedAt)
            throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE clever_login_failure SET failed_count=?,locked_until=?,updated_at=? WHERE user_id=?")) {
            statement.setInt(1, failedCount);
            statement.setLong(2, lockedUntil);
            statement.setLong(3, updatedAt);
            statement.setString(4, userId);
            if (statement.executeUpdate() != 1)
                throw new IllegalStateException("login failure row disappeared while user lock held");
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLoginProtectionStore.java:149", ignored);
        }
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
    }

    private record FailureState(int failedCount, long lockedUntil) {}
}
