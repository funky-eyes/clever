package icu.funkye.clever.observability;

import java.util.concurrent.atomic.LongAdder;

/**
 * Low-cardinality in-process OAuth runtime counters. Metrics intentionally carry no gateway, user, token,
 * audience or endpoint labels, preventing credentials/tenant identifiers from leaking into telemetry and avoiding
 * unbounded Prometheus cardinality.
 */
public final class OAuthRuntimeMetrics {
    private final LongAdder tokenExchangeAccess = new LongAdder();
    private final LongAdder localCacheHit = new LongAdder();
    private final LongAdder localCacheMiss = new LongAdder();
    private final LongAdder localSingleFlightWait = new LongAdder();
    private final LongAdder negativeCacheHit = new LongAdder();
    private final LongAdder durableCacheHit = new LongAdder();
    private final LongAdder durableLeaseAcquired = new LongAdder();
    private final LongAdder durableLeaseContended = new LongAdder();
    private final LongAdder exchangesSucceeded = new LongAdder();
    private final LongAdder exchangesFailed = new LongAdder();
    private final LongAdder invalidations = new LongAdder();
    private final LongAdder upstream401Retries = new LongAdder();
    private final LongAdder upstream401Failures = new LongAdder();

    public void tokenExchangeAccess() {
        tokenExchangeAccess.increment();
    }

    public void localCacheHit() {
        localCacheHit.increment();
    }

    public void localCacheMiss() {
        localCacheMiss.increment();
    }

    public void localSingleFlightWait() {
        localSingleFlightWait.increment();
    }

    public void negativeCacheHit() {
        negativeCacheHit.increment();
    }

    public void durableCacheHit() {
        durableCacheHit.increment();
    }

    public void durableLeaseAcquired() {
        durableLeaseAcquired.increment();
    }

    public void durableLeaseContended() {
        durableLeaseContended.increment();
    }

    public void exchangeSucceeded() {
        exchangesSucceeded.increment();
    }

    public void exchangeFailed() {
        exchangesFailed.increment();
    }

    public void invalidation() {
        invalidations.increment();
    }

    public void upstream401Retry() {
        upstream401Retries.increment();
    }

    public void upstream401Failure() {
        upstream401Failures.increment();
    }

    public Snapshot snapshot() {
        return new Snapshot(
                tokenExchangeAccess.sum(),
                localCacheHit.sum(),
                localCacheMiss.sum(),
                localSingleFlightWait.sum(),
                negativeCacheHit.sum(),
                durableCacheHit.sum(),
                durableLeaseAcquired.sum(),
                durableLeaseContended.sum(),
                exchangesSucceeded.sum(),
                exchangesFailed.sum(),
                invalidations.sum(),
                upstream401Retries.sum(),
                upstream401Failures.sum());
    }

    /** Prometheus text exposition format without dynamic labels. */
    public String prometheus() {
        Snapshot s = snapshot();
        StringBuilder out = new StringBuilder(2048);
        counter(
                out,
                "clever_oauth_token_exchange_access_total",
                "Token-exchange access-token resolution requests.",
                s.tokenExchangeAccess());
        counter(
                out,
                "clever_oauth_token_exchange_l1_cache_hits_total",
                "Process-local token-exchange cache hits.",
                s.localCacheHit());
        counter(
                out,
                "clever_oauth_token_exchange_l1_cache_misses_total",
                "Process-local token-exchange cache misses.",
                s.localCacheMiss());
        counter(
                out,
                "clever_oauth_token_exchange_l1_singleflight_waits_total",
                "Process-local token-exchange requests that joined an in-flight exchange.",
                s.localSingleFlightWait());
        counter(
                out,
                "clever_oauth_token_exchange_negative_cache_hits_total",
                "Process-local negative-cache hits after token-exchange failures.",
                s.negativeCacheHit());
        counter(
                out,
                "clever_oauth_token_exchange_l2_cache_hits_total",
                "Durable multi-replica token-exchange cache hits.",
                s.durableCacheHit());
        counter(
                out,
                "clever_oauth_token_exchange_lease_acquired_total",
                "Distributed token-exchange leases acquired.",
                s.durableLeaseAcquired());
        counter(
                out,
                "clever_oauth_token_exchange_lease_contended_total",
                "Distributed token-exchange lease contention events.",
                s.durableLeaseContended());
        counter(
                out,
                "clever_oauth_token_exchange_exchanges_succeeded_total",
                "RFC 8693 exchanges completed successfully at the Authorization Server.",
                s.exchangesSucceeded());
        counter(
                out,
                "clever_oauth_token_exchange_exchanges_failed_total",
                "RFC 8693 exchanges rejected or failed at the Authorization Server.",
                s.exchangesFailed());
        counter(
                out,
                "clever_oauth_token_exchange_invalidations_total",
                "Token-exchange cache scopes invalidated after upstream rejection.",
                s.invalidations());
        counter(
                out,
                "clever_oauth_token_exchange_upstream_401_retries_total",
                "Upstream HTTP 401 responses that triggered one fresh token exchange and retry.",
                s.upstream401Retries());
        counter(
                out,
                "clever_oauth_token_exchange_upstream_401_failures_total",
                "Freshly exchanged tokens that were rejected again with HTTP 401.",
                s.upstream401Failures());
        return out.toString();
    }

    private static void counter(StringBuilder out, String name, String help, long value) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(" counter\n");
        out.append(name).append(' ').append(value).append('\n');
    }

    public record Snapshot(
            long tokenExchangeAccess,
            long localCacheHit,
            long localCacheMiss,
            long localSingleFlightWait,
            long negativeCacheHit,
            long durableCacheHit,
            long durableLeaseAcquired,
            long durableLeaseContended,
            long exchangesSucceeded,
            long exchangesFailed,
            long invalidations,
            long upstream401Retries,
            long upstream401Failures) {}
}
