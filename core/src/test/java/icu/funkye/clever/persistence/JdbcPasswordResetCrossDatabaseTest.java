package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.PasswordResetService;
import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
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
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcPasswordResetCrossDatabaseTest {
    @Test
    void mysql() throws Exception {
        String u = env("CLEVER_TEST_MYSQL_URL");
        assumeTrue(u != null, "real MySQL not configured");
        exercise(
                new D(u, env("CLEVER_TEST_MYSQL_USER"), env("CLEVER_TEST_MYSQL_PASSWORD")),
                StandardDatabaseDialect.MYSQL);
    }

    @Test
    void postgres() throws Exception {
        String u = env("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(u != null, "real PostgreSQL not configured");
        exercise(
                new D(u, env("CLEVER_TEST_POSTGRES_USER"), env("CLEVER_TEST_POSTGRES_PASSWORD")),
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(DataSource ds, DatabaseDialect dialect) throws Exception {
        // Integration tests share a disposable database containing all installed modules.
        // Use production ServiceLoader migration discovery, not a partial Auth-only runner.
        new JdbcSchemaMigrator(ds, dialect).migrate();
        String id = UUID.randomUUID().toString();
        String token = "reset-" + UUID.randomUUID();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('"
                            + id + "','reset-" + id.substring(0, 8) + "','" + id.substring(0, 8)
                            + "@example.com','Reset','old-hash',TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore sessions = new JdbcSessionTokenStore(ds);
        sessions.createForUserVersion(new SessionTokenRecord("session-" + id, id, 1, 1000, 0), 0);
        JdbcPasswordResetStore store = new JdbcPasswordResetStore(ds);
        assertThat(store.issue(
                                PasswordResetService.fingerprint(id + "@example.com"),
                                id,
                                0,
                                PasswordResetService.fingerprint(token),
                                2_000,
                                60_000,
                                5,
                                60_000)
                        .tokenIssued())
                .isTrue();
        assertThat(store.complete(PasswordResetService.fingerprint(token), "new-hash", 3_000, 3, true))
                .isEqualTo(PasswordResetStore.Completion.COMPLETED);
        assertThat(sessions.find("session-" + id))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(3L);
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='" + id + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("new-hash");
            assertThat(rs.getLong(2)).isEqualTo(1L);
        }
    }

    private static String env(String n) {
        String v = System.getenv(n);
        return v == null || v.isBlank() ? null : v;
    }

    private record D(String url, String user, String pass) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter o) {}

        @Override
        public void setLoginTimeout(int s) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> i) throws SQLException {
            throw new SQLException();
        }

        @Override
        public boolean isWrapperFor(Class<?> i) {
            return false;
        }
    }
}
