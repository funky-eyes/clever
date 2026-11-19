package icu.funkye.clever.auth;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Authoritative authorization envelope for a workload identity.
 *
 * <p>The workload is a second security principal, not an annotation. When a human delegates a request
 * to a workload, the effective permission and team scope is the intersection of both principals.
 * A workload therefore cannot broaden the human user's authority.</p>
 */
public record WorkloadAuthorization(Set<String> permissions, Set<String> teams) {
    public WorkloadAuthorization {
        permissions = copyNonBlank(permissions == null ? Set.of() : permissions, "workload permission");
        teams = teams == null ? null : copyNonBlank(teams, "workload team");
    }

    /**
     * Binds an authenticated human principal to a workload and returns the least-privilege effective principal.
     * A null team set means unrestricted team scope; an empty set means public-only.
     */
    public Principal restrictUser(Principal user, WorkloadIdentity workload) {
        if (user == null || user.userIdentity() == null) {
            throw new IllegalArgumentException("authoritative user identity is required for delegated workload access");
        }
        if (workload == null) throw new IllegalArgumentException("workload identity is required");

        Set<String> effectiveGlobal = intersectPermissions(user.permissions(), permissions);
        Set<String> effectiveTeams = intersectScope(user.teams(), teams);
        Map<String, Set<String>> effectiveTeamPermissions = intersectTeamPermissions(user, effectiveTeams);

        // Workload delegation must never retain an administrative bypass. Every operation is evaluated against
        // the effective intersection above, including a global administrator delegating to a narrow workload.
        return new Principal(
                user.subject(),
                user.credentialType(),
                effectiveGlobal,
                effectiveTeamPermissions,
                effectiveTeams,
                false,
                user.userIdentity(),
                workload);
    }

    public boolean allows(String permission, String teamId) {
        if (!containsPermission(permissions, permission)) return false;
        return teamId == null || teams == null || teams.contains(teamId);
    }

    private Map<String, Set<String>> intersectTeamPermissions(Principal user, Set<String> effectiveTeams) {
        LinkedHashMap<String, Set<String>> result = new LinkedHashMap<>();
        Set<String> candidates;
        if (effectiveTeams == null) {
            candidates = user.teamPermissions().keySet();
        } else {
            candidates = effectiveTeams;
        }
        for (String team : candidates) {
            LinkedHashSet<String> userForTeam = new LinkedHashSet<>(user.permissions());
            Set<String> scoped = user.teamPermissions().get(team);
            if (scoped != null) userForTeam.addAll(scoped);
            Set<String> effective = intersectPermissions(userForTeam, permissions);
            if (!effective.isEmpty()) result.put(team, effective);
        }
        return Map.copyOf(result);
    }

    static Set<String> intersectPermissions(Set<String> left, Set<String> right) {
        Set<String> a = left == null ? Set.of() : left;
        Set<String> b = right == null ? Set.of() : right;
        if (a.contains("*")) return Set.copyOf(b);
        if (b.contains("*")) return Set.copyOf(a);
        LinkedHashSet<String> intersection = new LinkedHashSet<>(a);
        intersection.retainAll(b);
        return Set.copyOf(intersection);
    }

    static Set<String> intersectScope(Set<String> left, Set<String> right) {
        if (left == null) return right == null ? null : Set.copyOf(right);
        if (right == null) return Set.copyOf(left);
        LinkedHashSet<String> intersection = new LinkedHashSet<>(left);
        intersection.retainAll(right);
        return Set.copyOf(intersection);
    }

    private static boolean containsPermission(Set<String> values, String permission) {
        return values.contains("*") || values.contains(permission);
    }

    private static Set<String> copyNonBlank(Set<String> values, String label) {
        LinkedHashSet<String> copy = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
            copy.add(value.trim());
        }
        return Set.copyOf(copy);
    }
}
