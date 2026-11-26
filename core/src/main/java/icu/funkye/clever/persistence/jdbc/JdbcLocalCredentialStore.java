package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.LocalCredentialStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/** JDBC transaction that couples local credential rotation to authoritative session invalidation. */
public final class JdbcLocalCredentialStore implements LocalCredentialStore {
    private final DataSource dataSource;

    public JdbcLocalCredentialStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public boolean changePasswordAndRevokeSessions(
            String userId,
            long expectedUserVersion,
            String expectedPasswordHash,
            String newPasswordHash,
            long updatedAtEpochMillis,
            long revokedAtEpochSeconds)
            throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        if (expectedPasswordHash == null || expectedPasswordHash.isBlank()) {
            throw new IllegalArgumentException("expectedPasswordHash is required");
        }
        if (newPasswordHash == null || newPasswordHash.isBlank()) {
            throw new IllegalArgumentException("newPasswordHash is required");
        }
        if (updatedAtEpochMillis <= 0 || revokedAtEpochSeconds <= 0) {
            throw new IllegalArgumentException("credential mutation timestamps must be positive");
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                String currentHash;
                long currentVersion;
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT password_hash,version FROM clever_user WHERE id=? FOR UPDATE")) {
                    lock.setString(1, userId);
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            connection.rollback();
                            return false;
                        }
                        currentHash = rs.getString("password_hash");
                        currentVersion = rs.getLong("version");
                    }
                }
                if (currentVersion != expectedUserVersion || !expectedPasswordHash.equals(currentHash)) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement update = connection.prepareStatement(
                        """
                        UPDATE clever_user SET password_hash=?,updated_at=?,version=version+1
                        WHERE id=? AND version=? AND password_hash=?
                        """)) {
                    update.setString(1, newPasswordHash);
                    update.setLong(2, updatedAtEpochMillis);
                    update.setString(3, userId);
                    update.setLong(4, expectedUserVersion);
                    update.setString(5, expectedPasswordHash);
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return false;
                    }
                }
                try (PreparedStatement revoke = connection.prepareStatement(
                        "UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0")) {
                    revoke.setLong(1, revokedAtEpochSeconds);
                    revoke.setString(2, userId);
                    revoke.executeUpdate();
                }
                try (PreparedStatement clearFailures =
                        connection.prepareStatement("DELETE FROM clever_login_failure WHERE user_id=?")) {
                    clearFailures.setString(1, userId);
                    clearFailures.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCredentialStore.java:88", e);
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCredentialStore.java:93",
                            ignored);
                }
                throw e;
            }
        }
    }
}
