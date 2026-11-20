package icu.funkye.clever.auth;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Pure team-scope and permission assembly after the caller validates the user and loads role grants. */
public final class PrincipalResolution {
    private PrincipalResolution() {}

    public static Set<String> effectiveTeams(
            boolean admin, Set<String> memberships, Set<String> narrowedTeams, boolean narrowingRequested) {
        if (admin) return null;
        if (!narrowingRequested || narrowedTeams == null || narrowedTeams.isEmpty()) return memberships;
        LinkedHashSet<String> intersection = new LinkedHashSet<>(memberships);
        intersection.retainAll(narrowedTeams);
        return Set.copyOf(intersection);
    }

    public static Principal assemble(
            String userId,
            CredentialType type,
            boolean admin,
            Set<String> effectiveTeams,
            Set<String> globalPermissions,
            Map<String, ? extends Set<String>> scopedPermissions) {
        LinkedHashSet<String> global = new LinkedHashSet<>(globalPermissions);
        if (admin) global.add("*");
        Map<String, Set<String>> scoped = new LinkedHashMap<>();
        if (effectiveTeams != null) {
            scopedPermissions.forEach((team, permissions) -> {
                if (effectiveTeams.contains(team)) scoped.put(team, Set.copyOf(permissions));
            });
        }
        return new Principal(userId, type, Set.copyOf(global), Map.copyOf(scoped), effectiveTeams, admin);
    }
}
