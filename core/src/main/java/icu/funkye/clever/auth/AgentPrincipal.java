package icu.funkye.clever.auth;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Authenticated second credential representing the calling AI agent/application.
 *
 * <p>The owner subject identifies who issued the credential for audit/revocation only. It never
 * replaces the human principal for PRIVATE ownership checks.</p>
 */
public record AgentPrincipal(
        String id,
        String name,
        String ownerSubject,
        Set<String> permissions,
        Set<String> teams,
        long issuedAt,
        long expiresAt) {

    public AgentPrincipal {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("agent id is required");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("agent name is required");
        if (ownerSubject == null || ownerSubject.isBlank()) throw new IllegalArgumentException("agent owner is required");
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        if (expiresAt <= issuedAt) throw new IllegalArgumentException("agent credential expiry must follow issue time");
    }

    public boolean hasPermission(String permission) {
        return permissions.contains("*") || permissions.contains(permission);
    }

    /** null team scope means global; an empty set means public-only. */
    public boolean allowsTeam(String teamId) {
        return teams == null || (teamId != null && teams.contains(teamId));
    }

    /**
     * Builds the effective data-plane principal as human AND agent. The human subject is retained,
     * while permissions and team scope are intersected. A human administrator keeps visibility bypass
     * only when the agent itself is globally scoped; action permissions are still replaced by the
     * human/agent intersection, so this does not restore the human administrator's wildcard actions.
     */
    public Principal constrain(Principal human) {
        if (human == null || !human.authenticated()) {
            throw new IllegalArgumentException("Authenticated human principal is required");
        }
        Set<String> effectiveTeams = intersectTeams(human.teams(), teams);
        Set<String> effectiveGlobal = intersectPermissions(human.permissions(), permissions);
        LinkedHashMap<String, Set<String>> scoped = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : human.teamPermissions().entrySet()) {
            if (effectiveTeams != null && !effectiveTeams.contains(entry.getKey())) continue;
            LinkedHashSet<String> applicable = new LinkedHashSet<>(human.permissions());
            applicable.addAll(entry.getValue());
            Set<String> constrained = intersectPermissions(applicable, permissions);
            if (!constrained.isEmpty()) scoped.put(entry.getKey(), constrained);
        }
        boolean visibilityBypass = human.adminBypass() && teams == null;
        return new Principal(human.subject(), human.credentialType(), effectiveGlobal,
                Map.copyOf(scoped), effectiveTeams, visibilityBypass);
    }

    private static Set<String> intersectTeams(Set<String> human, Set<String> agent) {
        if (human == null) return agent == null ? null : Set.copyOf(agent);
        if (agent == null) return Set.copyOf(human);
        LinkedHashSet<String> result = new LinkedHashSet<>(human);
        result.retainAll(agent);
        return Set.copyOf(result);
    }

    private static Set<String> intersectPermissions(Set<String> left, Set<String> right) {
        if (left.contains("*")) return Set.copyOf(right);
        if (right.contains("*")) return Set.copyOf(left);
        LinkedHashSet<String> result = new LinkedHashSet<>(left);
        result.retainAll(right);
        return Set.copyOf(result);
    }
}
