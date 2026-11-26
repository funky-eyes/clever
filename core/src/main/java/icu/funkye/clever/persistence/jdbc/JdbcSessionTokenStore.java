package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.SessionTokenStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** JDBC authoritative session JTI catalog. No raw bearer token is ever persisted. */
public final class JdbcSessionTokenStore implements SessionTokenStore {
    private final DataSource dataSource;

    public JdbcSessionTokenStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    @Override
    public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) throws Exception {
        if (record == null) throw new IllegalArgumentException("record is required");
        if (expectedUserVersion < 0) throw new IllegalArgumentException("expectedUserVersion must be non-negative");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                long currentVersion;
                try (PreparedStatement lock =
                        connection.prepareStatement("SELECT version FROM clever_user WHERE id=? FOR UPDATE")) {
                    lock.setString(1, record.userId());
                    try (ResultSet rs = lock.executeQuery()) {
                        if (!rs.next()) {
                            connection.rollback();
                            return false;
                        }
                        currentVersion = rs.getLong(1);
                    }
                }
                if (currentVersion != expectedUserVersion) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO clever_session_token(jti,user_id,issued_at,expires_at,revoked_at,created_at)
                        VALUES (?,?,?,?,?,?)
                        """)) {
                    statement.setString(1, record.jti());
                    statement.setString(2, record.userId());
                    statement.setLong(3, record.issuedAt());
                    statement.setLong(4, record.expiresAt());
                    statement.setLong(5, record.revokedAt());
                    statement.setLong(6, record.issuedAt());
                    if (statement.executeUpdate() != 1) {
                        throw new IllegalStateException("session token insert did not affect one row");
                    }
                }
                connection.commit();
                return true;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java:67", e);
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java:72",
                            ignored);
                }
                throw e;
            }
        }
    }

    @Override
    public Optional<SessionTokenRecord> find(String jti) throws Exception {
        if (jti == null || jti.isBlank()) return Optional.empty();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                     SELECT jti,user_id,issued_at,expires_at,revoked_at
                     FROM clever_session_token WHERE jti=?
                     """)) {
            statement.setString(1, jti);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(read(rs));
            }
        }
    }

    @Override
    public boolean revoke(String jti, String userId, long revokedAt) throws Exception {
        if (jti == null || jti.isBlank() || userId == null || userId.isBlank()) return false;
        if (revokedAt <= 0) throw new IllegalArgumentException("revokedAt must be positive");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                     UPDATE clever_session_token SET revoked_at=?
                     WHERE jti=? AND user_id=? AND revoked_at=0
                     """)) {
            statement.setLong(1, revokedAt);
            statement.setString(2, jti);
            statement.setString(3, userId);
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public int revokeAllForUser(String userId, long revokedAt) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (revokedAt <= 0) throw new IllegalArgumentException("revokedAt must be positive");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                     UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0
                     """)) {
            statement.setLong(1, revokedAt);
            statement.setString(2, userId);
            return statement.executeUpdate();
        }
    }

    @Override
    public List<SessionTokenRecord> listActiveForUser(String userId, long nowEpochSeconds, int limit) throws Exception {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("userId is required");
        if (nowEpochSeconds < 0) throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
        if (limit < 1 || limit > 1_000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                     SELECT jti,user_id,issued_at,expires_at,revoked_at
                     FROM clever_session_token
                     WHERE user_id=? AND revoked_at=0 AND expires_at>?
                     ORDER BY issued_at DESC,jti
                     LIMIT ?
                     """)) {
            statement.setString(1, userId);
            statement.setLong(2, nowEpochSeconds);
            statement.setInt(3, limit);
            ArrayList<SessionTokenRecord> records = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) records.add(read(rs));
            }
            return List.copyOf(records);
        }
    }

    @Override
    public int deleteExpiredBefore(long nowEpochSeconds, int limit) throws Exception {
        if (nowEpochSeconds < 0) throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("limit must be between 1 and 10000");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                ArrayList<String> ids = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement(
                        """
                        SELECT jti FROM clever_session_token
                        WHERE expires_at<=? ORDER BY expires_at,jti LIMIT ?
                        """)) {
                    select.setLong(1, nowEpochSeconds);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                int deleted = 0;
                try (PreparedStatement delete =
                        connection.prepareStatement("DELETE FROM clever_session_token WHERE jti=? AND expires_at<=?")) {
                    for (String jti : ids) {
                        delete.setString(1, jti);
                        delete.setLong(2, nowEpochSeconds);
                        delete.addBatch();
                    }
                    for (int count : delete.executeBatch()) if (count > 0) deleted += count;
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java:187", e);
                try {
                    connection.rollback();
                } catch (Exception ignored) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcSessionTokenStore.java:192",
                            ignored);
                }
                throw e;
            }
        }
    }

    private static SessionTokenRecord read(ResultSet rs) throws Exception {
        return new SessionTokenRecord(
                rs.getString("jti"),
                rs.getString("user_id"),
                rs.getLong("issued_at"),
                rs.getLong("expires_at"),
                rs.getLong("revoked_at"));
    }
}
