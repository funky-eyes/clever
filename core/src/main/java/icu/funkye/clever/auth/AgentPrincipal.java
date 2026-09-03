package icu.funkye.clever.auth;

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
}
