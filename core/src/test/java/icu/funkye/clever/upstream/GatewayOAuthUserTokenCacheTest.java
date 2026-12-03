package icu.funkye.clever.upstream;

import icu.funkye.clever.oauth.GatewayOAuthToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthUserTokenCacheTest {
    @Test
    void userTokenWithoutAnExpiryIsNotTreatedAsExpired() {
        var unknown = token("unknown");
        var past = new GatewayOAuthToken("gateway", "user", "past", "refresh", "Bearer", 99L, List.of(), 0, 0);
        var future = new GatewayOAuthToken("gateway", "user", "future", "refresh", "Bearer", 101L, List.of(), 0, 0);
        assertThat(GatewayOAuthTokenProvider.hasExpired(unknown, 100)).isFalse();
        assertThat(GatewayOAuthTokenProvider.hasExpired(past, 100)).isTrue();
        assertThat(GatewayOAuthTokenProvider.hasExpired(future, 100)).isFalse();
    }

    @Test
    @Timeout(15)
    void expiredUserTokensAreRemovedAfterActiveLeaseEnds() throws Exception {
        AtomicBoolean expired = new AtomicBoolean();
        AtomicInteger loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    return Optional.of(token(user));
                },
                Duration.ofMinutes(1),
                10,
                ignored -> !expired.get(),
                ignored -> expired.get());
        var pinned = cache.findAndPin("gateway", "user", ignored -> true).orElseThrow();
        expired.set(true);
        cache.evictExpired();
        assertThat(cache.retainedEntryCount()).isEqualTo(1);
        pinned.lease().close();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (cache.retainedEntryCount() != 0 && System.nanoTime() - deadline < 0) {
            cache.evictExpired();
            Thread.sleep(10);
        }
        assertThat(cache.retainedEntryCount()).isZero();
        expired.set(false);
        assertThat(cache.find("gateway", "user")).isPresent();
        assertThat(loads).hasValue(2);
    }

    @Test
    @Timeout(15)
    void scheduledCleanupRemovesAnIdleExpiredUserToken() throws Exception {
        AtomicBoolean expired = new AtomicBoolean();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> Optional.of(token(user)),
                Duration.ofMinutes(1),
                10,
                ignored -> !expired.get(),
                ignored -> expired.get());
        assertThat(cache.find("gateway", "user")).isPresent();
        expired.set(true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            OAuthCacheMaintenance.scheduleCleanup(scheduler, 10, TimeUnit.MILLISECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.retainedEntryCount() != 0 && System.nanoTime() - deadline < 0) Thread.sleep(10);
            assertThat(cache.retainedEntryCount()).isZero();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    @Timeout(20)
    void expirySweepDoesNotDetachARefreshInFlight() throws Exception {
        var refreshStarted = new CountDownLatch(1);
        var finishRefresh = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var sweepEnabled = new AtomicBoolean();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) return Optional.of(token("old"));
                    refreshStarted.countDown();
                    if (!finishRefresh.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("refresh timed out");
                    return Optional.of(token("new"));
                },
                Duration.ofSeconds(1),
                10,
                null,
                value -> sweepEnabled.get() && "old".equals(value.accessToken()));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(cache.find("gateway", "user").orElseThrow().accessToken())
                    .isEqualTo("old");
            Thread.sleep(1_100);
            var refresh = executor.submit(() -> cache.find("gateway", "user"));
            assertThat(refreshStarted.await(5, TimeUnit.SECONDS)).isTrue();
            sweepEnabled.set(true);
            cache.evictExpired();
            assertThat(cache.retainedEntryCount()).isEqualTo(1);
            finishRefresh.countDown();
            assertThat(refresh.get(5, TimeUnit.SECONDS).orElseThrow().accessToken())
                    .isEqualTo("new");
            cache.evictExpired();
            assertThat(cache.retainedEntryCount()).isEqualTo(1);
        } finally {
            finishRefresh.countDown();
        }
    }

    @Test
    @Timeout(15)
    void aisixStyleUserCacheUsesUnexpiredTokenDuringStoreOutageAndRechecksAfterRecovery() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        AtomicBoolean tokenUsable = new AtomicBoolean(true);
        AtomicBoolean offline = new AtomicBoolean();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    if (offline.get()) throw new IllegalStateException("store unavailable");
                    return loads.get() == 1 ? Optional.of(token("first")) : Optional.empty();
                },
                Duration.ofMillis(200),
                10,
                ignored -> tokenUsable.get());
        assertThat(cache.find("gateway", "user")).isPresent();
        assertThat(loads).hasValue(1);
        offline.set(true);
        Thread.sleep(220);
        var pinned = cache.findAndPin("gateway", "user", ignored -> tokenUsable.get())
                .orElseThrow();
        pinned.lease().check();
        tokenUsable.set(false);
        assertThatThrownBy(pinned.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
        assertThatThrownBy(() -> cache.find("gateway", "user")).hasMessage("store unavailable");
        pinned.lease().close();
        tokenUsable.set(true);
        offline.set(false);
        assertThat(cache.find("gateway", "user")).isEmpty();
    }

    @Test
    @Timeout(15)
    void concurrentMissesShareOneLoad() throws Exception {
        for (boolean allowStoreFailure : List.of(false, true)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger loads = new AtomicInteger();
            var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                    (gateway, user) -> {
                        loads.incrementAndGet();
                        started.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        return Optional.of(token("first"));
                    },
                    Duration.ofMinutes(1),
                    10,
                    allowStoreFailure ? ignored -> true : null);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = java.util.stream.IntStream.range(0, 16)
                        .mapToObj(ignored -> executor.submit(() -> cache.find("gateway", "user")))
                        .toList();
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                for (var future : futures)
                    assertThat(future.get(5, TimeUnit.SECONDS)).isPresent();
                assertThat(loads).hasValue(1);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    @Timeout(15)
    void cacheCapacityDoesNotLimitConcurrentLoads() throws Exception {
        int count = 24;
        CountDownLatch started = new CountDownLatch(count);
        CountDownLatch release = new CountDownLatch(1);
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    started.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return Optional.of(token(user));
                },
                Duration.ofMinutes(1),
                2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, count)
                    .mapToObj(
                            index -> executor.submit(() -> cache.findAndPin("gateway", "user-" + index, value -> true)))
                    .toList();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            var pinned = new java.util.ArrayList<GatewayOAuthCredentialCache.Pinned<GatewayOAuthToken>>();
            for (var future : futures)
                pinned.add(future.get(5, TimeUnit.SECONDS).orElseThrow());
            for (var value : pinned) value.lease().check();
            for (var value : pinned) value.lease().close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.retainedEntryCount() > 2 && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(cache.retainedEntryCount()).isLessThanOrEqualTo(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void pinnedCredentialsAreRejectedAfterInvalidationOrExpiry() throws Exception {
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> Optional.of(token("first")), Duration.ofMillis(400), 10);
        var invalidated = cache.findAndPin("gateway", "user", value -> true).orElseThrow();
        invalidated.lease().check();
        cache.invalidate("gateway", "user");
        assertThatThrownBy(invalidated.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
        invalidated.lease().close();
        var expired = cache.findAndPin("gateway", "user", value -> true).orElseThrow();
        Thread.sleep(450);
        assertThatThrownBy(expired.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
        expired.lease().close();
    }

    @Test
    @Timeout(15)
    void loadsOffTheRequestThreadAndReusesTheCredential() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        AtomicReference<Thread> loaderThread = new AtomicReference<>();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loaderThread.set(Thread.currentThread());
                    loads.incrementAndGet();
                    return Optional.of(token("first"));
                },
                Duration.ofMinutes(1),
                10);
        assertThat(cache.find("gateway", "user").orElseThrow().accessToken()).isEqualTo("first");
        assertThat(cache.find("gateway", "user").orElseThrow().accessToken()).isEqualTo("first");
        assertThat(loads).hasValue(1);
        assertThat(loaderThread.get()).isNotSameAs(Thread.currentThread());
        assertThat(loaderThread.get().isVirtual()).isTrue();
    }

    @Test
    @Timeout(15)
    void invalidationFencesAnInFlightReadAndAllowsTheNewCredential() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) {
                        started.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        return Optional.of(token("old"));
                    }
                    return Optional.of(token("new"));
                },
                Duration.ofMinutes(1),
                10);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> cache.find("gateway", "user"));
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            cache.invalidate("gateway", "user");
            release.countDown();
            assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(cache.find("gateway", "user").orElseThrow().accessToken())
                    .isEqualTo("new");
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void refusesExpiredSnapshotsWhenTheStoreFails() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() > 1) throw new IllegalStateException("store unavailable");
                    return Optional.of(token("first"));
                },
                Duration.ofMillis(200),
                10);
        assertThat(cache.find("gateway", "user")).isPresent();
        Thread.sleep(250);
        assertThatThrownBy(() -> cache.find("gateway", "user"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("store unavailable");
    }

    @Test
    @Timeout(15)
    void unexpiredCredentialHitsDoNotReloadTheStore() throws Exception {
        for (boolean allowStoreFailure : List.of(false, true)) {
            var loads = new AtomicInteger();
            var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                    (gateway, user) -> {
                        loads.incrementAndGet();
                        return Optional.of(token("first"));
                    },
                    Duration.ofSeconds(3),
                    10,
                    allowStoreFailure ? ignored -> true : null);
            assertThat(cache.find("gateway", "user")).isPresent();
            Thread.sleep(1_700);
            for (int i = 0; i < 10; i++) {
                assertThat(cache.find("gateway", "user").orElseThrow().accessToken())
                        .isEqualTo("first");
            }
            assertThat(loads).hasValue(1);
        }
    }

    @Test
    @Timeout(15)
    void expiredUserTokenReloadSharesFlightAndFencesRotatedCredential() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) return Optional.of(token("old"));
                    started.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return Optional.of(token("new"));
                },
                Duration.ofSeconds(1),
                10,
                ignored -> true);
        var pinned = cache.findAndPin("gateway", "user", ignored -> true).orElseThrow();
        try {
            Thread.sleep(1_100);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var read = executor.submit(() -> cache.find("gateway", "user"));
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                var concurrentRead = executor.submit(() -> cache.find("gateway", "user"));
                assertThat(loads).hasValue(2);
                pinned.lease().check();
                release.countDown();
                assertThat(read.get(5, TimeUnit.SECONDS).orElseThrow().accessToken())
                        .isEqualTo("new");
                assertThat(concurrentRead.get(5, TimeUnit.SECONDS).orElseThrow().accessToken())
                        .isEqualTo("new");
                assertThatThrownBy(pinned.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            }
        } finally {
            release.countDown();
            pinned.lease().close();
        }
    }

    @Test
    @Timeout(15)
    void expiredUserTokenReloadFencesRevokedCredential() throws Exception {
        var reloaded = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) return Optional.of(token("old"));
                    reloaded.countDown();
                    return Optional.empty();
                },
                Duration.ofSeconds(1),
                10,
                ignored -> true);
        var pinned = cache.findAndPin("gateway", "user", ignored -> true).orElseThrow();
        try {
            Thread.sleep(1_100);
            cache.find("gateway", "user");
            assertThat(reloaded.await(3, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    pinned.lease().check();
                } catch (icu.funkye.clever.mcp.McpServiceException revoked) {
                    break;
                }
                if (System.nanoTime() - deadline >= 0) throw new AssertionError("revocation was not published");
                Thread.sleep(10);
            }
            assertThat(cache.find("gateway", "user")).isEmpty();
        } finally {
            pinned.lease().close();
        }
    }

    @Test
    @Timeout(15)
    void nonBlockingColdMissIsSingleFlightAndInvalidationFencesTheLoadingValue() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    int count = loads.incrementAndGet();
                    if (count == 1) {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    }
                    return Optional.of(token(count == 1 ? "old" : "new"));
                },
                Duration.ofSeconds(3),
                10,
                ignored -> true);
        try {
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                    .hasMessageContaining("retry");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 8; i++) {
                assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                        .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            }
            assertThat(loads).hasValue(1);
            cache.invalidate("gateway", "user");
            release.countDown();
            assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("new");
            assertThat(loads).hasValue(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void healthySlowReloadCannotExtendFreshnessOrServeRevokedCredential() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) return Optional.of(token("old"));
                    entered.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return Optional.empty();
                },
                Duration.ofMillis(400),
                10,
                ignored -> true);
        try {
            assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("old");
            var pinned = cache.findAndPinNonBlocking("gateway", "user", ignored -> true)
                    .orElseThrow();
            try {
                Thread.sleep(230);
                assertThat(cache.findNonBlocking("gateway", "user")).isPresent();
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(200);
                assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                        .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                assertThatThrownBy(pinned.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                release.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        if (cache.findNonBlocking("gateway", "user").isEmpty()) break;
                    } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                        // The known-empty result has not been published yet.
                    }
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
                assertThat(loads).hasValue(2);
            } finally {
                pinned.lease().close();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void slowLegacyLoadCannotGiveSnapshotRouteANewFreshnessWindow() throws Exception {
        var firstEntered = new CountDownLatch(1);
        var firstRelease = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var secondRelease = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) {
                        firstEntered.countDown();
                        if (!firstRelease.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        return Optional.of(token("legacy"));
                    }
                    secondEntered.countDown();
                    if (!secondRelease.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    return Optional.of(token("current"));
                },
                Duration.ofMillis(400),
                10,
                ignored -> true);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var legacy = executor.submit(
                    () -> cache.findAndPin("gateway", "user", ignored -> true).orElseThrow());
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(450);
            firstRelease.countDown();
            var pinned = legacy.get(5, TimeUnit.SECONDS);
            try {
                // Legacy retains its prior completion-time freshness and held-lease semantics.
                pinned.lease().check();
                assertThat(pinned.value().accessToken()).isEqualTo("legacy");
                assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                        .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                        .hasMessageContaining("retry");
                assertThat(secondEntered.await(5, TimeUnit.SECONDS)).isTrue();
                pinned.lease().check();
                secondRelease.countDown();
                assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("current");
                assertThatThrownBy(pinned.lease()::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            } finally {
                pinned.lease().close();
            }
        } finally {
            firstRelease.countDown();
            secondRelease.countDown();
        }
    }

    @Test
    @Timeout(20)
    void legacyWaiterDoesNotMistakeSlowSuccessfulSnapshotReadForAnOutage() throws Exception {
        for (boolean missing : new boolean[] {false, true}) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var loads = new AtomicInteger();
            var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                    (gateway, user) -> {
                        if (loads.incrementAndGet() == 1) return Optional.of(token("old"));
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        return missing ? Optional.empty() : Optional.of(token("new"));
                    },
                    Duration.ofMillis(300),
                    10,
                    ignored -> true);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var pinned =
                        cache.findAndPin("gateway", "user", ignored -> true).orElseThrow();
                try {
                    Thread.sleep(170);
                    cache.findNonBlocking("gateway", "user");
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    Thread.sleep(170);
                    var waiter = executor.submit(() -> cache.find("gateway", "user"));
                    Thread.sleep(170);
                    release.countDown();
                    assertThatThrownBy(() -> waiter.get(5, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(IllegalStateException.class)
                            .hasRootCauseMessage("OAuth credential load exceeded cache freshness");
                    pinned.lease().check();
                } finally {
                    pinned.lease().close();
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    @Timeout(30)
    void onlyExplicitConnectionFailuresPermitSnapshotOutageFallback() throws Exception {
        var chained = new java.sql.SQLException("outer", "HY000");
        chained.setNextException(new java.sql.SQLException("connection", "08006"));
        var chainedTransient = new java.sql.SQLException("outer", "HY000");
        chainedTransient.setNextException(new java.sql.SQLTransientConnectionException("connection"));
        var failures = List.<Exception>of(
                new java.sql.SQLRecoverableException("recoverable"),
                new RuntimeException(new java.sql.SQLException("shutdown", "57P01")),
                chained,
                chainedTransient,
                new java.sql.SQLException("authentication", "28000"),
                new IllegalArgumentException("bad ciphertext"));
        for (int i = 0; i < failures.size(); i++) {
            var failure = new java.util.concurrent.atomic.AtomicReference<Exception>();
            var failed = new CountDownLatch(1);
            var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                    (gateway, user) -> {
                        if (failure.get() != null) {
                            failed.countDown();
                            throw failure.get();
                        }
                        return Optional.of(token("old"));
                    },
                    Duration.ofMillis(500),
                    10,
                    ignored -> true);
            var pinned = cache.findAndPin("gateway", "user", ignored -> true).orElseThrow();
            var snapshot = cache.findAndPinNonBlocking("gateway", "user", ignored -> true)
                    .orElseThrow();
            try {
                failure.set(failures.get(i));
                Thread.sleep(260);
                cache.findNonBlocking("gateway", "user");
                assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!cache.servedDuringStoreFailure("gateway", "user", pinned.value())) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(5);
                }
                if (i < 4) {
                    assertThat(cache.servedDuringStoreFailure("gateway", "user", pinned.value(), true))
                            .isTrue();
                    Thread.sleep(260);
                    assertThat(cache.findNonBlocking("gateway", "user")).contains(pinned.value());
                    snapshot.lease().check();
                } else {
                    assertThat(cache.servedDuringStoreFailure("gateway", "user", pinned.value(), true))
                            .isFalse();
                    assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    assertThatThrownBy(snapshot.lease()::check)
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    pinned.lease().check(); // Existing legacy behavior remains unchanged.
                }
                failure.set(null);
                Thread.sleep(520);
                assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("old");
                snapshot.lease().check();
            } finally {
                pinned.lease().close();
                snapshot.lease().close();
            }
        }
    }

    @Test
    @Timeout(15)
    void slowSuccessfulReadCannotRestartTheFreshnessClock() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (loads.incrementAndGet() == 1) {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        return Optional.of(token("stale"));
                    }
                    return Optional.of(token("current"));
                },
                Duration.ofMillis(250),
                10,
                ignored -> true);
        try {
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(300);
            release.countDown();
            Thread.sleep(50);
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            Thread.sleep(260);
            assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("current");
            assertThat(loads).hasValue(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void slowSuccessfulRecoveryStopsServingTheOutageSnapshot() throws Exception {
        var offline = new AtomicBoolean();
        var slow = new AtomicBoolean();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (offline.get()) throw new java.sql.SQLException("database unavailable", "08006");
                    if (slow.get()) {
                        entered.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    }
                    return Optional.of(token(slow.get() ? "new" : "old"));
                },
                Duration.ofMillis(300),
                10,
                ignored -> true);
        try {
            GatewayOAuthToken original = awaitNonBlocking(cache);
            offline.set(true);
            Thread.sleep(170);
            cache.findNonBlocking("gateway", "user");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!cache.servedDuringStoreFailure("gateway", "user", original)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            offline.set(false);
            slow.set(true);
            Thread.sleep(320);
            assertThat(cache.findNonBlocking("gateway", "user")).contains(original);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(320);
            release.countDown();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.servedDuringStoreFailure("gateway", "user", original)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            Thread.sleep(320);
            assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("new");
        } finally {
            release.countDown();
        }
    }

    @Test
    @Timeout(15)
    void nonBlockingOutageFallbackRequiresObservedFailureAndUnexpiredToken() throws Exception {
        var offline = new AtomicBoolean();
        var usable = new AtomicBoolean(true);
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    if (offline.get()) throw new java.sql.SQLException("database unavailable", "08006");
                    return Optional.of(token("old"));
                },
                Duration.ofMillis(400),
                10,
                ignored -> usable.get());
        GatewayOAuthToken original = awaitNonBlocking(cache);
        offline.set(true);
        Thread.sleep(220);
        assertThat(cache.findNonBlocking("gateway", "user")).isPresent();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cache.servedDuringStoreFailure("gateway", "user", original)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
        Thread.sleep(210);
        assertThat(cache.findNonBlocking("gateway", "user").orElseThrow()).isEqualTo(original);
        usable.set(false);
        assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
        usable.set(true);
        offline.set(false);
        Thread.sleep(450);
        assertThat(awaitNonBlocking(cache)).isEqualTo(original);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (cache.servedDuringStoreFailure("gateway", "user", original)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    @Test
    @Timeout(15)
    void nonBlockingLoadCapacityRejectsAdditionalColdMissWithoutWaitingAndRecovers() throws Exception {
        var firstEntered = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    if (user.equals("first")) {
                        firstEntered.countDown();
                        if (!releaseFirst.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    } else {
                        secondEntered.countDown();
                    }
                    return Optional.of(token(user));
                },
                Duration.ofSeconds(3),
                1,
                ignored -> true);
        try {
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "first"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "second"))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(1));
            assertThat(loads).hasValue(1);
            assertThat(secondEntered.getCount()).isEqualTo(1);
            releaseFirst.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    var second = cache.findNonBlocking("gateway", "second");
                    if (second.isPresent()) {
                        assertThat(second.orElseThrow().accessToken()).isEqualTo("second");
                        break;
                    }
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    // The bounded background loader can be busy until the first read finishes.
                }
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            assertThat(loads).hasValue(2);
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    @Timeout(15)
    void missingNonBlockingCredentialIsCachedBrieflyAndNewAuthorizationBecomesVisible() throws Exception {
        var authorized = new AtomicBoolean();
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    return authorized.get() ? Optional.of(token("new")) : Optional.empty();
                },
                Duration.ofMillis(400),
                10,
                ignored -> true);
        assertThatThrownBy(() -> cache.findAndPinNonBlocking("gateway", "user", ignored -> true))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            try {
                if (cache.findAndPinNonBlocking("gateway", "user", ignored -> true)
                        .isEmpty()) break;
            } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                // Wait for the first authoritative missing result.
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(5);
        }
        authorized.set(true);
        for (int i = 0; i < 10; i++) {
            assertThat(cache.findAndPinNonBlocking("gateway", "user", ignored -> true))
                    .isEmpty();
        }
        assertThat(loads).hasValue(1);
        Thread.sleep(450);
        assertThat(awaitNonBlocking(cache).accessToken()).isEqualTo("new");
        assertThat(loads).hasValue(2);
    }

    private static GatewayOAuthToken awaitNonBlocking(GatewayOAuthCredentialCache<GatewayOAuthToken> cache)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            try {
                var result = cache.findNonBlocking("gateway", "user");
                if (result.isPresent()) return result.orElseThrow();
            } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                // The first request starts the asynchronous load.
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static GatewayOAuthToken token(String accessToken) {
        return new GatewayOAuthToken("gateway", "user", accessToken, "refresh", "Bearer", null, List.of(), 0, 0);
    }
}
