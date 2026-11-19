package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcToolPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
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
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcToolPluginBindingStoreTest {

    @Test
    void upsertPreservesIdentityAndPrunesStaleToolsByReference() throws Exception {
        DataSource ds = dataSource("tool_plugin_binding_upsert");
        migrate(ds);
        ToolPluginBindingStore store = new JdbcToolPluginBindingStore(ds);

        var initial = store.upsert(
                List.of(
                        seed("team-1", "tool-a", "RateLimiterPlugin", "ref-1", 10),
                        seed("team-1", "tool-b", "RateLimiterPlugin", "ref-1", 10)),
                List.of(new ToolPluginBindingStore.PruneScope(
                        "team-1", "RateLimiterPlugin", "ref-1", Set.of("tool-a", "tool-b"))),
                "admin@example.com");
        assertThat(initial).hasSize(2);
        String toolAId = initial.stream()
                .filter(v -> v.toolName().equals("tool-a"))
                .findFirst()
                .orElseThrow()
                .id();
        assertThat(toolAId).hasSize(64).matches("[0-9a-f]{64}");

        var replaced = store.upsert(
                List.of(new ToolPluginBindingStore.Seed(
                        "team-1",
                        "tool-a",
                        "RateLimiterPlugin",
                        PluginMode.PERMISSIVE,
                        7,
                        "{\"by_user\":\"10/m\"}",
                        "ref-1")),
                List.of(new ToolPluginBindingStore.PruneScope(
                        "team-1", "RateLimiterPlugin", "ref-1", Set.of("tool-a"))),
                "operator@example.com");

        assertThat(replaced).singleElement().satisfies(binding -> {
            assertThat(binding.id()).isEqualTo(toolAId);
            assertThat(binding.version()).isEqualTo(2);
            assertThat(binding.mode()).isEqualTo(PluginMode.PERMISSIVE);
            assertThat(binding.priority()).isEqualTo(7);
            assertThat(binding.createdBy()).isEqualTo("admin@example.com");
            assertThat(binding.updatedBy()).isEqualTo("operator@example.com");
        });
        assertThat(store.list("team-1", "ref-1"))
                .extracting(ToolPluginBindingStore.Binding::toolName)
                .containsExactly("tool-a");
    }

    @Test
    void resolveCombinesExactAndWildcardBindingsAcrossAuthorizedTeams() throws Exception {
        DataSource ds = dataSource("tool_plugin_binding_resolve");
        migrate(ds);
        ToolPluginBindingStore store = new JdbcToolPluginBindingStore(ds);
        store.upsert(
                List.of(
                        seed("team-a", "*", "SecretsDetection", null, 20),
                        seed("team-a", "payments.charge", "SQLSanitizer", null, 5),
                        seed("team-b", "payments.charge", "RateLimiterPlugin", null, 10),
                        seed("team-c", "payments.charge", "NotVisible", null, 1)),
                List.of(),
                "admin");

        assertThat(store.resolve(Set.of("team-a", "team-b"), "payments.charge"))
                .extracting(ToolPluginBindingStore.Binding::pluginId)
                .containsExactly("SQLSanitizer", "RateLimiterPlugin", "SecretsDetection");
        assertThat(store.resolve(Set.of("team-a"), "other.tool"))
                .extracting(ToolPluginBindingStore.Binding::pluginId)
                .containsExactly("SecretsDetection");
    }

    @Test
    void referenceDeleteReturnsDeletedRowsAndMigrationIsIdempotent() throws Exception {
        DataSource ds = dataSource("tool_plugin_binding_delete");
        migrate(ds);
        migrate(ds);
        ToolPluginBindingStore store = new JdbcToolPluginBindingStore(ds);
        store.upsert(
                List.of(
                        seed("team-a", "*", "PluginA", "external-42", 1),
                        seed("team-b", "*", "PluginA", "external-42", 1)),
                List.of(),
                "admin");

        assertThat(store.deleteByReference("external-42")).hasSize(2);
        assertThat(store.deleteByReference("external-42")).isEmpty();
        try (Connection connection = ds.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='tool-plugin-binding' AND version=1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }
    }

    private static ToolPluginBindingStore.Seed seed(
            String team, String tool, String plugin, String reference, int priority) {
        return new ToolPluginBindingStore.Seed(team, tool, plugin, PluginMode.ENFORCE, priority, "{}", reference);
    }

    private static void migrate(DataSource dataSource) throws Exception {
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.MYSQL, List.of(new ToolPluginBindingJdbcModule()))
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
