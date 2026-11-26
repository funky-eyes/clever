package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLocalCredentialStoreTest {
    @Test
    void changePasswordUpdatesVersionRevokesSessionsAndClearsLoginFailuresAtomically() throws Exception {
        Fixture f = fixture();
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(f.dataSource);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s1", f.userId, 10, 1000, 0), 0))
                .isTrue();
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s2", f.userId, 10, 1000, 0), 0))
                .isTrue();
        try (Connection c = f.dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_login_failure(user_id,failed_count,locked_until,updated_at) VALUES ('"
                    + f.userId + "',3,999999,1)");
        }
        String replacement = hash("replacement-password-456");
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThat(credentials.changePasswordAndRevokeSessions(f.userId, 0, f.oldHash, replacement, 2_000, 2))
                .isTrue();
        try (Connection c = f.dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT password_hash,version,updated_at FROM clever_user WHERE id='" + f.userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(replacement);
            assertThat(rs.getLong(2)).isEqualTo(1);
            assertThat(rs.getLong(3)).isEqualTo(2_000);
        }
        assertThat(sessions.find("s1"))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(2L);
        assertThat(sessions.find("s2"))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(2L);
        try (Connection c = f.dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT COUNT(*) FROM clever_login_failure WHERE user_id='" + f.userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void staleCredentialSnapshotDoesNotMutatePasswordOrSessions() throws Exception {
        Fixture f = fixture();
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(f.dataSource);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s1", f.userId, 10, 1000, 0), 0))
                .isTrue();
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThat(credentials.changePasswordAndRevokeSessions(
                        f.userId, 1, f.oldHash, hash("replacement-password-456"), 2_000, 2))
                .isFalse();
        assertThat(sessions.find("s1"))
                .get()
                .extracting(SessionTokenRecord::revoked)
                .isEqualTo(false);
        assertThat(userState(f.dataSource, f.userId)).isEqualTo(f.oldHash + "|0");
    }

    @Test
    void downstreamSessionFailureRollsBackPasswordMutation() throws Exception {
        Fixture f = fixture();
        try (Connection c = f.dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_session_token");
        }
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(f.dataSource);
        assertThatThrownBy(() -> credentials.changePasswordAndRevokeSessions(
                        f.userId, 0, f.oldHash, hash("replacement-password-456"), 2_000, 2))
                .isInstanceOf(SQLException.class);
        assertThat(userState(f.dataSource, f.userId)).isEqualTo(f.oldHash + "|0");
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:credential_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String id = UUID.randomUUID().toString();
        String oldHash = hash("correct-password-123");
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + id + "','alice-" + id.substring(0, 8) + "',NULL,NULL,'" + oldHash
                            + "',TRUE,FALSE,1,1,0)");
        }
        return new Fixture(ds, id, oldHash);
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try {
            return PasswordHasher.hash(chars);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static String userState(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + id + "'")) {
            if (!rs.next()) throw new AssertionError("missing user");
            return rs.getString(1) + "|" + rs.getLong(2);
        }
    }

    private record Fixture(DataSource dataSource, String userId, String oldHash) {}

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String user, String pass) throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
