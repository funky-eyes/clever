package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    @Timeout(10)
    void staleMissRechecksFreshSnapshotBeforeStartingAnotherLoad() throws Exception {
        var reads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    reads.incrementAndGet();
                    return Optional.of("current");
                },
                Duration.ofMinutes(1),
                10);
        // Model a caller paused after it observed an empty snapshot: by the time it
        // reaches the load boundary, another caller has published a fresh snapshot.
        assertThat(cache.find("gateway", "user")).contains("current");
        var cellsField = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        cellsField.setAccessible(true);
        var entry = ((Map<?, ?>) cellsField.get(cache)).entrySet().iterator().next();
        var snapshotClass = Class.forName(GatewayOAuthCredentialCache.class.getName() + "$Snapshot");
        var loadForMiss = GatewayOAuthCredentialCache.class.getDeclaredMethod(
                "loadForMiss", entry.getKey().getClass(), entry.getValue().getClass(), snapshotClass);
        loadForMiss.setAccessible(true);
        var result = (CompletableFuture<?>) loadForMiss.invoke(cache, entry.getKey(), entry.getValue(), null);
        assertThat((Optional<?>) result.get(5, TimeUnit.SECONDS)).isPresent();
        assertThat(reads).hasValue(1);
    }

    @Test
    @Timeout(10)
    void staleExpiredSnapshotUsesNewerSuccessfulLoad() throws Exception {
        var reads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> Optional.of(reads.incrementAndGet() == 1 ? "old" : "new"),
                Duration.ofSeconds(1),
                10);
        assertThat(cache.find("gateway", "user")).contains("old");
        var entry = cacheEntry(cache);
        Object oldSnapshot = snapshot(entry.getValue());
        Thread.sleep(1_100);
        assertThat(cache.find("gateway", "user")).contains("new");
        assertThat(recheckMiss(cache, entry, oldSnapshot).get(5, TimeUnit.SECONDS))
                .isInstanceOf(Optional.class);
        assertThat(reads).hasValue(2);
    }

    @Test
    @Timeout(10)
    void staleMissJoinsAnOngoingForcedRefresh() throws Exception {
        var reads = new AtomicInteger();
        var refreshEntered = new CountDownLatch(1);
        var finishRefresh = new CountDownLatch(1);
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> {
                    if (reads.incrementAndGet() == 1) return Optional.of("old");
                    refreshEntered.countDown();
                    if (!finishRefresh.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("refresh timed out");
                    return Optional.of("new");
                },
                Duration.ofSeconds(1),
                10);
        assertThat(cache.find("gateway", "user")).contains("old");
        var entry = cacheEntry(cache);
        Object oldSnapshot = snapshot(entry.getValue());
        Thread.sleep(1_100);
        try {
            cache.refreshNonBlocking("gateway", "user");
            assertThat(refreshEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var joined = recheckMiss(cache, entry, oldSnapshot);
            assertThat(joined).isSameAs(currentLoad(cache));
            finishRefresh.countDown();
            assertThat(((Optional<?>) joined.get(5, TimeUnit.SECONDS)).orElseThrow())
                    .isSameAs(snapshot(entry.getValue()));
            assertThat(reads).hasValue(2);
        } finally {
            finishRefresh.countDown();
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
                Object heldKey = null;
                Object heldCell = null;
                try {
                    assertThat(firstRead.await(5, TimeUnit.SECONDS)).isTrue();
                    var entry = cacheEntry(cache);
                    heldKey = entry.getKey();
                    var acquire = GatewayOAuthCredentialCache.class.getDeclaredMethod("acquire", heldKey.getClass());
                    acquire.setAccessible(true);
                    heldCell = acquire.invoke(cache, heldKey);
                    Object cell = heldCell;
                    assertThat(cell).isSameAs(entry.getValue());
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
                    if (heldCell != null) {
                        var release = GatewayOAuthCredentialCache.class.getDeclaredMethod(
                                "releaseReader", heldKey.getClass(), heldCell.getClass());
                        release.setAccessible(true);
                        release.invoke(cache, heldKey, heldCell);
                    }
                }
            }
        }
    }

    @Test
    @Timeout(10)
    void detachedReaderRetriesWithNewCell() throws Exception {
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<String>(
                (gateway, user) -> Optional.of(loads.incrementAndGet() == 1 ? "old" : "new"),
                Duration.ofMinutes(1),
                10);
        // Replace the cell map before any lookup, so the test can act inside a later map read.
        Field cellsField = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        cellsField.setAccessible(true);
        var seen = new AtomicInteger(-1);
        var calls = new AtomicInteger();
        var armed = new AtomicBoolean();
        // The old cell's reader counter is captured up front, so get() performs no throwing reflection.
        Thread reader = Thread.currentThread();
        var counter = new AtomicReference<AtomicInteger>();
        var detached = new ConcurrentHashMap<Object, Object>() {
            @Override
            public Object get(Object key) {
                // Only the test thread's second map read triggers, after the lookup joined the old cell.
                boolean trigger = armed.get() && Thread.currentThread() == reader;
                if (trigger && calls.incrementAndGet() == 2) {
                    armed.set(false);
                    seen.set(counter.get().get());
                    cache.invalidate("g", "u");
                }
                return super.get(key);
            }
        };
        cellsField.set(cache, detached);
        assertThat(cache.find("g", "u")).contains("old");
        Object oldCell = currentCell(cache);
        counter.set(readers(oldCell));
        armed.set(true);
        // The second lookup takes a reader on the old cell, which is invalidated before it is read.
        assertThat(cache.find("g", "u")).contains("new");
        assertThat(calls).hasValue(2);
        assertThat(seen).hasValue(1);
        assertThat(counter.get()).hasValue(0);
        assertThat(currentCell(cache)).isNotSameAs(oldCell);
        // A later read is served from the new cell without another load.
        assertThat(cache.find("g", "u")).contains("new");
        assertThat(loads).hasValue(2);
    }

    private static AtomicInteger readers(Object cell) throws Exception {
        Field readersField = cell.getClass().getDeclaredField("readers");
        readersField.setAccessible(true);
        return (AtomicInteger) readersField.get(cell);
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

    private static Map.Entry<?, ?> cacheEntry(GatewayOAuthCredentialCache<?> cache) throws Exception {
        var field = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(cache)).entrySet().iterator().next();
    }

    private static Object snapshot(Object cell) throws Exception {
        var stateField = cell.getClass().getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = ((AtomicReference<?>) stateField.get(cell)).get();
        var method = state.getClass().getDeclaredMethod("snapshot");
        method.setAccessible(true);
        return method.invoke(state);
    }

    private static CompletableFuture<?> recheckMiss(
            GatewayOAuthCredentialCache<?> cache, Map.Entry<?, ?> entry, Object previous) throws Exception {
        var snapshotClass = Class.forName(GatewayOAuthCredentialCache.class.getName() + "$Snapshot");
        var method = GatewayOAuthCredentialCache.class.getDeclaredMethod(
                "loadForMiss", entry.getKey().getClass(), entry.getValue().getClass(), snapshotClass);
        method.setAccessible(true);
        return (CompletableFuture<?>) method.invoke(cache, entry.getKey(), entry.getValue(), previous);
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
