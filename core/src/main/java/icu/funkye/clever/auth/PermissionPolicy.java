package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;

/** Combines ContextForge's two layers: Can See? AND Can Do? */
public final class PermissionPolicy {
    private PermissionPolicy() {}

    public static boolean can(
            Principal principal, String permission, Visibility visibility, String teamId, String ownerId) {
        if (!AccessPolicy.canSee(principal, visibility, teamId, ownerId)) return false;
        // AUTH_REQUIRED=false is a deliberate development mode: anonymous callers get public data only.
        if (!principal.authenticated()) return visibility == Visibility.PUBLIC;
        if (visibility == Visibility.TEAM) return principal.hasPermission(permission, teamId);
        return principal.hasPermission(permission);
    }

    public static void requireForTarget(
            Principal principal, String permission, Visibility visibility, String teamId, String ownerId) {
        if (principal.adminBypass()) return;
        if (visibility == Visibility.TEAM) {
            if (teamId == null
                    || principal.teams() == null
                    || !principal.teams().contains(teamId)) {
                throw new IllegalArgumentException("Cannot operate outside the credential team scope");
            }
            if (!principal.hasPermission(permission, teamId)) {
                throw new IllegalArgumentException("Missing permission " + permission + " for team " + teamId);
            }
            return;
        }
        if (visibility == Visibility.PRIVATE && ownerId != null && !ownerId.equals(principal.subject())) {
            throw new IllegalArgumentException("Cannot assign a private resource to another owner");
        }
        if (!principal.hasPermission(permission))
            throw new IllegalArgumentException("Missing permission: " + permission);
    }
}
