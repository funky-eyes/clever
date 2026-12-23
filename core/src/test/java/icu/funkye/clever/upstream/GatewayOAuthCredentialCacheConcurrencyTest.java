package icu.funkye.clever.upstream;

import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Deterministic guard for the single-flight contract in {@link GatewayOAuthCredentialCache}.
 *
 * <p>When a caller misses a cold cell, {@link GatewayOAuthCredentialCache#load} exposes two legitimate
 * interleavings: the caller that wins the {@code cell.state} compare-and-set starts the durable load, while a later
 * caller observes the already-installed future ({@code existing != null}) and waits on that same flight. A losing
 * compare-and-set retries through a back-edge. The single-flight contract is that a joiner must never start a second
 * load, and must observe exactly the value (or failure) of the one flight it joined.</p>
 *
 * <p>The cache exposes no joiner counter, so this test proves "the second reader is already waiting" from two
 * observables that are reliable for virtual threads: the loader-invocation count (must stay at one, i.e. the second
 * caller did not begin its own load) and {@link Thread#getState()} {@code WAITING} for the second caller's thread
 * (a virtual thread parked inside the joined future's {@code CompletableFuture#get()}). The test waits on those
 * observables with a bounded deadline before releasing the loader, so it never relies on collision probability.</p>
 */
class GatewayOAuthCredentialCacheConcurrencyTest {

    @Test
    @Timeout(20)
    void invalidationDuringOutageEligibilityRejectsTheDetachedSnapshot() throws Exception {
        var loads = new AtomicInteger();
        var checks = new AtomicInteger();
        var checkingFallback = new CountDownLatch(1);
        var eligible = new CompletableFuture<Boolean>();
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> switch (loads.incrementAndGet()) {
                    case 1 -> Optional.of("original");
                    case 2 -> throw new SQLTransientConnectionException("fixture outage");
                    case 3 -> Optional.of("replacement");
                    default -> throw new AssertionError("unexpected credential load");
                },
                Duration.ofMillis(500),
                8,
                value -> {
                    assertThat(value).isEqualTo("original");
                    if (checks.incrementAndGet() == 1) return true;
                    checkingFallback.countDown();
                    return eligible.orTimeout(5, TimeUnit.SECONDS).join();
                });
        assertThat(cache.find("gateway", "user")).contains("original");
        // Observe the failed reload and allowed fallback before racing a second reader with invalidation.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cache.servedDuringStoreFailure("gateway", "user", "original", true)) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
            assertThat(cache.find("gateway", "user")).contains("original");
        }
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var reader = executor.submit(() -> catchThrowable(() -> cache.findNonBlocking("gateway", "user")));
                assertThat(checkingFallback.await(5, TimeUnit.SECONDS)).isTrue();
                cache.invalidate("gateway", "user");
                eligible.complete(true);
                assertThat(reader.get(5, TimeUnit.SECONDS))
                        .isInstanceOfSatisfying(McpServiceException.class, e -> assertThat(e.code())
                                .isEqualTo(-32001));
                assertThat(loads).hasValue(2);
                assertThat(cache.find("gateway", "user")).contains("replacement");
                assertThat(loads).hasValue(3);
            } finally {
                eligible.complete(false);
            }
        }
    }

    @Test
    @Timeout(30)
    void joinerWaitsOnTheInFlightLoadAndSharesItsPublishedSuccess() throws Exception {
        var loads = new AtomicInteger();
        var loadEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLoad = new java.util.concurrent.CountDownLatch(1);
        // Distinct, non-interned instance so the assertion checks true object identity of the published snapshot.
        var published = new String("published");
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    loadEntered.countDown();
                    if (!releaseLoad.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timed out");
                    return Optional.of(published);
                },
                Duration.ofMinutes(1),
                64);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var secondThread = new AtomicReference<Thread>();
            try {
                Future<Optional<String>> first = executor.submit(() -> cache.find("gateway", "user"));
                assertThat(loadEntered.await(10, TimeUnit.SECONDS))
                        .as("the first caller must start the durable load")
                        .isTrue();
                // Start the second reader only after the flight exists, then prove it is parked in the join.
                Future<Optional<String>> second = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    return cache.find("gateway", "user");
                });
                awaitParked(secondThread, loads, 1, "second reader joining the in-flight load");
                assertThat(first.isDone())
                        .as("the first caller's single load must still be in flight when the joiner is parked")
                        .isFalse();
                assertThat(loads)
                        .as("the second caller must not have started its own load")
                        .hasValue(1);

                releaseLoad.countDown();

                var firstValue = first.get(10, TimeUnit.SECONDS).orElseThrow();
                var secondValue = second.get(10, TimeUnit.SECONDS).orElseThrow();
                assertThat(firstValue)
                        .as("both callers observe the one published snapshot")
                        .isSameAs(published);
                assertThat(secondValue)
                        .as("both callers observe the one published snapshot")
                        .isSameAs(published);
                assertThat(loads)
                        .as("exactly one durable load served both callers")
                        .hasValue(1);
                // The published snapshot is retained and reused by a warm read without another durable read.
                assertThat(cache.find("gateway", "user").orElseThrow()).isSameAs(published);
                assertThat(loads).as("a warm read must not reload").hasValue(1);
            } finally {
                releaseLoad.countDown();
            }
        }
    }

    @Test
    @Timeout(30)
    void joinerSharesTheInFlightFailureAndRecoveryStartsAFreshLoad() throws Exception {
        var loads = new AtomicInteger();
        var loadEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLoad = new java.util.concurrent.CountDownLatch(1);
        var recovered = new String("recovered");
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    int attempt = loads.incrementAndGet();
                    if (attempt == 1) {
                        loadEntered.countDown();
                        if (!releaseLoad.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("release timed out");
                        throw new IllegalStateException("durable store failed");
                    }
                    return Optional.of(recovered);
                },
                Duration.ofMinutes(1),
                64);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var secondThread = new AtomicReference<Thread>();
            try {
                Future<Optional<String>> first = executor.submit(() -> cache.find("gateway", "user"));
                assertThat(loadEntered.await(10, TimeUnit.SECONDS))
                        .as("the first caller must start the durable load")
                        .isTrue();
                Future<Optional<String>> second = executor.submit(() -> {
                    secondThread.set(Thread.currentThread());
                    return cache.find("gateway", "user");
                });
                awaitParked(secondThread, loads, 1, "second reader joining the failing in-flight load");
                assertThat(loads)
                        .as("the second caller must not have started its own load")
                        .hasValue(1);

                releaseLoad.countDown();

                var firstFailure = catchThrowable(() -> first.get(10, TimeUnit.SECONDS));
                var secondFailure = catchThrowable(() -> second.get(10, TimeUnit.SECONDS));
                assertThat(firstFailure).isInstanceOf(ExecutionException.class);
                assertThat(secondFailure).isInstanceOf(ExecutionException.class);
                // A shared failure: both callers observe the same cause instance from the single flight.
                assertThat(firstFailure.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("durable store failed");
                assertThat(secondFailure.getCause())
                        .as("the joiner must observe the same failure, not a second independent load")
                        .isSameAs(firstFailure.getCause());
                assertThat(loads)
                        .as("one failed load attempt served both callers")
                        .hasValue(1);

                // Recovery: a later read starts a brand-new load, which then serves warm reads.
                assertThat(cache.find("gateway", "user").orElseThrow())
                        .as("a later read must trigger a fresh successful load")
                        .isSameAs(recovered);
                assertThat(loads).hasValue(2);
                assertThat(cache.find("gateway", "user").orElseThrow())
                        .as("a warm read reuses the recovered snapshot")
                        .isSameAs(recovered);
                assertThat(loads).as("a warm read must not reload").hasValue(2);
            } finally {
                releaseLoad.countDown();
            }
        }
    }

    @Test
    @Timeout(30)
    void interruptedJoinerFailsAloneAndDoesNotCancelOrPoisonTheSharedLoad() throws Exception {
        var loads = new AtomicInteger();
        var loadEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseLoad = new java.util.concurrent.CountDownLatch(1);
        var published = new String("published");
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    loadEntered.countDown();
                    if (!releaseLoad.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timed out");
                    return Optional.of(published);
                },
                Duration.ofMinutes(1),
                64);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var joinerThread = new AtomicReference<Thread>();
            try {
                Future<Optional<String>> leader = executor.submit(() -> cache.find("gateway", "user"));
                assertThat(loadEntered.await(10, TimeUnit.SECONDS)).isTrue();
                var joiner = executor.submit(() -> {
                    joinerThread.set(Thread.currentThread());
                    var failure = catchThrowable(() -> cache.find("gateway", "user"));
                    assertThat(failure).isInstanceOf(InterruptedException.class);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                });
                awaitParked(joinerThread, loads, 1, "reader joining the held credential load");
                // Interrupt the reader itself so its assertions are still observable through get().
                joinerThread.get().interrupt();
                joiner.get(10, TimeUnit.SECONDS);
                assertThat(leader.isDone()).isFalse();

                releaseLoad.countDown();
                assertThat(leader.get(10, TimeUnit.SECONDS).orElseThrow()).isSameAs(published);
                assertThat(cache.find("gateway", "user").orElseThrow()).isSameAs(published);
                assertThat(loads).hasValue(1);
            } finally {
                releaseLoad.countDown();
            }
        }
    }

    /**
     * Waits, with a bounded deadline and no sleeps, until the given caller thread is parked
     * ({@link Thread.State#WAITING}) while exactly {@code expectedLoads} loader invocations have happened.
     *
     * <p>A virtual thread blocked inside the joined {@code CompletableFuture#get()} is {@code WAITING}. Because the
     * caller was observed running this cache call (it set its own thread reference) and the loader count has not
     * advanced past the single in-flight load, that park can only be the wait on the existing flight; a caller that
     * started its own load would raise the loader count and fail fast here.</p>
     */
    private static void awaitParked(
            AtomicReference<Thread> callerThread, AtomicInteger loads, int expectedLoads, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Thread parked;
        while ((parked = callerThread.get()) == null
                || parked.getState() != Thread.State.WAITING
                || loads.get() != expectedLoads) {
            if (loads.get() > expectedLoads) {
                throw new AssertionError(description + ": caller started its own load; loader invoked " + loads.get()
                        + " times, expected " + expectedLoads);
            }
            if (System.nanoTime() - deadline >= 0) {
                Thread.State state = parked == null ? null : parked.getState();
                throw new AssertionError(description + ": caller never parked on the in-flight load within 10s"
                        + " (state=" + state + ", loads=" + loads.get() + ")");
            }
            Thread.onSpinWait();
        }
    }
}
