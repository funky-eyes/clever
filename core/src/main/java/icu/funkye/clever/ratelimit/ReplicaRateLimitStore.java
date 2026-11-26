package icu.funkye.clever.ratelimit;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shared per-replica Bucket4j token-bucket store for MCP and Tool policies. */
public final class ReplicaRateLimitStore implements RateLimitStore, AutoCloseable {
    private final ReplicaTokenBucketStore tokenBuckets = new ReplicaTokenBucketStore();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.concurrent.ScheduledExecutorService cleaner =
            Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                    .daemon(true)
                    .name("clever-rate-limit-cleanup")
                    .unstarted(task));

    public ReplicaRateLimitStore() {
        cleaner.scheduleWithFixedDelay(() -> cleanup(System.currentTimeMillis()), 60, 60, TimeUnit.SECONDS);
    }

    @Override
    public RateLimitResult acquire(
            String policy, String scope, long now, int limit, long period, int burst, RateLimitAlgorithm algorithm) {
        if (policy == null || policy.isBlank() || scope == null || scope.isBlank())
            throw new IllegalArgumentException("rate-limit policy and scope are required");
        if (now <= 0 || limit < 1 || burst < 1 || period < 1_000 || period % 1_000 != 0)
            throw new IllegalArgumentException("invalid rate-limit parameters");
        if (algorithm != RateLimitAlgorithm.TOKEN_BUCKET)
            throw new IllegalArgumentException("only token_bucket rate limits are supported");
        if (closed.get()) throw new IllegalStateException("rate limiter is closed");
        return tokenBuckets.acquire(policy, scope, now, limit, period, burst);
    }

    private int cleanup(long now) {
        return tokenBuckets.cleanup(now);
    }

    @Override
    public int deleteExpired(long nowSeconds) {
        return cleanup(Math.multiplyExact(nowSeconds, 1_000L));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cleaner.shutdownNow();
            tokenBuckets.clear();
        }
    }
}
