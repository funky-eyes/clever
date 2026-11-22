package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingStore;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Loads plugin runtime overrides and bindings on a caller-owned consistent transaction.
 * Not wired into request handling: SQL collation parity and durable on-error disable must be established first.
 */
public final class JdbcPluginPolicySnapshotLoader {
    public record Capabilities(boolean runtime, boolean toolBindings, boolean agentBindings) {}

    private JdbcPluginPolicySnapshotLoader() {}

    public static Snapshot load(Connection connection, Capabilities capabilities) throws Exception {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(capabilities, "capabilities");
        if (connection.getAutoCommit()) throw new IllegalArgumentException("A caller-owned transaction is required");
        int isolation = connection.getTransactionIsolation();
        boolean h2 = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        if (isolation != Connection.TRANSACTION_SERIALIZABLE
                && (h2 || isolation != Connection.TRANSACTION_REPEATABLE_READ)) {
            throw new IllegalArgumentException("A consistent snapshot transaction is required");
        }
        PluginRuntimeStore.Snapshot runtime =
                capabilities.runtime() ? JdbcPluginRuntimeStore.snapshot(connection) : null;
        List<ToolPluginBindingStore.Binding> tools = new ArrayList<>();
        if (capabilities.toolBindings()) {
            try (var statement = connection.prepareStatement(
                            "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_tool_plugin_binding");
                    var rows = statement.executeQuery()) {
                while (rows.next()) tools.add(JdbcToolPluginBindingStore.read(rows));
            }
        }
        List<A2AAgentPluginBindingStore.Binding> agents = new ArrayList<>();
        if (capabilities.agentBindings()) {
            try (var statement = connection.prepareStatement(
                            "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_a2a_agent_plugin_binding");
                    var rows = statement.executeQuery()) {
                while (rows.next()) agents.add(JdbcA2AAgentPluginBindingStore.read(rows));
            }
        }
        return new Snapshot(capabilities, runtime, tools, agents);
    }

    public record Snapshot(
            Capabilities capabilities,
            PluginRuntimeStore.Snapshot runtime,
            List<ToolPluginBindingStore.Binding> toolBindings,
            List<A2AAgentPluginBindingStore.Binding> agentBindings) {
        public Snapshot {
            Objects.requireNonNull(capabilities);
            toolBindings = List.copyOf(toolBindings);
            agentBindings = List.copyOf(agentBindings);
        }

        public PluginRuntimeStore.Snapshot runtimeSnapshot() {
            if (!capabilities.runtime()) throw new IllegalStateException("Plugin runtime snapshot is unavailable");
            return runtime;
        }

        /** Checks whether plugin execution can use this generation without resolving unsupported bindings. */
        public void requireProductionSafeExecution() {
            if (capabilities.runtime() && runtime != null && Boolean.FALSE.equals(runtime.globallyEnabled())) return;
            requireProductionSafeResolution(capabilities.toolBindings(), capabilities.agentBindings());
        }

        /**
         * Fails closed before using this prototype for production binding decisions.
         * Database-specific equality and ordering are not reproduced by the Java resolvers.
         * An empty, present binding set is safe for the corresponding kind at this snapshot
         * generation; freshness and later writes remain the caller's responsibility.
         */
        public void requireProductionSafeResolution(boolean toolsRequired, boolean agentsRequired) {
            if (toolsRequired && (!capabilities.toolBindings() || !toolBindings.isEmpty())) {
                throw new IllegalStateException("Tool plugin binding snapshot compatibility is not established");
            }
            if (agentsRequired && (!capabilities.agentBindings() || !agentBindings.isEmpty())) {
                throw new IllegalStateException("A2A plugin binding snapshot compatibility is not established");
            }
        }

        public List<ToolPluginBindingStore.Binding> resolveTools(Set<String> rawTeams, String rawName) {
            if (!capabilities.toolBindings()) throw new IllegalStateException("Tool binding snapshot is unavailable");
            String name = required(rawName, "tool name", 512);
            Set<String> teams = new java.util.LinkedHashSet<>();
            if (rawTeams != null) for (String team : rawTeams) teams.add(required(team, "team id", 128));
            if (teams.size() > 256)
                throw new IllegalArgumentException("at most 256 teams may participate in plugin binding resolution");
            return toolBindings.stream()
                    .filter(b -> teams.contains(b.teamId())
                            && (b.toolName().equals(name) || b.toolName().equals("*")))
                    .sorted(Comparator.comparingInt(ToolPluginBindingStore.Binding::priority)
                            .thenComparingInt(b -> b.toolName().equals(name) ? 0 : 1)
                            .thenComparing(ToolPluginBindingStore.Binding::pluginId)
                            .thenComparing(ToolPluginBindingStore.Binding::id))
                    .toList();
        }

        public List<A2AAgentPluginBindingStore.Binding> resolveAgents(String rawTeam, String rawName) {
            if (!capabilities.agentBindings()) throw new IllegalStateException("A2A binding snapshot is unavailable");
            String team = required(rawTeam, "team id", 128);
            String name = required(rawName, "agent name", 512);
            Map<String, A2AAgentPluginBindingStore.Binding> wildcard = new LinkedHashMap<>();
            Map<String, A2AAgentPluginBindingStore.Binding> exact = new LinkedHashMap<>();
            agentBindings.stream()
                    .filter(b -> b.teamId().equals(team)
                            && (b.agentName().equals(name) || b.agentName().equals("*")))
                    .sorted(Comparator.comparingInt(A2AAgentPluginBindingStore.Binding::priority)
                            .thenComparingInt(b -> b.agentName().equals(name) ? 0 : 1)
                            .thenComparing(A2AAgentPluginBindingStore.Binding::pluginId)
                            .thenComparing(A2AAgentPluginBindingStore.Binding::id))
                    .forEach(b -> (b.agentName().equals(name) ? exact : wildcard)
                            .put(b.pluginId().toLowerCase(Locale.ROOT), b));
            wildcard.putAll(exact);
            return wildcard.values().stream()
                    .sorted(Comparator.comparingInt(A2AAgentPluginBindingStore.Binding::priority)
                            .thenComparing(A2AAgentPluginBindingStore.Binding::pluginId))
                    .toList();
        }
    }

    private static String required(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(field + " is required");
        String value = raw.trim();
        if (value.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return value;
    }
}
