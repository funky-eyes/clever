package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;

import java.sql.Connection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Pre-resolves Agent policies that cannot require a durable disable during request execution. */
final class JdbcResolvedAgentPolicyLoader {
    private static final int MAX_TARGETS = 256;
    private static final int MAX_BINDINGS = 20_000;
    private static final String SQL =
            "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                    + "FROM clever_a2a_agent_plugin_binding WHERE team_id=? AND (agent_name='*' OR agent_name=?) "
                    + "ORDER BY priority, CASE WHEN agent_name=? THEN 0 ELSE 1 END, plugin_id,id";

    private JdbcResolvedAgentPolicyLoader() {}

    static JdbcPluginPolicySnapshotLoader.Snapshot resolve(
            Connection connection,
            JdbcGatewayToolSnapshotLoader.Snapshot catalog,
            JdbcPluginPolicySnapshotLoader.Snapshot policy)
            throws Exception {
        if (policy == null
                || !policy.capabilities().agentBindings()
                || policy.agentBindings().isEmpty()
                || !catalog.discovery().capabilities().a2a()
                || (policy.runtime() != null
                        && Boolean.FALSE.equals(policy.runtime().globallyEnabled()))) return policy;
        Set<JdbcPluginPolicySnapshotLoader.AgentKey> keys = new LinkedHashSet<>();
        for (var agent : catalog.discovery().agents()) {
            if (agent.teamId() == null || agent.teamId().isBlank()) continue;
            if (agent.name() == null || agent.name().isBlank()) return policy;
            String team = agent.teamId().trim();
            String name = agent.name().trim();
            if (team.length() > 128 || name.length() > 512) return policy;
            keys.add(new JdbcPluginPolicySnapshotLoader.AgentKey(team, name));
            if (keys.size() > MAX_TARGETS) return policy;
        }
        return resolveKeys(connection, policy, keys);
    }

    static JdbcPluginPolicySnapshotLoader.Snapshot resolveKeys(
            Connection connection,
            JdbcPluginPolicySnapshotLoader.Snapshot policy,
            Set<JdbcPluginPolicySnapshotLoader.AgentKey> keys)
            throws Exception {
        if (keys.size() > MAX_TARGETS
                || policy.agentBindings().stream()
                        .anyMatch(
                                binding -> !"fail".equals(binding.onError()) && !"ignore".equals(binding.onError()))) {
            return policy;
        }
        Map<JdbcPluginPolicySnapshotLoader.AgentKey, List<A2AAgentPluginBindingStore.Binding>> resolved =
                new LinkedHashMap<>();
        int count = 0;
        try (var statement = connection.prepareStatement(SQL)) {
            for (var key : keys) {
                statement.setString(1, key.team());
                statement.setString(2, key.agent());
                statement.setString(3, key.agent());
                Map<String, A2AAgentPluginBindingStore.Binding> wildcard = new LinkedHashMap<>();
                Map<String, A2AAgentPluginBindingStore.Binding> exact = new LinkedHashMap<>();
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        if (++count > MAX_BINDINGS) return policy;
                        var binding = JdbcA2AAgentPluginBindingStore.read(rows);
                        var target = binding.agentName().equals(key.agent()) ? exact : wildcard;
                        target.put(binding.pluginId().toLowerCase(Locale.ROOT), binding);
                    }
                }
                wildcard.putAll(exact);
                resolved.put(
                        key,
                        wildcard.values().stream()
                                .sorted(Comparator.comparingInt(A2AAgentPluginBindingStore.Binding::priority)
                                        .thenComparing(A2AAgentPluginBindingStore.Binding::pluginId))
                                .toList());
            }
        }
        return new JdbcPluginPolicySnapshotLoader.Snapshot(
                policy.capabilities(),
                policy.runtime(),
                policy.toolBindings(),
                policy.agentBindings(),
                policy.resolvedToolBindings(),
                resolved,
                policy.teamsWithoutToolBindings());
    }
}
