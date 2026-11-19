package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcPluginRuntimeStore;
import icu.funkye.clever.plugins.PluginMode;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcPluginRuntimeStoreTest {
    @Test
    void globalAndPerPluginOverridesAreImmediatelyVisibleAcrossStoreInstances() throws Exception {
        DataSource ds = dataSource("plugin_runtime_shared");
        migrate(ds);
        JdbcPluginRuntimeStore a = new JdbcPluginRuntimeStore(ds);
        JdbcPluginRuntimeStore b = new JdbcPluginRuntimeStore(ds);

        assertThat(a.snapshot().globallyEnabled()).isNull();
        a.setGloballyEnabled(false, "admin-a");
        assertThat(b.snapshot().globallyEnabled()).isFalse();

        b.setPluginMode("RateLimiterPlugin", PluginMode.ENFORCE, "admin-b");
        assertThat(a.snapshot().modes()).containsEntry("ratelimiterplugin", PluginMode.ENFORCE);
        a.setPluginMode("RateLimiterPlugin", PluginMode.PERMISSIVE, "admin-a");
        assertThat(b.snapshot().modes()).containsEntry("ratelimiterplugin", PluginMode.PERMISSIVE);

        b.clearPluginMode("ratelimiterplugin", "admin-b");
        assertThat(a.snapshot().modes()).doesNotContainKey("ratelimiterplugin");
    }

    @Test
    void migrationIsIdempotent() throws Exception {
        DataSource ds = dataSource("plugin_runtime_migration");
        migrate(ds);
        migrate(ds);
        try (Connection connection = ds.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='plugin-runtime' AND version=1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }
    }

    private static void migrate(DataSource dataSource) throws Exception {
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.MYSQL, List.of(new PluginRuntimeJdbcModule()))
                .migrate();
    }

    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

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
