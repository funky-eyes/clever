package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;

/** Combines ContextForge's two layers: Can See? AND Can Do? */
public final class PermissionPolicy {
    private PermissionPolicy() {}

    public static boolean can(Principal principal, String permission, Visibility visibility,
                              String teamId, String ownerId) {
        if (!AccessPolicy.canSee(principal, visibility, teamId, ownerId)) return false;
        // AUTH_REQUIRED=false is a deliberate development mode: anonymous callers get public data only.
        if (!principal.authenticated()) return visibility == Visibility.PUBLIC;
        if (visibility == Visibility.TEAM) return principal.hasPermission(permission, teamId);
        return principal.hasPermission(permission);
    }

    /**
     * MCP data-plane authorization preserves human visibility/PRIVATE ownership and then intersects
     * action permission plus TEAM scope with the optional authenticated agent credential.
     */
    public static boolean can(GatewayRequest request, String permission, Visibility visibility,
                              String teamId, String ownerId) {
        Principal human = request.principal();
        if (!AccessPolicy.canSee(human, visibility, teamId, ownerId)) return false;
        if (!human.authenticated()) return request.agentPrincipal() == null && visibility == Visibility.PUBLIC;
        if (visibility == Visibility.TEAM) return request.hasPermission(permission, teamId);
        return request.hasPermission(permission);
    }

    public static void requireForTarget(Principal principal, String permission, Visibility visibility,
                                        String teamId, String ownerId) {
        if (principal.adminBypass()) return;
        if (visibility == Visibility.TEAM) {
            if (teamId == null || principal.teams() == null || !principal.teams().contains(teamId)) {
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
        if (!principal.hasPermission(permission)) throw new IllegalArgumentException("Missing permission: " + permission);
    }
}
