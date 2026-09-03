package icu.funkye.clever.ratelimit;

/** Durable multi-replica rate-limit store. Scope keys are already SHA-256 hashed. */
public interface RateLimitStore {
    /** Existing exact fixed-window primitive retained for the global MCP limiter. */
    RateLimitResult acquire(String policyId, String scopeHash, long windowStartEpochSecond,
                            long resetAtEpochSecond, int limit) throws Exception;

    /**
     * Algorithm-aware primitive used by per-team/per-tool RateLimiterPlugin bindings.
     * Implementations must make admission exact across replicas for a single policy/scope.
     */
    default RateLimitResult acquire(String policyId, String scopeHash, long nowEpochMilli,
                                    int limit, long periodMillis, RateLimitAlgorithm algorithm) throws Exception {
        if (algorithm == null) throw new IllegalArgumentException("rate-limit algorithm is required");
        if (periodMillis < 1000 || periodMillis % 1000 != 0) {
            throw new IllegalArgumentException("rate-limit period must be whole seconds");
        }
        if (algorithm != RateLimitAlgorithm.FIXED_WINDOW) {
            throw new UnsupportedOperationException("rate-limit algorithm is not supported by this store");
        }
        long nowSeconds = Math.floorDiv(nowEpochMilli, 1000L);
        long periodSeconds = periodMillis / 1000L;
        long windowStart = Math.floorDiv(nowSeconds, periodSeconds) * periodSeconds;
        return acquire(policyId, scopeHash, windowStart, Math.addExact(windowStart, periodSeconds), limit);
    }

    int deleteExpired(long nowEpochSecond) throws Exception;
}
