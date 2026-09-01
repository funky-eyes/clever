package icu.funkye.clever.auth;

/** Authoritative server-side catalog entry for an interactive session JWT. Times are epoch seconds. */
public record SessionTokenRecord(
        String jti,
        String userId,
        long issuedAt,
        long expiresAt,
        long revokedAt) {

    public SessionTokenRecord {
        if (jti == null || jti.isBlank()) throw new IllegalArgumentException("session jti is required");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("session userId is required");
        if (issuedAt < 0 || expiresAt <= issuedAt) throw new IllegalArgumentException("invalid session lifetime");
        if (revokedAt < 0) throw new IllegalArgumentException("revokedAt must be non-negative");
    }

    public boolean revoked() { return revokedAt > 0; }
}
