package icu.funkye.clever.auth;

import icu.funkye.clever.registry.Visibility;

public final class AccessPolicy {
    private AccessPolicy() {}

    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal == null || visibility == null) return false;
        if (visibility == Visibility.PUBLIC) return true;
        if (principal.adminBypass()) {
            // Administrative bypass expands TEAM visibility, but PRIVATE remains an ownership boundary.
            return visibility == Visibility.TEAM
                    || (visibility == Visibility.PRIVATE
                            && principal.subject() != null
                            && principal.subject().equals(ownerId));
        }
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping. This check
        // must happen before PRIVATE ownership so a public-only API token cannot recover private access by owner id.
        if (principal.teams() == null || principal.teams().isEmpty()) return false;
        if (visibility == Visibility.TEAM)
            return teamId != null && principal.teams().contains(teamId);
        return visibility == Visibility.PRIVATE
                && principal.subject() != null
                && principal.subject().equals(ownerId);
    }
}
