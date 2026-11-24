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
 * Request handling may use nonempty bindings only when database-resolved target keys are present.
 * Agent policies requiring durable failure-triggered disable remain on the JDBC path.
 */
public final class JdbcPluginPolicySnapshotLoader {
    public record Capabilities(boolean runtime, boolean toolBindings, boolean agentBindings) {}

    public record ToolKey(String team, String tool) {}

    public record AgentKey(String team, String agent) {}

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
            List<A2AAgentPluginBindingStore.Binding> agentBindings,
            Map<ToolKey, List<ToolPluginBindingStore.Binding>> resolvedToolBindings,
            Map<AgentKey, List<A2AAgentPluginBindingStore.Binding>> resolvedAgentBindings,
            Set<String> teamsWithoutToolBindings) {
        public Snapshot(
                Capabilities capabilities,
                PluginRuntimeStore.Snapshot runtime,
                List<ToolPluginBindingStore.Binding> toolBindings,
                List<A2AAgentPluginBindingStore.Binding> agentBindings) {
            this(capabilities, runtime, toolBindings, agentBindings, null, null, Set.of());
        }

        public Snapshot(
                Capabilities capabilities,
                PluginRuntimeStore.Snapshot runtime,
                List<ToolPluginBindingStore.Binding> toolBindings,
                List<A2AAgentPluginBindingStore.Binding> agentBindings,
                Map<ToolKey, List<ToolPluginBindingStore.Binding>> resolvedToolBindings) {
            this(capabilities, runtime, toolBindings, agentBindings, resolvedToolBindings, null, Set.of());
        }

        public Snapshot(
                Capabilities capabilities,
                PluginRuntimeStore.Snapshot runtime,
                List<ToolPluginBindingStore.Binding> toolBindings,
                List<A2AAgentPluginBindingStore.Binding> agentBindings,
                Map<ToolKey, List<ToolPluginBindingStore.Binding>> resolvedToolBindings,
                Map<AgentKey, List<A2AAgentPluginBindingStore.Binding>> resolvedAgentBindings) {
            this(
                    capabilities,
                    runtime,
                    toolBindings,
                    agentBindings,
                    resolvedToolBindings,
                    resolvedAgentBindings,
                    Set.of());
        }

        public Snapshot {
            Objects.requireNonNull(capabilities);
            toolBindings = List.copyOf(toolBindings);
            agentBindings = List.copyOf(agentBindings);
            if (resolvedToolBindings != null) {
                var immutable = new LinkedHashMap<ToolKey, List<ToolPluginBindingStore.Binding>>();
                resolvedToolBindings.forEach((key, value) -> immutable.put(key, List.copyOf(value)));
                resolvedToolBindings = Map.copyOf(immutable);
            }
            if (resolvedAgentBindings != null) {
                var immutable = new LinkedHashMap<AgentKey, List<A2AAgentPluginBindingStore.Binding>>();
                resolvedAgentBindings.forEach((key, value) -> immutable.put(key, List.copyOf(value)));
                resolvedAgentBindings = Map.copyOf(immutable);
            }
            teamsWithoutToolBindings = Set.copyOf(teamsWithoutToolBindings);
        }

        /** Proves absence using database equality in the same transaction as this generation. */
        public boolean noToolBindingsForTeam(String team) {
            if (!capabilities.toolBindings()) return false;
            if (team == null || team.isBlank()) return true;
            String normalized = team.trim();
            if (normalized.length() > 128) return false;
            return toolBindings.isEmpty() || teamsWithoutToolBindings.contains(normalized);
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

        /** These methods run global MCP hooks only; they do not resolve Tool or Agent bindings. */
        public void requireProductionSafeMcpMethod(String method) {
            if ("tools/list".equals(method)
                    || "resources/list".equals(method)
                    || "resources/templates/list".equals(method)
                    || "prompts/list".equals(method)
                    || "server/discover".equals(method)
                    || "notifications/cancelled".equals(method)) {
                if (capabilities.runtime() && runtime == null)
                    throw new IllegalStateException("Plugin runtime snapshot is unavailable");
                return;
            }
            requireProductionSafeExecution();
        }

        /**
         * Fails closed before using this prototype for production binding decisions.
         * An empty, present binding set is safe; nonempty Tool bindings require target-specific results
         * resolved by the database in the same transaction. Agent bindings with failure-triggered
         * durable disable are not eligible for this path.
         * Freshness and later writes remain the caller's responsibility.
         */
        public void requireProductionSafeResolution(boolean toolsRequired, boolean agentsRequired) {
            if (toolsRequired
                    && (!capabilities.toolBindings() || (!toolBindings.isEmpty() && resolvedToolBindings == null))) {
                throw new IllegalStateException("Tool plugin binding snapshot compatibility is not established");
            }
            if (agentsRequired
                    && (!capabilities.agentBindings() || (!agentBindings.isEmpty() && resolvedAgentBindings == null))) {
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
            if (resolvedToolBindings != null) {
                if (teams.isEmpty()) return List.of();
                if (teams.size() != 1) throw new IllegalStateException("Multi-team snapshot resolution is unavailable");
                var bindings =
                        resolvedToolBindings.get(new ToolKey(teams.iterator().next(), name));
                if (bindings == null && noToolBindingsForTeam(teams.iterator().next())) return List.of();
                if (bindings == null) throw new IllegalStateException("Tool binding snapshot target is unavailable");
                return bindings;
            }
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
            if (resolvedAgentBindings != null) {
                var bindings = resolvedAgentBindings.get(new AgentKey(team, name));
                if (bindings == null) throw new IllegalStateException("A2A binding snapshot target is unavailable");
                return bindings;
            }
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
