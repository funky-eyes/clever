package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;

public final class AccessPolicy {
    private AccessPolicy() {}

    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal.adminBypass()) return true;
        if (visibility == Visibility.PUBLIC) return true;
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping.
        if (principal.teams() == null || principal.teams().isEmpty()) return false;
        if (visibility == Visibility.TEAM) return teamId != null && principal.teams().contains(teamId);
        return visibility == Visibility.PRIVATE && principal.subject() != null && principal.subject().equals(ownerId);
    }
}
