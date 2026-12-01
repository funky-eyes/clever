package icu.funkye.clever.auth;

import java.util.Set;

public record ApiTokenRecord(
        String jti,
        String subject,
        String name,
        Set<String> permissions,
        Set<String> teams,
        boolean admin,
        long issuedAt,
        long expiresAt,
        Long revokedAt,
        boolean suspended) {
    public ApiTokenRecord(
            String jti,
            String subject,
            String name,
            Set<String> permissions,
            Set<String> teams,
            boolean admin,
            long issuedAt,
            long expiresAt,
            Long revokedAt) {
        this(jti, subject, name, permissions, teams, admin, issuedAt, expiresAt, revokedAt, false);
    }

    public ApiTokenRecord {
        permissions = Set.copyOf(permissions);
        teams = teams == null ? null : Set.copyOf(teams);
    }

    public boolean revoked() {
        return revokedAt != null;
    }
}
