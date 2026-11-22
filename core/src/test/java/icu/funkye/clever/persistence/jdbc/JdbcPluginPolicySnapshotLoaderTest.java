package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcPluginPolicySnapshotLoaderTest {
    @Test
    void matchesJdbcRuntimeBindingsAndKeepsSnapshotImmutable() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_snapshot_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var runtime = new JdbcPluginRuntimeStore(ds);
        runtime.setGloballyEnabled(true, "admin");
        runtime.setPluginMode("Guard", PluginMode.ENFORCE, "admin");
        var tools = new JdbcToolPluginBindingStore(ds);
        tools.upsert(
                List.of(
                        new ToolPluginBindingStore.Seed("team-a", "*", "Guard", PluginMode.ENFORCE, 10, "{}", null),
                        new ToolPluginBindingStore.Seed("team-a", "tool", "Guard", PluginMode.DISABLED, 5, "{}", null),
                        new ToolPluginBindingStore.Seed(
                                "team-b", "tool", "Other", PluginMode.PERMISSIVE, 9, "{}", null)),
                List.of(),
                "admin");
        var agents = new JdbcA2AAgentPluginBindingStore(ds);
        agents.upsert(
                new A2AAgentPluginBindingStore.Seed("team-a", "*", "Guard", PluginMode.ENFORCE, 5, "{}", "fail", null),
                "admin");
        agents.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        "team-a", "agent", "Guard", PluginMode.DISABLED, 7, "{}", "disable", null),
                "admin");
        agents.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        "team-b", "agent", "Other", PluginMode.ENFORCE, 3, "{}", "fail", null),
                "admin");
        JdbcPluginPolicySnapshotLoader.Snapshot snapshot;
        try (Connection c = ds.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            c.setAutoCommit(false);
            snapshot = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            c.commit();
        }
        assertThat(snapshot.runtimeSnapshot()).isEqualTo(runtime.snapshot());
        assertThatThrownBy(() -> snapshot.requireProductionSafeResolution(true, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Tool plugin binding");
        assertThatThrownBy(() -> snapshot.requireProductionSafeResolution(false, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("A2A plugin binding");
        assertThatThrownBy(snapshot::requireProductionSafeExecution).isInstanceOf(IllegalStateException.class);
        for (Set<String> teams :
                List.of(Set.of("team-a"), Set.of("team-b"), Set.of("team-a", "team-b"), Set.<String>of())) {
            assertThat(snapshot.resolveTools(teams, "tool")).isEqualTo(tools.resolve(teams, "tool"));
        }
        assertThat(snapshot.resolveAgents("team-a", "agent")).isEqualTo(agents.resolve("team-a", "agent"));
        assertThat(snapshot.resolveAgents("team-a", "agent")).singleElement().satisfies(b -> assertThat(b.mode())
                .isEqualTo(PluginMode.DISABLED));
        assertThat(snapshot.resolveAgents("team-b", "agent")).isEqualTo(agents.resolve("team-b", "agent"));
        runtime.setGloballyEnabled(false, "admin");
        var disabled = new JdbcPluginPolicySnapshotLoader.Snapshot(
                snapshot.capabilities(), runtime.snapshot(), snapshot.toolBindings(), snapshot.agentBindings());
        disabled.requireProductionSafeExecution();
        // Disabling hooks does not make Java's binding resolver database-equivalent.
        assertThatThrownBy(() -> disabled.requireProductionSafeResolution(true, false))
                .isInstanceOf(IllegalStateException.class);
        var inherited = new JdbcPluginPolicySnapshotLoader.Snapshot(
                snapshot.capabilities(),
                new icu.funkye.clever.plugins.PluginRuntimeStore.Snapshot(null, java.util.Map.of(), 1),
                snapshot.toolBindings(),
                snapshot.agentBindings());
        assertThatThrownBy(inherited::requireProductionSafeExecution).isInstanceOf(IllegalStateException.class);
        tools.deleteById(
                snapshot.resolveTools(Set.of("team-a"), "tool").getFirst().id());
        assertThat(snapshot.runtimeSnapshot().globallyEnabled()).isTrue();
        assertThat(snapshot.resolveTools(Set.of("team-a"), "tool")).hasSize(2);
    }

    @Test
    void missingCapabilitiesAndWeakIsolationFailClosed() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_empty_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection()) {
            assertThatThrownBy(() -> JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, false, false)))
                    .isInstanceOf(IllegalArgumentException.class);
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            assertThatThrownBy(() -> JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, false, false)))
                    .isInstanceOf(IllegalArgumentException.class);
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            var none = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, false, false));
            none.requireProductionSafeResolution(false, false);
            assertThatThrownBy(() -> none.requireProductionSafeResolution(true, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> none.requireProductionSafeResolution(false, true))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(none::runtimeSnapshot).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> none.resolveTools(Set.of("team"), "tool"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> none.resolveAgents("team", "agent")).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(true, false, false)))
                    .isInstanceOf(java.sql.SQLException.class);
        }
    }

    @Test
    void emptyLoadedBindingSetsAreSafeAtThatGeneration() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_safe_empty_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        try (Connection c = ds.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            c.setAutoCommit(false);
            var snapshot = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, true));
            snapshot.requireProductionSafeResolution(true, true);
        }
    }
}
