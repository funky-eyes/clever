package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.PasswordResetStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;

/** Portable JDBC password-reset authority with multi-replica rate/token/user fencing. */
public final class JdbcPasswordResetStore implements PasswordResetStore {
    private final DataSource dataSource;

    public JdbcPasswordResetStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public IssueResult issue(
            String identifierHash,
            String userId,
            long userVersion,
            String tokenHash,
            long now,
            long expiresAt,
            int rateLimit,
            long rateWindowMillis)
            throws Exception {
        requireHash(identifierHash, "identifierHash");
        if (userId != null) requireHash(tokenHash, "tokenHash");
        if (userId == null && tokenHash != null) throw new IllegalArgumentException("tokenHash requires userId");
        if (now <= 0 || expiresAt <= now || rateLimit < 1 || rateWindowMillis <= 0)
            throw new IllegalArgumentException("invalid reset issue arguments");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                Rate rate = lockRate(c, identifierHash);
                boolean firstSlot = false;
                if (rate == null) {
                    Savepoint sp = c.setSavepoint();
                    try (PreparedStatement insert = c.prepareStatement(
                            "INSERT INTO clever_password_reset_rate(identifier_hash,window_started_at,request_count,updated_at) VALUES(?,?,?,?)")) {
                        insert.setString(1, identifierHash);
                        insert.setLong(2, now);
                        insert.setInt(3, 1);
                        insert.setLong(4, now);
                        insert.executeUpdate();
                        rate = new Rate(now, 1);
                        firstSlot = true;
                    } catch (SQLException e) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java:53",
                                e);
                        if (!integrity(e)) throw e;
                        c.rollback(sp);
                        rate = lockRate(c, identifierHash);
                        if (rate == null) throw e;
                    }
                }
                if (!firstSlot) {
                    if (rate.windowStartedAt + rateWindowMillis <= now) {
                        try (PreparedStatement reset = c.prepareStatement(
                                "UPDATE clever_password_reset_rate SET window_started_at=?,request_count=1,updated_at=? WHERE identifier_hash=?")) {
                            reset.setLong(1, now);
                            reset.setLong(2, now);
                            reset.setString(3, identifierHash);
                            reset.executeUpdate();
                        }
                        rate = new Rate(now, 1);
                    } else if (rate.requestCount >= rateLimit) {
                        c.commit();
                        return new IssueResult(
                                false, false, Math.max(1L, rate.windowStartedAt + rateWindowMillis - now));
                    } else {
                        try (PreparedStatement increment = c.prepareStatement(
                                "UPDATE clever_password_reset_rate SET request_count=request_count+1,updated_at=? WHERE identifier_hash=?")) {
                            increment.setLong(1, now);
                            increment.setString(2, identifierHash);
                            increment.executeUpdate();
                        }
                    }
                }

                boolean tokenIssued = false;
                if (userId != null) {
                    long actualVersion = -1;
                    boolean eligible = false;
                    try (PreparedStatement user = c.prepareStatement(
                            "SELECT password_hash,enabled,version FROM clever_user WHERE id=? FOR UPDATE")) {
                        user.setString(1, userId);
                        try (ResultSet rs = user.executeQuery()) {
                            if (rs.next()) {
                                String passwordHash = rs.getString(1);
                                eligible = rs.getBoolean(2) && passwordHash != null && !passwordHash.isBlank();
                                actualVersion = rs.getLong(3);
                            }
                        }
                    }
                    if (eligible && actualVersion == userVersion) {
                        try (PreparedStatement supersede = c.prepareStatement(
                                "UPDATE clever_password_reset_token SET consumed_at=? WHERE user_id=? AND consumed_at=0")) {
                            supersede.setLong(1, now);
                            supersede.setString(2, userId);
                            supersede.executeUpdate();
                        }
                        try (PreparedStatement insert = c.prepareStatement(
                                """
                                INSERT INTO clever_password_reset_token
                                (token_hash,user_id,user_version,expires_at,consumed_at,created_at)
                                VALUES(?,?,?,?,0,?)
                                """)) {
                            insert.setString(1, tokenHash);
                            insert.setString(2, userId);
                            insert.setLong(3, userVersion);
                            insert.setLong(4, expiresAt);
                            insert.setLong(5, now);
                            insert.executeUpdate();
                        }
                        tokenIssued = true;
                    }
                }
                c.commit();
                return new IssueResult(true, tokenIssued, 0);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java:127", e);
                try {
                    c.rollback();
                } catch (Exception ignored) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java:132",
                            ignored);
                }
                throw e;
            }
        }
    }

    @Override
    public Inspection inspect(String tokenHash, long now) throws Exception {
        requireHash(tokenHash, "tokenHash");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT t.user_version,t.expires_at,t.consumed_at,u.enabled,u.version,u.password_hash "
                                + "FROM clever_password_reset_token t LEFT JOIN clever_user u ON u.id=t.user_id WHERE t.token_hash=?")) {
            ps.setString(1, tokenHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return new Inspection(TokenState.INVALID, 0);
                long expiresAt = rs.getLong(2);
                if (rs.getLong(3) > 0) return new Inspection(TokenState.USED, expiresAt);
                if (expiresAt <= now) return new Inspection(TokenState.EXPIRED, expiresAt);
                String hash = rs.getString(6);
                if (!rs.getBoolean(4) || rs.getLong(5) != rs.getLong(1) || hash == null || hash.isBlank()) {
                    return new Inspection(TokenState.STALE, expiresAt);
                }
                return new Inspection(TokenState.VALID, expiresAt);
            }
        }
    }

    @Override
    public Completion complete(
            String tokenHash, String newPasswordHash, long now, long revokedAt, boolean invalidateSessions)
            throws Exception {
        requireHash(tokenHash, "tokenHash");
        if (newPasswordHash == null || newPasswordHash.isBlank() || now <= 0 || revokedAt <= 0)
            throw new IllegalArgumentException("invalid reset completion arguments");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                String userId;
                long issuedVersion;
                long expiresAt;
                long consumedAt;
                try (PreparedStatement token = c.prepareStatement(
                        "SELECT user_id,user_version,expires_at,consumed_at FROM clever_password_reset_token WHERE token_hash=? FOR UPDATE")) {
                    token.setString(1, tokenHash);
                    try (ResultSet rs = token.executeQuery()) {
                        if (!rs.next()) {
                            c.rollback();
                            return Completion.INVALID;
                        }
                        userId = rs.getString(1);
                        issuedVersion = rs.getLong(2);
                        expiresAt = rs.getLong(3);
                        consumedAt = rs.getLong(4);
                    }
                }
                if (consumedAt > 0) {
                    c.rollback();
                    return Completion.USED;
                }
                if (expiresAt <= now) {
                    c.rollback();
                    return Completion.EXPIRED;
                }
                long actualVersion = -1;
                boolean eligible = false;
                try (PreparedStatement user = c.prepareStatement(
                        "SELECT password_hash,enabled,version FROM clever_user WHERE id=? FOR UPDATE")) {
                    user.setString(1, userId);
                    try (ResultSet rs = user.executeQuery()) {
                        if (rs.next()) {
                            String current = rs.getString(1);
                            eligible = rs.getBoolean(2) && current != null && !current.isBlank();
                            actualVersion = rs.getLong(3);
                        }
                    }
                }
                if (!eligible || actualVersion != issuedVersion) {
                    try (PreparedStatement consume = c.prepareStatement(
                            "UPDATE clever_password_reset_token SET consumed_at=? WHERE token_hash=? AND consumed_at=0")) {
                        consume.setLong(1, now);
                        consume.setString(2, tokenHash);
                        consume.executeUpdate();
                    }
                    c.commit();
                    return Completion.STALE;
                }
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE clever_user SET password_hash=?,updated_at=?,version=version+1 WHERE id=? AND version=?")) {
                    update.setString(1, newPasswordHash);
                    update.setLong(2, now);
                    update.setString(3, userId);
                    update.setLong(4, issuedVersion);
                    if (update.executeUpdate() != 1) {
                        c.rollback();
                        return Completion.STALE;
                    }
                }
                if (invalidateSessions) {
                    try (PreparedStatement revoke = c.prepareStatement(
                            "UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0")) {
                        revoke.setLong(1, revokedAt);
                        revoke.setString(2, userId);
                        revoke.executeUpdate();
                    }
                }
                try (PreparedStatement clear = c.prepareStatement("DELETE FROM clever_login_failure WHERE user_id=?")) {
                    clear.setString(1, userId);
                    clear.executeUpdate();
                }
                try (PreparedStatement consumeAll = c.prepareStatement(
                        "UPDATE clever_password_reset_token SET consumed_at=? WHERE user_id=? AND consumed_at=0")) {
                    consumeAll.setLong(1, now);
                    consumeAll.setString(2, userId);
                    consumeAll.executeUpdate();
                }
                c.commit();
                return Completion.COMPLETED;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java:254", e);
                try {
                    c.rollback();
                } catch (Exception ignored) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java:259",
                            ignored);
                }
                throw e;
            }
        }
    }

    private static Rate lockRate(Connection c, String hash) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT window_started_at,request_count FROM clever_password_reset_rate WHERE identifier_hash=? FOR UPDATE")) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Rate(rs.getLong(1), rs.getInt(2)) : null;
            }
        }
    }

    private static void requireHash(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException(name + " must be a SHA-256 fingerprint");
    }

    private static boolean integrity(SQLException e) {
        return e.getSQLState() != null && e.getSQLState().startsWith("23");
    }

    private record Rate(long windowStartedAt, int requestCount) {}
}
