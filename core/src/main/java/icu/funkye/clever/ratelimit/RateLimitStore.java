package icu.funkye.clever.ratelimit;

/** Durable multi-replica fixed-window counter store. Scope keys are already SHA-256 hashed. */
public interface RateLimitStore {
    RateLimitResult acquire(String policyId, String scopeHash, long windowStartEpochSecond,
                            long resetAtEpochSecond, int limit) throws Exception;

    int deleteExpired(long nowEpochSecond) throws Exception;
}
