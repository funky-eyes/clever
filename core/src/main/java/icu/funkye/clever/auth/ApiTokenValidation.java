package icu.funkye.clever.auth;

import java.util.Objects;
import java.util.Set;

/** Pure API-token validation after the caller obtains records from its chosen authority. */
public final class ApiTokenValidation {
    private ApiTokenValidation() {}

    public static void requireMatchingActive(ApiTokenRecord record, LocalJwtService.TokenClaims claims, long now)
            throws AuthenticationException {
        requireActive(record, now);
        if (!record.subject().equals(claims.subject())
                || record.expiresAt() != claims.expiresAt()
                || record.issuedAt() != claims.issuedAt()
                || record.admin() != claims.admin()
                || !record.permissions().equals(claims.permissions())
                || !Objects.equals(record.teams(), claims.teams())) {
            throw new AuthenticationException("API token claims do not match the authoritative catalog");
        }
    }

    public static void requireSameApiToken(ApiTokenRecord snapshot, ApiTokenRecord current)
            throws AuthenticationException {
        if (!snapshot.equals(current)) {
            throw new AuthenticationException("API token changed since the authorization snapshot");
        }
    }

    public static void requireActive(ApiTokenRecord record, long now) throws AuthenticationException {
        if (record.revoked() || record.expiresAt() <= now)
            throw new AuthenticationException("API token revoked or expired");
        if (record.suspended()) throw new AuthenticationException("API token suspended");
    }

    public static void requireBootstrapDelegation(ApiTokenRecord record, boolean bootstrapConfigured)
            throws AuthenticationException {
        if (!bootstrapConfigured || !record.admin())
            throw new AuthenticationException("Bootstrap-issued API token is no longer authorized");
    }

    public static void requireHumanDelegation(ApiTokenRecord record, Principal owner) throws AuthenticationException {
        if (record.admin() && !owner.adminBypass())
            throw new AuthenticationException("API token owner is no longer a platform administrator");
        if (record.teams() == null) {
            if (!record.admin()) throw new AuthenticationException("Unrestricted API token requires administrator");
        } else if (!owner.adminBypass()
                && (owner.teams() == null || !owner.teams().containsAll(record.teams()))) {
            throw new AuthenticationException("API token team membership has been revoked");
        }
        Set<String> available = owner.delegablePermissions(record.teams());
        if (!available.contains("*") && !available.containsAll(record.permissions()))
            throw new AuthenticationException("API token delegated permissions have been revoked");
    }
}
