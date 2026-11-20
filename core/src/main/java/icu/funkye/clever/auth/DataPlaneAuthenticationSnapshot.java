package icu.funkye.clever.auth;

/** Immutable authentication state from one bounded data-plane snapshot.
 * The caller must validate freshness before each use and again before dispatch.
 */
@FunctionalInterface
public interface DataPlaneAuthenticationSnapshot {
    Principal authenticate(LocalJwtService.TokenClaims claims, long now, boolean bootstrapConfigured)
            throws AuthenticationException;

    /** Workload bearer authentication must use the same fresh composite snapshot. */
    default WorkloadRecord authenticateWorkload(String credential, long now) throws AuthenticationException {
        throw new AuthenticationException("Workload authentication is unavailable for snapshot requests");
    }
}
