package icu.funkye.clever.upstream;

import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthTokenExchangeCacheTest {

    @Test
    void exchangedTokenDoesNotAppearInDiagnosticString() {
        var value = new GatewayOAuthTokenExchangeCache.Value("sensitive-access-token", 123L);
        assertThat(value.toString()).doesNotContain("sensitive-access-token");
    }

    @Test
    void largeValidTokensAreCached() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(16);
        var key = GatewayOAuthTokenExchangeCache.key("gateway", "user", "audience", "subject", "config");
        var attempts = new AtomicInteger();
        String token = "t".repeat(4097);
        GatewayOAuthTokenExchangeCache.ExchangeOperation exchange = () -> {
            attempts.incrementAndGet();
            return new GatewayOAuthTokenExchangeCache.Value(
                    token, Instant.now().plusSeconds(300).getEpochSecond());
        };
        assertThat(cache.getOrExchange(key, exchange).accessToken()).isEqualTo(token);
        assertThat(cache.getOrExchange(key, exchange).accessToken()).isEqualTo(token);
        assertThat(attempts).hasValue(1);
        assertThat(cache.positiveSize()).isEqualTo(1);
    }

    @Test
    void cleanupRemovesExpiredEntriesButKeepsFreshEntries() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(16);
        long now = Instant.now().getEpochSecond();
        var old = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "old", "c");
        var fresh = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "fresh", "c");
        cache.getOrExchange(old, () -> new GatewayOAuthTokenExchangeCache.Value("old-token", now + 120));
        cache.getOrExchange(fresh, () -> new GatewayOAuthTokenExchangeCache.Value("fresh-token", now + 600));
        cache.cleanExpired(now + 61);
        assertThat(cache.positiveSize()).isEqualTo(1);
        var attempts = new AtomicInteger();
        assertThat(cache.getOrExchange(fresh, () -> {
                            attempts.incrementAndGet();
                            return new GatewayOAuthTokenExchangeCache.Value("unexpected", now + 600);
                        })
                        .accessToken())
                .isEqualTo("fresh-token");
        assertThat(attempts).hasValue(0);
    }

    @Test
    void backgroundCleanupRemovesExpiredEntriesWithoutFurtherRequests() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(16);
        var key = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "subject", "c");
        cache.getOrExchange(
                key,
                () -> new GatewayOAuthTokenExchangeCache.Value(
                        "token", Instant.now().getEpochSecond() + 62));
        assertThat(cache.positiveSize()).isEqualTo(1);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            OAuthCacheMaintenance.scheduleCleanup(scheduler, 10, TimeUnit.MILLISECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            while (cache.positiveSize() != 0 && System.nanoTime() - deadline < 0) Thread.sleep(10);
            assertThat(cache.positiveSize()).isZero();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void capacityEvictsTheTokenClosestToExpiry() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(3);
        long now = Instant.now().getEpochSecond();
        var first = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "subject-1", "c");
        var second = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "subject-2", "c");
        var third = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "subject-3", "c");
        var fourth = GatewayOAuthTokenExchangeCache.key("g", "u", "a", "subject-4", "c");
        cache.getOrExchange(first, () -> new GatewayOAuthTokenExchangeCache.Value("first", now + 120));
        cache.getOrExchange(second, () -> new GatewayOAuthTokenExchangeCache.Value("second", now + 240));
        cache.getOrExchange(third, () -> new GatewayOAuthTokenExchangeCache.Value("third", now + 360));
        cache.getOrExchange(fourth, () -> new GatewayOAuthTokenExchangeCache.Value("fourth", now + 480));
        var unexpected = new AtomicInteger();
        assertThat(cache.getOrExchange(second, () -> {
                            unexpected.incrementAndGet();
                            return new GatewayOAuthTokenExchangeCache.Value("unexpected", now + 600);
                        })
                        .accessToken())
                .isEqualTo("second");
        assertThat(cache.getOrExchange(first, () -> {
                            unexpected.incrementAndGet();
                            return new GatewayOAuthTokenExchangeCache.Value("replacement", now + 600);
                        })
                        .accessToken())
                .isEqualTo("replacement");
        assertThat(unexpected).hasValue(1);
        assertThat(cache.positiveSize()).isEqualTo(3);
    }

    @Test
    void concurrentDistinctExchangesRespectTheRetainedEntryLimit() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(3);
        var entered = new CountDownLatch(24);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 24)
                    .mapToObj(index -> executor.submit(() -> {
                        var key = GatewayOAuthTokenExchangeCache.key(
                                "gateway", "user", "audience", "subject-" + index, "config");
                        return cache.getOrExchange(key, () -> {
                            entered.countDown();
                            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                            return new GatewayOAuthTokenExchangeCache.Value(
                                    "token-" + index,
                                    Instant.now().plusSeconds(300).getEpochSecond());
                        });
                    }))
                    .toList();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var future : futures)
                assertThat(future.get(5, TimeUnit.SECONDS).accessToken()).startsWith("token-");
            assertThat(cache.positiveSize()).isEqualTo(3);
        } finally {
            release.countDown();
        }
    }

    @Test
    void aFailedExchangeDoesNotDelayTheNextAttempt() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(16);
        var key = GatewayOAuthTokenExchangeCache.key("gateway", "user", "audience", "subject", "config");
        var attempts = new AtomicInteger();
        assertThatThrownBy(() -> cache.getOrExchange(key, () -> {
                    attempts.incrementAndGet();
                    throw new java.io.IOException("token endpoint unavailable");
                }))
                .isInstanceOf(java.io.IOException.class);
        assertThat(cache.getOrExchange(key, () -> {
                            attempts.incrementAndGet();
                            return new GatewayOAuthTokenExchangeCache.Value(
                                    "recovered", Instant.now().plusSeconds(300).getEpochSecond());
                        })
                        .accessToken())
                .isEqualTo("recovered");
        assertThat(attempts).hasValue(2);
    }

    @Test
    void concurrentMissesShareOneDetachedVirtualThread() throws Exception {
        var cache = new GatewayOAuthTokenExchangeCache(16);
        var key = GatewayOAuthTokenExchangeCache.key("gateway", "user", "audience", "subject", "config");
        var requestContext = new ThreadLocal<String>();
        var attempts = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 24)
                    .mapToObj(index -> executor.submit(() -> {
                        requestContext.set("request-context");
                        try {
                            return cache.getOrExchange(key, () -> {
                                assertThat(Thread.currentThread().isVirtual()).isTrue();
                                assertThat(requestContext.get()).isNull();
                                attempts.incrementAndGet();
                                entered.countDown();
                                if (!release.await(5, TimeUnit.SECONDS))
                                    throw new IllegalStateException("test timeout");
                                return new GatewayOAuthTokenExchangeCache.Value(
                                        "token", Instant.now().plusSeconds(300).getEpochSecond());
                            });
                        } finally {
                            requestContext.remove();
                        }
                    }))
                    .toList();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var future : futures)
                assertThat(future.get(5, TimeUnit.SECONDS).accessToken()).isEqualTo("token");
            assertThat(attempts).hasValue(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void delayedMissReusesTheTokenPublishedBeforeItClaimsTheFlight() throws Exception {
        var metrics = new OAuthRuntimeMetrics();
        var cache = new GatewayOAuthTokenExchangeCache(16, metrics);
        var key = GatewayOAuthTokenExchangeCache.key("gateway", "user", "audience", "subject", "config");
        var missed = new CountDownLatch(1);
        var allowClaim = new CompletableFuture<Void>();
        var releasedGuards = new AtomicInteger();
        var exchanges = new AtomicInteger();
        var minted = new GatewayOAuthTokenExchangeCache.Value(
                "shared-token", Instant.now().plusSeconds(300).getEpochSecond());

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var delayed = executor.submit(() -> cache.getOrExchange(
                    key,
                    () -> {
                        throw new AssertionError("The delayed caller must reuse the published token");
                    },
                    () -> {
                        missed.countDown();
                        allowClaim.orTimeout(5, TimeUnit.SECONDS).join();
                        return releasedGuards::incrementAndGet;
                    }));

            try {
                assertThat(missed.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(cache.getOrExchange(key, () -> {
                            exchanges.incrementAndGet();
                            return minted;
                        }))
                        .isSameAs(minted);
            } finally {
                allowClaim.complete(null);
            }

            assertThat(delayed.get(5, TimeUnit.SECONDS)).isSameAs(minted);
        }

        assertThat(exchanges).hasValue(1);
        assertThat(releasedGuards).hasValue(1);
        assertThat(metrics.snapshot().localCacheHit()).isEqualTo(1);
        assertThat(metrics.snapshot().localCacheMiss()).isEqualTo(2);
        assertThat(metrics.snapshot().localSingleFlightWait()).isZero();
    }

    @Test
    void interruptedExchangeAllowsTheNextAttempt() throws Exception {
        GatewayOAuthTokenExchangeCache cache = new GatewayOAuthTokenExchangeCache(16);
        GatewayOAuthTokenExchangeCache.Key key = GatewayOAuthTokenExchangeCache.key(
                "gateway-1", "user-1", "https://downstream.example/mcp", "subject-token", "config-v1");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> cache.getOrExchange(key, () -> {
                    attempts.incrementAndGet();
                    throw new InterruptedException("exchange interrupted");
                }))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                .hasMessageContaining("OAuth token exchange was interrupted");
        assertThat(Thread.currentThread().isInterrupted()).isFalse();

        long expiresAt = Instant.now().plusSeconds(300).getEpochSecond();
        GatewayOAuthTokenExchangeCache.Value recovered = cache.getOrExchange(key, () -> {
            attempts.incrementAndGet();
            return new GatewayOAuthTokenExchangeCache.Value("recovered-token", expiresAt);
        });
        assertThat(recovered.accessToken()).isEqualTo("recovered-token");
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(cache.positiveSize()).isEqualTo(1);
    }

    @Test
    void cancellingTheFirstWaiterDoesNotCancelSharedExchangeOrReleaseItsGuard() throws Exception {
        var metrics = new OAuthRuntimeMetrics();
        var cache = new GatewayOAuthTokenExchangeCache(16, metrics);
        var key = GatewayOAuthTokenExchangeCache.key("gateway", "user", "audience", "subject", "config");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ownerFinished = new CountDownLatch(1);
        var guardReleased = new CountDownLatch(1);
        var exchanges = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = executor.submit(() -> {
                try {
                    return cache.getOrExchange(
                            key,
                            () -> {
                                exchanges.incrementAndGet();
                                started.countDown();
                                if (!release.await(5, TimeUnit.SECONDS))
                                    throw new IllegalStateException("test timeout");
                                return new GatewayOAuthTokenExchangeCache.Value(
                                        "shared", Instant.now().plusSeconds(300).getEpochSecond());
                            },
                            () -> guardReleased::countDown);
                } finally {
                    ownerFinished.countDown();
                }
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(owner.cancel(true)).isTrue();
            assertThat(ownerFinished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(guardReleased.getCount()).isEqualTo(1);
            var waiter = executor.submit(() -> cache.getOrExchange(key, () -> {
                exchanges.incrementAndGet();
                throw new IllegalStateException("must join the existing flight");
            }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (metrics.snapshot().localSingleFlightWait() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(metrics.snapshot().localSingleFlightWait()).isEqualTo(1);
            release.countDown();
            assertThat(waiter.get(5, TimeUnit.SECONDS).accessToken()).isEqualTo("shared");
            assertThat(guardReleased.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(exchanges).hasValue(1);
        } finally {
            release.countDown();
        }
    }
}
