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

    private static CompletableFuture<?> currentLoad(GatewayOAuthCredentialCache<?> cache) throws Exception {
        Field cellsField = GatewayOAuthCredentialCache.class.getDeclaredField("cells");
        cellsField.setAccessible(true);
        Object cell = ((Map<?, ?>) cellsField.get(cache)).values().iterator().next();
        Field stateField = cell.getClass().getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = ((AtomicReference<?>) stateField.get(cell)).get();
        var loading = state.getClass().getDeclaredMethod("loading");
        loading.setAccessible(true);
        return (CompletableFuture<?>) loading.invoke(state);
    }
}
