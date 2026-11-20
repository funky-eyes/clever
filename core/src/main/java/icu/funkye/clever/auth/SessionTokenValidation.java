package icu.funkye.clever.auth;

/** Shared pure validation after the caller has obtained a session record from its chosen source. */
public final class SessionTokenValidation {
    private SessionTokenValidation() {}

    public static void requireMatchingActive(SessionTokenRecord record, LocalJwtService.TokenClaims claims, long now)
            throws AuthenticationException {
        if (record.revoked() || record.expiresAt() <= now) {
            throw new AuthenticationException("Session revoked or expired");
        }
        if (!record.jti().equals(claims.jti())
                || !record.userId().equals(claims.subject())
                || record.issuedAt() != claims.issuedAt()
                || record.expiresAt() != claims.expiresAt()) {
            throw new AuthenticationException("Session claims do not match the authoritative catalog");
        }
    }
}
