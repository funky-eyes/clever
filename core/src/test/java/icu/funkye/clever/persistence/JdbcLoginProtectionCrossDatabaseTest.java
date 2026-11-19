package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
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

class JdbcLoginProtectionCrossDatabaseTest {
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
        DataSource dataSource = new DriverManagerDataSource(url, System.getenv(userName), System.getenv(passwordName));
        // Integration tests share a disposable database containing all installed modules.
        // Use production ServiceLoader migration discovery, not a partial Auth-only runner.
        new JdbcSchemaMigrator(dataSource, dialect).migrate();
        String userId = UUID.randomUUID().toString();
        String username = "login-" + userId.substring(0, 8);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + userId + "','" + username + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        JdbcLoginProtectionStore store = new JdbcLoginProtectionStore(dataSource);
        assertThat(store.recordFailure(userId, 1_000, 2, 60_000).failedCount()).isEqualTo(1);
        assertThat(store.recordFailure(userId, 1_001, 2, 60_000).locked(1_002)).isTrue();
        assertThat(store.acceptSuccess(userId, 1_002)).isFalse();
        assertThat(store.acceptSuccess(userId, 61_002)).isTrue();
        assertThat(store.isLocked(userId, 61_002)).isFalse();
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
