package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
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

class JdbcA2AAgentPluginBindingStoreTest {
    @Test
    void exactBindingOverridesWildcardAndPreservesDisabled() throws Exception {
        DataSource ds = dataSource("a2a_binding_specificity");
        migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        store.upsert(seed("team-a", "*", "Guard", PluginMode.ENFORCE, "fail", "wild"), "alice");
        var exact =
                store.upsert(seed("team-a", "finance-agent", "Guard", PluginMode.DISABLED, "ignore", "exact"), "alice");
        var resolved = store.resolve("team-a", "finance-agent");
        assertThat(resolved).hasSize(1);
        assertThat(resolved.getFirst().id()).isEqualTo(exact.id());
        assertThat(resolved.getFirst().mode()).isEqualTo(PluginMode.DISABLED);
        assertThat(resolved.getFirst().bindingReferenceId()).isEqualTo("exact");
    }

    @Test
    void upsertPreservesIdentityAndDisableIncrementsVersion() throws Exception {
        DataSource ds = dataSource("a2a_binding_version");
        migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        var first = store.upsert(seed("team-a", "agent", "Guard", PluginMode.ENFORCE, "disable", "ref"), "alice");
        assertThat(first.id()).hasSize(64).matches("[0-9a-f]{64}");
        var second = store.upsert(seed("team-a", "agent", "Guard", PluginMode.PERMISSIVE, "disable", "ref"), "bob");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.createdBy()).isEqualTo("alice");
        assertThat(second.version()).isEqualTo(2);
        var disabled = store.disableById(second.id(), "system").orElseThrow();
        assertThat(disabled.mode()).isEqualTo(PluginMode.DISABLED);
        assertThat(disabled.version()).isEqualTo(3);
        assertThat(disabled.updatedBy()).isEqualTo("system");
    }

    @Test
    void referenceDeleteReturnsDeletedRows() throws Exception {
        DataSource ds = dataSource("a2a_binding_delete");
        migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        store.upsert(seed("team-a", "one", "Guard", PluginMode.ENFORCE, "fail", "batch"), "alice");
        store.upsert(seed("team-a", "two", "Guard", PluginMode.ENFORCE, "fail", "batch"), "alice");
        assertThat(store.deleteByReference("batch")).hasSize(2);
        assertThat(store.list(null, "batch")).isEmpty();
    }

    private static A2AAgentPluginBindingStore.Seed seed(
            String team, String agent, String plugin, PluginMode mode, String onError, String reference) {
        return new A2AAgentPluginBindingStore.Seed(team, agent, plugin, mode, 50, "{}", onError, reference);
    }

    private static void migrate(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new A2AAgentPluginBindingJdbcModule()))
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
