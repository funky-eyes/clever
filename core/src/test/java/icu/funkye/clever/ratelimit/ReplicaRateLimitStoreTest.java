package icu.funkye.clever.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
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
}
