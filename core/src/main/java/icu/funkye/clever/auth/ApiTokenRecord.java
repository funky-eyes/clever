package icu.funkye.clever.auth;

import java.util.Set;

public record ApiTokenRecord(
        String jti,
        String subject,
        String name,
        ApiTokenPurpose purpose,
        Set<String> permissions,
        Set<String> teams,
        boolean admin,
        long issuedAt,
        long expiresAt,
        Long revokedAt) {
    public ApiTokenRecord {
        purpose = purpose == null ? ApiTokenPurpose.USER : purpose;
        permissions = Set.copyOf(permissions);
        teams = teams == null ? null : Set.copyOf(teams);
    }

    /** Compatibility constructor for pre-purpose callers and fixtures. */
    public ApiTokenRecord(String jti, String subject, String name, Set<String> permissions, Set<String> teams,
                          boolean admin, long issuedAt, long expiresAt, Long revokedAt) {
        this(jti, subject, name, ApiTokenPurpose.USER, permissions, teams, admin, issuedAt, expiresAt, revokedAt);
    }

    public boolean revoked() { return revokedAt != null; }
    public boolean agentCredential() { return purpose == ApiTokenPurpose.AGENT; }
}
