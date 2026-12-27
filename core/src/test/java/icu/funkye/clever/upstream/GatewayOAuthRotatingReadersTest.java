package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Race a new set of readers on each rotation. Assertions do not require any particular winner. */
class GatewayOAuthRotatingReadersTest {

    @Test
    @Timeout(30)
    void simultaneousReadersShareOneLoadAfterEachInvalidation() throws Exception {
        int readers = 6;
        int rotations = 256;
        var epoch = new AtomicInteger();
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<Integer>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    return Optional.of(epoch.get());
                },
                Duration.ofMinutes(1),
                10);
        var start = new CyclicBarrier(readers);
        try (var pool = Executors.newFixedThreadPool(readers)) {
            for (int generation = 1; generation <= rotations; generation++) {
                epoch.set(generation);
                cache.invalidate("gateway", "user");
                var pending = new ArrayList<Future<Optional<Integer>>>();
                for (int i = 0; i < readers; i++) {
                    pending.add(pool.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        return cache.find("gateway", "user");
                    }));
                }
                for (var read : pending) {
                    assertThat(read.get(5, TimeUnit.SECONDS)).contains(generation);
                }
                assertThat(cache.find("gateway", "user")).contains(generation);
                assertThat(loads).hasValue(generation);
                assertThat(cache.retainedEntryCount()).isOne();
            }
        }
    }
}
