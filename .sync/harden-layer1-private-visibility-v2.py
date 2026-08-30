#!/usr/bin/env python3
from pathlib import Path

root = Path.cwd()
access = root / 'core/src/main/java/icu/funkye/clever/auth/AccessPolicy.java'
text = access.read_text()
old = '''    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal == null || visibility == null) return false;
        if (visibility == Visibility.PUBLIC) return true;
        // PRIVATE is an ownership boundary, including for administrative identities. An admin bypass
        // expands control-plane/team visibility but must never reveal another principal's private row.
        if (visibility == Visibility.PRIVATE) {
            return principal.subject() != null && principal.subject().equals(ownerId);
        }
        if (visibility != Visibility.TEAM) return false;
        if (principal.adminBypass()) return true;
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping.
        return teamId != null && principal.teams() != null && principal.teams().contains(teamId);
    }
'''
new = '''    public static boolean canSee(Principal principal, Visibility visibility, String teamId, String ownerId) {
        if (principal == null || visibility == null) return false;
        if (visibility == Visibility.PUBLIC) return true;
        if (principal.adminBypass()) {
            // Administrative bypass expands TEAM visibility, but PRIVATE remains an ownership boundary.
            return visibility == Visibility.TEAM
                    || (visibility == Visibility.PRIVATE
                    && principal.subject() != null && principal.subject().equals(ownerId));
        }
        // Empty teams is deliberately public-only, matching ContextForge secure token scoping. This check
        // must happen before PRIVATE ownership so a public-only API token cannot recover private access by owner id.
        if (principal.teams() == null || principal.teams().isEmpty()) return false;
        if (visibility == Visibility.TEAM) return teamId != null && principal.teams().contains(teamId);
        return visibility == Visibility.PRIVATE
                && principal.subject() != null && principal.subject().equals(ownerId);
    }
'''
if old not in text:
    raise SystemExit('v1 AccessPolicy anchor not found')
access.write_text(text.replace(old, new))
print('preserved public-only scope while isolating admin private visibility')
