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
    void rawBindingOrderIsStableAcrossCatalogScans() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_order_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var tools = new JdbcToolPluginBindingStore(ds);
        var agents = new JdbcA2AAgentPluginBindingStore(ds);
        for (String plugin : List.of("z", "a")) {
            int priority = plugin.equals("z") ? 1 : 2;
            tools.upsert(
                    List.of(new ToolPluginBindingStore.Seed(
                            "team", "*", plugin, PluginMode.ENFORCE, priority, "{}", null)),
                    List.of(),
                    "test");
            agents.upsert(
                    new A2AAgentPluginBindingStore.Seed(
                            "team", "*", plugin, PluginMode.ENFORCE, priority, "{}", "fail", null),
                    "test");
        }
        try (Connection c = ds.getConnection();
                var statement = c.createStatement()) {
            c.setAutoCommit(false);
            statement.executeUpdate("UPDATE clever_tool_plugin_binding SET id=plugin_id");
            statement.executeUpdate("UPDATE clever_a2a_agent_plugin_binding SET id=plugin_id");
            var snapshot = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, true));
            assertThat(snapshot.toolBindings())
                    .extracting(ToolPluginBindingStore.Binding::id)
                    .containsExactly("a", "z");
            assertThat(snapshot.agentBindings())
                    .extracting(A2AAgentPluginBindingStore.Binding::id)
                    .containsExactly("a", "z");
            assertThat(snapshot.resolveTools(Set.of("team"), "tool"))
                    .extracting(ToolPluginBindingStore.Binding::id)
                    .containsExactly("z", "a");
            assertThat(snapshot.resolveAgents("team", "agent"))
                    .extracting(A2AAgentPluginBindingStore.Binding::id)
                    .containsExactly("z", "a");
            c.commit();
        }
    }

    @Test
    void dynamicToolAbsenceIsProvedPerTeamAndInvalidatedByRefresh() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_dynamic_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var store = new JdbcToolPluginBindingStore(ds);
        store.upsert(
                List.of(new ToolPluginBindingStore.Seed("other", "*", "Guard", PluginMode.ENFORCE, 10, "{}", null)),
                List.of(),
                "admin");
        JdbcPluginPolicySnapshotLoader.Snapshot initial;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            initial = JdbcResolvedToolPolicyLoader.resolveKeys(
                    c,
                    JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, false)),
                    Set.of(),
                    Set.of("other", "dynamic"));
            c.commit();
        }
        assertThat(initial.noToolBindingsForTeam("dynamic")).isTrue();
        assertThat(initial.noToolBindingsForTeam("other")).isFalse();
        assertThat(initial.noToolBindingsForTeam("unknown")).isFalse();
        assertThat(initial.noToolBindingsForTeam("x".repeat(129))).isFalse();
        assertThat(initial.resolveTools(Set.of("dynamic"), "arbitrary-upstream-tool"))
                .isEmpty();
        assertThatThrownBy(() -> initial.resolveTools(Set.of("other"), "arbitrary-upstream-tool"))
                .isInstanceOf(IllegalStateException.class);
        store.upsert(
                List.of(new ToolPluginBindingStore.Seed("dynamic", "*", "Guard", PluginMode.ENFORCE, 10, "{}", null)),
                List.of(),
                "admin");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            var refreshed = JdbcResolvedToolPolicyLoader.resolveKeys(
                    c,
                    JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, false)),
                    Set.of(),
                    Set.of("other", "dynamic"));
            c.commit();
            assertThat(refreshed.noToolBindingsForTeam("dynamic")).isFalse();
            assertThat(refreshed).isNotEqualTo(initial);
            assertThatThrownBy(() -> refreshed.resolveTools(Set.of("dynamic"), "arbitrary-upstream-tool"))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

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
                        "team-b", "agent", "Other", PluginMode.ENFORCE, 3, "{}", "ignore", null),
                "admin");
        JdbcPluginPolicySnapshotLoader.Snapshot snapshot;
        JdbcPluginPolicySnapshotLoader.Snapshot resolved;
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            snapshot = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            resolved = JdbcResolvedToolPolicyLoader.resolveKeys(
                    c,
                    snapshot,
                    Set.of(
                            new JdbcPluginPolicySnapshotLoader.ToolKey("team-a", "tool"),
                            new JdbcPluginPolicySnapshotLoader.ToolKey("TEAM-A", "TOOL"),
                            new JdbcPluginPolicySnapshotLoader.ToolKey("team-a", "missing")));
            c.commit();
        }
        resolved.requireProductionSafeResolution(true, false);
        assertThat(resolved.resolveTools(Set.of("team-a"), "tool")).isEqualTo(tools.resolve(Set.of("team-a"), "tool"));
        assertThat(resolved.resolveTools(Set.of("TEAM-A"), "TOOL")).isEqualTo(tools.resolve(Set.of("TEAM-A"), "TOOL"));
        assertThat(resolved.resolveTools(Set.of("team-a"), "missing"))
                .isEqualTo(tools.resolve(Set.of("team-a"), "missing"));
        assertThatThrownBy(() -> resolved.resolveTools(Set.of("team-a"), "not-loaded"))
                .isInstanceOf(IllegalStateException.class);
        var overLimit = new java.util.LinkedHashSet<JdbcPluginPolicySnapshotLoader.ToolKey>();
        for (int i = 0; i < 257; i++) {
            overLimit.add(new JdbcPluginPolicySnapshotLoader.ToolKey("team-a", "tool-" + i));
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            assertThat(JdbcResolvedToolPolicyLoader.resolveKeys(c, snapshot, overLimit))
                    .isSameAs(snapshot);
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
        for (String method : List.of(
                "tools/list",
                "resources/list",
                "resources/templates/list",
                "prompts/list",
                "server/discover",
                "notifications/cancelled")) {
            snapshot.requireProductionSafeMcpMethod(method);
        }
        assertThatThrownBy(() -> snapshot.requireProductionSafeMcpMethod("tools/call"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> snapshot.requireProductionSafeMcpMethod("resources/read"))
                .isInstanceOf(IllegalStateException.class);
        var missingRuntime = new JdbcPluginPolicySnapshotLoader.Snapshot(
                snapshot.capabilities(), null, snapshot.toolBindings(), snapshot.agentBindings());
        assertThatThrownBy(() -> missingRuntime.requireProductionSafeMcpMethod("tools/list"))
                .isInstanceOf(IllegalStateException.class);
        for (Set<String> teams :
                List.of(Set.of("team-a"), Set.of("team-b"), Set.of("team-a", "team-b"), Set.<String>of())) {
            assertThat(snapshot.resolveTools(teams, "tool")).isEqualTo(tools.resolve(teams, "tool"));
        }
        assertThat(snapshot.resolveAgents("team-a", "agent")).isEqualTo(agents.resolve("team-a", "agent"));
        assertThat(snapshot.resolveAgents("team-a", "agent")).singleElement().satisfies(b -> assertThat(b.mode())
                .isEqualTo(PluginMode.DISABLED));
        assertThat(snapshot.resolveAgents("team-b", "agent")).isEqualTo(agents.resolve("team-b", "agent"));
        var agentKeys = Set.of(
                new JdbcPluginPolicySnapshotLoader.AgentKey("team-a", "agent"),
                new JdbcPluginPolicySnapshotLoader.AgentKey("team-b", "agent"));
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            assertThat(JdbcResolvedAgentPolicyLoader.resolveKeys(c, snapshot, agentKeys))
                    .isSameAs(snapshot);
            c.commit();
        }
        agents.deleteById(snapshot.resolveAgents("team-a", "agent").getFirst().id());
        agents.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        "team-a", "agent", "Guard", PluginMode.DISABLED, 7, "{}", "fail", null),
                "admin");
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            var withoutDisable = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            var preResolved = JdbcResolvedAgentPolicyLoader.resolveKeys(c, withoutDisable, agentKeys);
            c.commit();
            preResolved.requireProductionSafeResolution(false, true);
            assertThat(preResolved.resolveAgents("team-a", "agent")).isEqualTo(agents.resolve("team-a", "agent"));
            assertThat(preResolved.resolveAgents("team-a", "agent"))
                    .singleElement()
                    .satisfies(binding -> assertThat(binding.mode()).isEqualTo(PluginMode.DISABLED));
            assertThat(preResolved.resolveAgents("team-b", "agent")).isEqualTo(agents.resolve("team-b", "agent"));
            assertThatThrownBy(() -> preResolved.resolveAgents("team-a", "unknown"))
                    .isInstanceOf(IllegalStateException.class);
        }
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
        assertThat(resolved.resolveTools(Set.of("team-a"), "tool")).hasSize(2);
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            var newer = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            var refreshed = JdbcResolvedToolPolicyLoader.resolveKeys(
                    c, newer, Set.of(new JdbcPluginPolicySnapshotLoader.ToolKey("team-a", "tool")));
            c.commit();
            assertThat(refreshed.resolveTools(Set.of("team-a"), "tool"))
                    .isEqualTo(tools.resolve(Set.of("team-a"), "tool"));
            assertThat(refreshed.resolveTools(Set.of("team-a"), "tool")).hasSize(1);
        }
    }

    @Test
    void missingCapabilitiesAndWeakIsolationFailClosed() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:plugin_empty_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection()) {
            assertThatThrownBy(() -> JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, false, false)))
                    .isInstanceOf(IllegalArgumentException.class);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
            c.setAutoCommit(false);
            assertThatThrownBy(() -> JdbcPluginPolicySnapshotLoader.load(
                            c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, false, false)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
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
            c.setAutoCommit(false);
            var snapshot = JdbcPluginPolicySnapshotLoader.load(
                    c, new JdbcPluginPolicySnapshotLoader.Capabilities(false, true, true));
            snapshot.requireProductionSafeResolution(true, true);
        }
    }
}
