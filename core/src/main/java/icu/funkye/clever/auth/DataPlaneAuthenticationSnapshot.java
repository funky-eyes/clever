package icu.funkye.clever.auth;

/** Immutable authentication state from one bounded data-plane snapshot.
 * The caller must validate freshness before each use and again before dispatch.
 */
@FunctionalInterface
public interface DataPlaneAuthenticationSnapshot {
    Principal authenticate(LocalJwtService.TokenClaims claims, long now, boolean bootstrapConfigured)
            throws AuthenticationException;

    /** Return the validated API token from this same immutable generation. */
    default ApiTokenRecord apiToken(LocalJwtService.TokenClaims claims, long now, boolean bootstrapConfigured)
            throws AuthenticationException {
        throw new AuthenticationException("API token snapshot is unavailable");
    }

    /** Validate an inference caller binding against the current owner and token state. */
    default ApiTokenRecord inferenceCaller(String callerId, String team, long now, boolean bootstrapConfigured)
            throws AuthenticationException {
        throw new AuthenticationException("Inference caller snapshot is unavailable");
    }

    /** The caller must verify the OIDC token before passing these identity claims. */
    default Principal authenticateOidc(OidcAuthenticator.OidcIdentity identity) throws AuthenticationException {
        throw new AuthenticationException("OIDC authentication is unavailable for snapshot requests");
    }

    /** Workload bearer authentication must use the same fresh composite snapshot. */
    default WorkloadRecord authenticateWorkload(String credential, long now) throws AuthenticationException {
        throw new AuthenticationException("Workload authentication is unavailable for snapshot requests");
    }
}
