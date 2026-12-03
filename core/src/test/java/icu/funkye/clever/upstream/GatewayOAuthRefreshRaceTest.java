package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthRefreshRaceTest {
    @Test
    @Timeout(15)
    void forcedRefreshDoesNotReuseACompletedInitialLoad() throws Exception {
        var entered = new CountDownLatch(1);
        var finishFirstRead = new CountDownLatch(1);
        var completionEntered = new CountDownLatch(1);
        var finishCompletion = new CountDownLatch(1);
        var secondRead = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var token = new AtomicReference<>("old");
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    int read = reads.incrementAndGet();
                    if (read == 1) {
                        entered.countDown();
                        if (!finishFirstRead.await(5, TimeUnit.SECONDS))
                            throw new IllegalStateException("first read timed out");
                        return Optional.of("old");
                    }
                    secondRead.countDown();
                    return Optional.of(token.get());
                },
                Duration.ofMinutes(1),
                10);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> cache.find("gateway", "user"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                CompletableFuture<?> loading = currentLoad(cache);
                loading.whenComplete((result, failure) -> {
                    completionEntered.countDown();
                    try {
                        if (!finishCompletion.await(8, TimeUnit.SECONDS))
                            throw new IllegalStateException("completion timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                });
                finishFirstRead.countDown();
                assertThat(completionEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(cache.findNonBlocking("gateway", "user")).contains("old");
                token.set("new");
                cache.refreshNonBlocking("gateway", "user");
                assertThat(secondRead.await(5, TimeUnit.SECONDS))
                        .as("forced refresh must start a new read")
                        .isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!cache.findNonBlocking("gateway", "user").equals(Optional.of("new"))
                        && System.nanoTime() - deadline < 0) Thread.sleep(10);
                assertThat(cache.findNonBlocking("gateway", "user")).contains("new");
            } finally {
                finishFirstRead.countDown();
                finishCompletion.countDown();
            }
        }
    }

    @Test
    @Timeout(15)
    void forcedRefreshWaitsForColdNonblockingFlightToComplete() throws Exception {
        var firstRead = new CountDownLatch(1);
        var releaseRead = new CountDownLatch(1);
        var completion = new CountDownLatch(1);
        var releaseCompletion = new CountDownLatch(1);
        var secondRead = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    if (reads.incrementAndGet() == 1) {
                        firstRead.countDown();
                        if (!releaseRead.await(5, TimeUnit.SECONDS))
                            throw new IllegalStateException("first read timed out");
                        return Optional.of("old");
                    }
                    secondRead.countDown();
                    return Optional.of("new");
                },
                Duration.ofMinutes(1),
                10);
        try {
            assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"));
            assertThat(firstRead.await(5, TimeUnit.SECONDS)).isTrue();
            currentLoad(cache).whenComplete((value, failure) -> {
                completion.countDown();
                try {
                    if (!releaseCompletion.await(8, TimeUnit.SECONDS))
                        throw new IllegalStateException("completion timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            });
            releaseRead.countDown();
            assertThat(completion.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.findNonBlocking("gateway", "user")).contains("old");
            cache.refreshNonBlocking("gateway", "user");
            releaseCompletion.countDown();
            assertThat(secondRead.await(5, TimeUnit.SECONDS))
                    .as("refresh must follow the completed cold flight")
                    .isTrue();
        } finally {
            releaseRead.countDown();
            releaseCompletion.countDown();
        }
    }

    @Test
    @Timeout(15)
    void forcedRefreshFollowsAnAlreadyRunningBlockingLoad() throws Exception {
        var reads = new AtomicInteger();
        var secondRead = new CountDownLatch(1);
        var finishSecondRead = new CountDownLatch(1);
        var thirdRead = new CountDownLatch(1);
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    int attempt = reads.incrementAndGet();
                    if (attempt == 2) {
                        secondRead.countDown();
                        if (!finishSecondRead.await(5, TimeUnit.SECONDS))
                            throw new IllegalStateException("second read timed out");
                    }
                    if (attempt == 3) thirdRead.countDown();
                    return Optional.of(attempt < 3 ? "old" : "new");
                },
                Duration.ofMinutes(1),
                10);
        assertThat(cache.find("gateway", "user")).contains("old");
        var cellsField = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        cellsField.setAccessible(true);
        var entry = ((Map<?, ?>) cellsField.get(cache)).entrySet().iterator().next();
        var load = GatewayOAuthCredentialCache.class.getDeclaredMethod(
                "load", entry.getKey().getClass(), entry.getValue().getClass());
        load.setAccessible(true);
        try {
            load.invoke(cache, entry.getKey(), entry.getValue());
            assertThat(secondRead.await(5, TimeUnit.SECONDS)).isTrue();
            cache.refreshNonBlocking("gateway", "user");
            finishSecondRead.countDown();
            assertThat(thirdRead.await(5, TimeUnit.SECONDS))
                    .as("refresh must follow the older blocking load")
                    .isTrue();
        } finally {
            finishSecondRead.countDown();
        }
    }

    @Test
    @Timeout(20)
    void emptyAndFailedLoadsKeepCellsWithReadersUntilNewFlightFinishes() throws Exception {
        for (boolean fail : new boolean[] {false, true}) {
            var reads = new AtomicInteger();
            var firstRead = new CountDownLatch(1);
            var releaseRead = new CountDownLatch(1);
            var completion = new CountDownLatch(1);
            var releaseCompletion = new CountDownLatch(1);
            var nextRead = new CountDownLatch(1);
            var cache = new GatewayOAuthCredentialCache<String>(
                    (gateway, user) -> {
                        if (reads.incrementAndGet() == 1) {
                            firstRead.countDown();
                            if (!releaseRead.await(5, TimeUnit.SECONDS))
                                throw new IllegalStateException("first read timed out");
                            if (fail) throw new IllegalStateException("simulated load failure");
                            return Optional.empty();
                        }
                        nextRead.countDown();
                        return Optional.of("new");
                    },
                    Duration.ofMinutes(1),
                    10);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                executor.submit(() -> cache.find("gateway", "user"));
                try {
                    assertThat(firstRead.await(5, TimeUnit.SECONDS)).isTrue();
                    Object cell = currentCell(cache);
                    currentLoad(cache).whenComplete((value, failure) -> {
                        completion.countDown();
                        try {
                            if (!releaseCompletion.await(8, TimeUnit.SECONDS))
                                throw new IllegalStateException("completion timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    });
                    releaseRead.countDown();
                    assertThat(completion.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(currentCell(cache))
                            .as("active reader retains its original cell")
                            .isSameAs(cell);
                    assertThatThrownBy(() -> cache.findNonBlocking("gateway", "user"));
                    assertThat(nextRead.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(currentCell(cache))
                            .as("the new flight stays in its original cell")
                            .isSameAs(cell);
                } finally {
                    releaseRead.countDown();
                    releaseCompletion.countDown();
                }
            }
        }
    }

    @Test
    @Timeout(10)
    void forcedRefreshDoesNotStartOnACellReservedForEviction() throws Exception {
        var reads = new AtomicInteger();
        var secondRead = new CountDownLatch(1);
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    if (reads.incrementAndGet() > 1) secondRead.countDown();
                    return Optional.of("old");
                },
                Duration.ofMinutes(1),
                10);
        assertThat(cache.find("gateway", "user")).contains("old");
        Object cell = currentCell(cache);
        Field readersField = cell.getClass().getDeclaredField("readers");
        readersField.setAccessible(true);
        var readers = (AtomicInteger) readersField.get(cell);
        assertThat(readers.compareAndSet(0, -1)).isTrue();
        try {
            cache.refreshNonBlocking("gateway", "user");
            assertThat(secondRead.await(500, TimeUnit.MILLISECONDS))
                    .as("a cell reserved for eviction cannot begin a refresh")
                    .isFalse();
        } finally {
            readers.compareAndSet(-1, 0);
        }
    }

    private static Object currentCell(GatewayOAuthCredentialCache<?> cache) throws Exception {
        Field cellsField = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        cellsField.setAccessible(true);
        return ((Map<?, ?>) cellsField.get(cache)).values().iterator().next();
    }

    private static CompletableFuture<?> currentLoad(GatewayOAuthCredentialCache<?> cache) throws Exception {
        Object cell = currentCell(cache);
        Field stateField = cell.getClass().getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = ((AtomicReference<?>) stateField.get(cell)).get();
        var loading = state.getClass().getDeclaredMethod("loading");
        loading.setAccessible(true);
        return (CompletableFuture<?>) loading.invoke(state);
    }
}
