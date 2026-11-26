package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.plugins.ToolPluginBindingStore;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves a bounded set of catalog policy keys with the database's own equality and ordering rules. */
final class JdbcResolvedToolPolicyLoader {
    private static final int MAX_TARGETS = 256;
    private static final int MAX_BINDINGS = 20_000;
    private static final String SQL =
            "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                    + "FROM clever_tool_plugin_binding WHERE team_id IN (?) "
                    + "AND (tool_name=? OR tool_name='*') ORDER BY priority, CASE WHEN tool_name=? THEN 0 ELSE 1 END, plugin_id,id";

    private JdbcResolvedToolPolicyLoader() {}

    static JdbcPluginPolicySnapshotLoader.Snapshot resolve(
            Connection connection,
            JdbcGatewayToolSnapshotLoader.Snapshot catalog,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws Exception {
        if (policy == null
                || !policy.capabilities().toolBindings()
                || policy.toolBindings().isEmpty()
                || (policy.runtime() != null
                        && Boolean.FALSE.equals(policy.runtime().globallyEnabled()))) return policy;
        var keys = new LinkedHashSet<JdbcPluginPolicySnapshotLoader.ToolKey>();
        Map<String, Set<String>> toolsById = new LinkedHashMap<>();
        Map<String, Set<String>> agentsById = new LinkedHashMap<>();
        Map<String, Set<String>> servicesById = new LinkedHashMap<>();
        for (var tool : catalog.listTools(true)) {
            if (!add(keys, toolsById, tool.id(), tool.teamId(), tool.name())) return policy;
        }
        var discovery = catalog.discovery();
        if (discovery.capabilities().localTools()) {
            for (var tool : discovery.localTools()) {
                if (!add(keys, toolsById, tool.id(), tool.teamId(), tool.name())) return policy;
            }
        }
        if (discovery.capabilities().a2a()) {
            for (var agent : discovery.agents()) {
                if (!add(keys, agentsById, agent.id(), agent.teamId(), "a2a_" + agent.name())) return policy;
            }
        }
        if (discovery.capabilities().grpc()) {
            var discoveries = discovery.discoveries();
            for (var service : discovery.services()) {
                var current = discoveries.get(service.id());
                if (current == null || !current.reachable() || current.configVersion() != service.version()) continue;
                for (var method : current.methods()) {
                    if (!method.clientStreaming()
                            && !method.serverStreaming()
                            && !add(
                                    keys,
                                    servicesById,
                                    service.id(),
                                    service.teamId(),
                                    GrpcMcpToolProvider.toolName(service, method))) return policy;
                }
            }
        }
        // Virtual Servers can override the selected Tool's team for binding resolution.
        for (var server : discovery.servers().values()) {
            if (!addServerTargets(keys, server.teamId(), server.toolIds(), toolsById)
                    || !addServerTargets(keys, server.teamId(), server.a2aAgentIds(), agentsById)
                    || !addServerTargets(keys, server.teamId(), server.grpcServiceIds(), servicesById)) return policy;
        }
        Set<String> directTeams = new LinkedHashSet<>();
        for (var gateway : catalog.listGateways()) {
            String team = gateway.teamId();
            if (team == null || team.isBlank()) continue;
            team = team.trim();
            if (team.length() > 128) continue;
            if (!directTeams.contains(team) && directTeams.size() >= MAX_TARGETS) continue;
            directTeams.add(team);
        }
        return resolveKeys(connection, policy, keys, directTeams);
    }

    static JdbcPluginPolicySnapshotLoader.Snapshot resolveKeys(
            Connection connection,
            JdbcPluginPolicySnapshotLoader.Snapshot policy,
            Set<JdbcPluginPolicySnapshotLoader.ToolKey> keys)
            throws Exception {
        return resolveKeys(connection, policy, keys, Set.of());
    }

    static JdbcPluginPolicySnapshotLoader.Snapshot resolveKeys(
            Connection connection,
            JdbcPluginPolicySnapshotLoader.Snapshot policy,
            Set<JdbcPluginPolicySnapshotLoader.ToolKey> keys,
            Set<String> directTeams)
            throws Exception {
        if (keys.size() > MAX_TARGETS || directTeams.size() > MAX_TARGETS) return policy;
        Map<JdbcPluginPolicySnapshotLoader.ToolKey, List<ToolPluginBindingStore.Binding>> resolved =
                new LinkedHashMap<>();
        int count = 0;
        try (var statement = connection.prepareStatement(SQL)) {
            for (var key : keys) {
                statement.setString(1, key.team());
                statement.setString(2, key.tool());
                statement.setString(3, key.tool());
                var bindings = new ArrayList<ToolPluginBindingStore.Binding>();
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        if (++count > MAX_BINDINGS) return policy;
                        bindings.add(JdbcToolPluginBindingStore.read(rows));
                    }
                }
                resolved.put(key, bindings);
            }
        }
        Set<String> unboundTeams = new LinkedHashSet<>();
        try (var statement =
                connection.prepareStatement("SELECT team_id FROM clever_tool_plugin_binding WHERE team_id=? LIMIT 1")) {
            for (String team : directTeams) {
                statement.setString(1, team);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) unboundTeams.add(team);
                }
            }
        }
        return new JdbcPluginPolicySnapshotLoader.Snapshot(
                policy.capabilities(),
                policy.runtime(),
                policy.toolBindings(),
                policy.agentBindings(),
                resolved,
                null,
                unboundTeams);
    }

    private static boolean add(
            Set<JdbcPluginPolicySnapshotLoader.ToolKey> keys,
            Map<String, Set<String>> namesById,
            String id,
            String team,
            String name) {
        if (name == null || name.isBlank() || name.trim().length() > 512) return false;
        String normalized = name.trim();
        namesById.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(normalized);
        return addKey(keys, team, normalized);
    }

    private static boolean addServerTargets(
            Set<JdbcPluginPolicySnapshotLoader.ToolKey> keys,
            String team,
            Set<String> ids,
            Map<String, Set<String>> namesById) {
        for (String id : ids) {
            for (String name : namesById.getOrDefault(id, Set.of())) {
                if (!addKey(keys, team, name)) return false;
            }
        }
        return true;
    }

    private static boolean addKey(Set<JdbcPluginPolicySnapshotLoader.ToolKey> keys, String team, String name) {
        if (team == null || team.isBlank()) return true;
        String normalized = team.trim();
        if (normalized.length() > 128) return false;
        keys.add(new JdbcPluginPolicySnapshotLoader.ToolKey(normalized, name));
        return keys.size() <= MAX_TARGETS;
    }
}
