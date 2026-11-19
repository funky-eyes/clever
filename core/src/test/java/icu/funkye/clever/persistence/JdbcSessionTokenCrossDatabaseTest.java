package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcSessionTokenCrossDatabaseTest {
    @Test
    void mysql() throws Exception {
        exercise(
                "CLEVER_TEST_MYSQL_URL",
                "CLEVER_TEST_MYSQL_USER",
                "CLEVER_TEST_MYSQL_PASSWORD",
                StandardDatabaseDialect.MYSQL);
    }

    @Test
    void postgres() throws Exception {
        exercise(
                "CLEVER_TEST_POSTGRES_URL",
                "CLEVER_TEST_POSTGRES_USER",
                "CLEVER_TEST_POSTGRES_PASSWORD",
                StandardDatabaseDialect.POSTGRESQL);
    }

    private static void exercise(String urlName, String userName, String passwordName, StandardDatabaseDialect dialect)
            throws Exception {
        String url = System.getenv(urlName);
        assumeTrue(url != null && !url.isBlank(), urlName + " not configured");
        DataSource ds = new DriverManagerDataSource(url, System.getenv(userName), System.getenv(passwordName));
        // Integration tests share a disposable database containing all installed modules.
        // Use production ServiceLoader migration discovery, not a partial Auth-only runner.
        new JdbcSchemaMigrator(ds, dialect).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='auth' AND version=2"))
                    .isEqualTo(1);
        }
        // A MySQL DDL statement can commit even though the surrounding migration transaction later rolls back.
        // With the table/indexes already present and history absent, replay must recreate only the history row.
        new JdbcSchemaMigrator(ds, dialect).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                var rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='auth' AND version=2")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        // The configured acceptance database is explicitly disposable and shared by the cross-database test classes.
        // Isolate the global expiry-cleanup count from session rows created by earlier acceptance scenarios.
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_session_token");
        }
        String userId = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + userId + "','session-" + userId.substring(0, 8)
                            + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        JdbcSessionTokenStore store = new JdbcSessionTokenStore(ds);
        SessionTokenRecord record = new SessionTokenRecord("jti-" + userId, userId, 1_000, 2_000, 0);
        assertThat(store.createForUserVersion(record, 0)).isTrue();
        assertThat(store.find(record.jti())).contains(record);
        assertThat(store.revoke(record.jti(), userId, 1_500)).isTrue();
        assertThat(store.find(record.jti()))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(1_500L);
        assertThat(store.deleteExpiredBefore(2_000, 32)).isEqualTo(1);
        assertThat(store.find(record.jti())).isEmpty();
    }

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
