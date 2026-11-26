package icu.funkye.clever.ratelimit;

/** Rate-limit counter abstraction. Production uses replica-local state; scope keys are SHA-256 hashed. */
public interface RateLimitStore {
    default RateLimitResult acquire(
            String policyId,
            String scopeHash,
            long nowEpochMilli,
            int limit,
            long periodMillis,
            RateLimitAlgorithm algorithm)
            throws Exception {
        return acquire(policyId, scopeHash, nowEpochMilli, limit, periodMillis, limit, algorithm);
    }

    /**
     * Algorithm-aware primitive used by per-team/per-tool RateLimiterPlugin bindings.
     * limit is the refill/admission rate for one period; burst is the token-bucket capacity.
     * Implementations must make admission atomic for a single policy/scope in their own domain.
     */
    RateLimitResult acquire(
            String policyId,
            String scopeHash,
            long nowEpochMilli,
            int limit,
            long periodMillis,
            int burst,
            RateLimitAlgorithm algorithm)
            throws Exception;

    int deleteExpired(long nowEpochSecond) throws Exception;
}
