package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcCredentialFenceCrossDatabaseTest {
    @Test void mysql() throws Exception {
        String url = env("CLEVER_TEST_MYSQL_URL");
        assumeTrue(url != null, "real MySQL not configured");
        exercise(new DriverManagerDataSource(url, env("CLEVER_TEST_MYSQL_USER"), env("CLEVER_TEST_MYSQL_PASSWORD")),
                StandardDatabaseDialect.MYSQL);
    }

    @Test void postgres() throws Exception {
        String url = env("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null, "real PostgreSQL not configured");
        exercise(new DriverManagerDataSource(url, env("CLEVER_TEST_POSTGRES_USER"), env("CLEVER_TEST_POSTGRES_PASSWORD")),
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(DataSource ds, DatabaseDialect dialect) throws Exception {
        // The disposable acceptance database is shared: migrate with the complete
        // production module registry so an unrelated existing module is not mistaken as missing.
        new JdbcSchemaMigrator(ds, dialect).migrate();
        String userId = UUID.randomUUID().toString();
        String oldHash = hash("correct-password-123");
        String nextHash = hash("replacement-password-456");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                    + "VALUES ('" + userId + "','fence-" + userId.substring(0, 8) + "',NULL,NULL,'" + oldHash + "',TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(ds);
        JdbcLocalCredentialStore credentials = new JdbcLocalCredentialStore(ds);

        // Publication wins the user-row lock first: a following credential rotation must revoke that session.
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("before-" + userId, userId, 10, 5000, 0), 0)).isTrue();
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 0, oldHash, nextHash, 2_000, 2)).isTrue();
        assertThat(sessions.find("before-" + userId)).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(2L);

        // Password verification observed version 1, but rotation to version 2 commits before JTI publication:
        // the stale login must be fenced and cannot create a surviving post-reset session.
        String thirdHash = hash("third-password-789");
        assertThat(credentials.changePasswordAndRevokeSessions(userId, 1, nextHash, thirdHash, 3_000, 3)).isTrue();
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("stale-" + userId, userId, 20, 5000, 0), 1)).isFalse();
        assertThat(sessions.find("stale-" + userId)).isEmpty();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + userId + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo(thirdHash);
            assertThat(rs.getLong(2)).isEqualTo(2L);
        }
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try { return PasswordHasher.hash(chars); }
        finally { java.util.Arrays.fill(chars, '\0'); }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, username, password); }
        @Override public Connection getConnection(String user, String pass) throws SQLException { return DriverManager.getConnection(url, user, pass); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
