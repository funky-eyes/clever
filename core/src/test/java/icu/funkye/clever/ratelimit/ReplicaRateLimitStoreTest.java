package icu.funkye.clever.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ReplicaRateLimitStoreTest {
    @Test
    void tokenBucketsAreIndependentPerReplicaAndExpireWhenIdle() {
        try (var first = new ReplicaRateLimitStore();
                var second = new ReplicaRateLimitStore()) {
            assertThat(first.acquire("p", "s", 120_000, 1, 60_000, 1, RateLimitAlgorithm.TOKEN_BUCKET)
                            .allowed())
                    .isTrue();
            assertThat(first.acquire("p", "s", 120_000, 1, 60_000, 1, RateLimitAlgorithm.TOKEN_BUCKET)
                            .allowed())
                    .isFalse();
            assertThat(second.acquire("p", "s", 120_000, 1, 60_000, 1, RateLimitAlgorithm.TOKEN_BUCKET)
                            .allowed())
                    .isTrue();
            assertThat(first.deleteExpired(301)).isEqualTo(1);
        }
    }

    @Test
    void tokenBucketRefillsAtExpectedBoundaries() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            assertThat(store.acquire("token", "s", 1_000, 1, 1_000, 2, token).allowed())
                    .isTrue();
            assertThat(store.acquire("token", "s", 1_000, 1, 1_000, 2, token).allowed())
                    .isTrue();
            assertThat(store.acquire("token", "s", 1_000, 1, 1_000, 2, token).allowed())
                    .isFalse();
            assertThat(store.acquire("token", "s", 2_000, 1, 1_000, 2, token).allowed())
                    .isTrue();
        }
    }

    @Test
    void tokenBucketDoesNotRefillTwiceForOutOfOrderRequests() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            assertThat(store.acquire("p", "s", 1_000, 1, 1_000, 1, token).allowed())
                    .isTrue();
            assertThat(store.acquire("p", "s", 2_000, 1, 1_000, 1, token).allowed())
                    .isTrue();
            assertThat(store.acquire("p", "s", 1_000, 1, 1_000, 1, token).allowed())
                    .isFalse();
            assertThat(store.acquire("p", "s", 2_000, 1, 1_000, 1, token).allowed())
                    .isFalse();
            assertThat(store.acquire("p", "s", 3_000, 1, 1_000, 1, token).allowed())
                    .isTrue();
        }
    }

    @Test
    void changingTokenPolicyRetainsPreviouslyConsumedTokens() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            assertThat(store.acquire("p", "s", 1_000, 1, 1_000, 2, token).allowed())
                    .isTrue();
            assertThat(store.acquire("p", "s", 1_000, 1, 1_000, 2, token).allowed())
                    .isTrue();
            assertThat(store.acquire("p", "s", 1_000, 2, 1_000, 2, token).allowed())
                    .isFalse();
            assertThat(store.acquire("p", "s", 1_500, 2, 1_000, 2, token).allowed())
                    .isTrue();
        }
    }

    @Test
    void changingRefillRateDoesNotApplyNewRateToPastTime() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            assertThat(store.acquire("p", "s", 1_000, 1, 1_000, 1, token).allowed())
                    .isTrue();
            assertThat(store.acquire("p", "s", 1_500, 2, 1_000, 1, token).allowed())
                    .isFalse();
            assertThat(store.acquire("p", "s", 2_000, 2, 1_000, 1, token).allowed())
                    .isTrue();
        }
    }

    @Test
    void sharedTokensAreScopedToBothPolicyAndCaller() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            var consumed = new RateLimitResult(true, 0, 2);
            var exhausted = new RateLimitResult(false, 0, 2);
            assertThat(store.acquire("team-policy", "same-caller", 1_000, 1, 1_000, 1, token))
                    .isEqualTo(consumed);
            assertThat(store.acquire("team-policy", "same-caller", 1_000, 1, 1_000, 1, token))
                    .isEqualTo(exhausted);
            assertThat(store.acquire("team-policy", "other-caller", 1_000, 1, 1_000, 1, token))
                    .isEqualTo(consumed);
            assertThat(store.acquire("tool-policy", "same-caller", 1_000, 1, 1_000, 1, token))
                    .isEqualTo(consumed);
        }
    }

    @Test
    void fractionalRefillReportsTheNextAvailableWholeSecond() {
        try (var store = new ReplicaRateLimitStore()) {
            var token = RateLimitAlgorithm.TOKEN_BUCKET;
            assertThat(store.acquire("p", "s", 1_667, 3, 1_000, 1, token)).isEqualTo(new RateLimitResult(true, 0, 3));
            assertThat(store.acquire("p", "s", 2_000, 3, 1_000, 1, token)).isEqualTo(new RateLimitResult(false, 0, 3));
            assertThat(store.acquire("p", "s", 2_001, 3, 1_000, 1, token).allowed())
                    .isTrue();
        }
    }

    @Test
    void cleanupWaitsForTheFullRefillHorizonAndIdleGrace() {
        var store = new ReplicaTokenBucketStore();
        assertThat(store.acquire("p", "s", 2_000, 3, 1_000, 4).remaining()).isEqualTo(3);
        assertThat(store.acquire("p", "s", 1_000, 3, 1_000, 4).remaining()).isEqualTo(2);

        // Replenishing a burst of four takes 1,334 ms at three tokens per second.
        assertThat(store.cleanup(123_334)).isZero();
        assertThat(store.cleanup(123_335)).isOne();
        assertThat(store.acquire("p", "s", 123_335, 3, 1_000, 4).remaining()).isEqualTo(3);
    }

    @Test
    void orderedPolicyChangesShareAvailableTokensAcrossCallers() throws Exception {
        try (var store = new ReplicaRateLimitStore();
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(acquireOnCaller(callers, store, 1_000, 1, 4).remaining()).isEqualTo(3);
            assertThat(acquireOnCaller(callers, store, 1_000, 2, 2).remaining()).isOne();
            assertThat(acquireOnCaller(callers, store, 1_000, 1, 4).allowed()).isTrue();
            assertThat(acquireOnCaller(callers, store, 1_999, 1, 4).allowed()).isFalse();
            assertThat(acquireOnCaller(callers, store, 2_000, 1, 4).allowed()).isTrue();
        }
    }

    private static RateLimitResult acquireOnCaller(
            ExecutorService callers, ReplicaRateLimitStore store, long now, int limit, int burst) throws Exception {
        return callers.submit(() -> store.acquire("p", "s", now, limit, 1_000, burst, RateLimitAlgorithm.TOKEN_BUCKET))
                .get(10, TimeUnit.SECONDS);
    }

    @Test
    void concurrentPolicyChangesDoNotCreateExtraTokens() throws Exception {
        try (var store = new ReplicaRateLimitStore();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var futures = java.util.stream.IntStream.range(0, 100)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return store.acquire("p", "s", 1_000, 1 + i % 2, 1_000, 4, RateLimitAlgorithm.TOKEN_BUCKET)
                                .allowed();
                    }))
                    .toList();
            start.countDown();
            int allowed = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) allowed++;
            assertThat(allowed).isEqualTo(4);
        }
    }

    @Test
    void concurrentRequestsNeverExceedTheConfiguredReplicaQuota() throws Exception {
        try (var store = new ReplicaRateLimitStore();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var futures = java.util.stream.IntStream.range(0, 500)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return store.acquire("p", "s", 60_000, 100, 60_000, 100, RateLimitAlgorithm.TOKEN_BUCKET)
                                .allowed();
                    }))
                    .toList();
            start.countDown();
            int allowed = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) allowed++;
            assertThat(allowed).isEqualTo(100);
        }
    }

    @Test
    void concurrentDenialsShareTheAbsoluteResetTime() throws Exception {
        assertConcurrentResetTimes(1);
    }

    @Test
    void concurrentLastTokenConsumptionPreservesTheAbsoluteResetTimes() throws Exception {
        assertConcurrentResetTimes(2);
    }

    private static void assertConcurrentResetTimes(int burst) throws Exception {
        try (var store = new ReplicaRateLimitStore();
                var callers = Executors.newFixedThreadPool(2)) {
            var scopes = new String[25_000];
            for (int i = 0; i < scopes.length; i++) {
                scopes[i] = "reset-" + i;
                assertThat(acquireSlowBucket(store, scopes[i], 1_000, burst))
                        .isEqualTo(new RateLimitResult(true, burst - 1, 61));
            }
            var start = new CyclicBarrier(2);
            var early = callers.submit(() -> concurrentResults(store, start, scopes, 2_000, burst));
            var late = callers.submit(() -> concurrentResults(store, start, scopes, 3_000, burst));
            var earlyResults = early.get(15, TimeUnit.SECONDS);
            var lateResults = late.get(15, TimeUnit.SECONDS);
            for (int i = 0; i < scopes.length; i++) {
                assertResetTime(earlyResults[i]);
                assertResetTime(lateResults[i]);
                int admissions = (earlyResults[i].allowed() ? 1 : 0) + (lateResults[i].allowed() ? 1 : 0);
                assertThat(admissions).isEqualTo(burst - 1);
            }
        }
    }

    private static void assertResetTime(RateLimitResult result) {
        long expected = result.allowed() ? 121 : 61;
        assertThat(result).isEqualTo(new RateLimitResult(result.allowed(), 0, expected));
    }

    private static RateLimitResult[] concurrentResults(
            ReplicaRateLimitStore store, CyclicBarrier start, String[] scopes, long now, int burst) throws Exception {
        var results = new RateLimitResult[scopes.length];
        for (int i = 0; i < scopes.length; i++) {
            start.await(5, TimeUnit.SECONDS);
            results[i] = acquireSlowBucket(store, scopes[i], now, burst);
        }
        return results;
    }

    private static RateLimitResult acquireSlowBucket(ReplicaRateLimitStore store, String scope, long now, int burst) {
        return store.acquire("reset", scope, now, 1, 60_000, burst, RateLimitAlgorithm.TOKEN_BUCKET);
    }
}
