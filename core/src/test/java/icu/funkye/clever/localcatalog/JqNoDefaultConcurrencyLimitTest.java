package icu.funkye.clever.localcatalog;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JqNoDefaultConcurrencyLimitTest {
    @Test
    void noConfiguredLimitAllowsMoreThanTwoConcurrentIsolatedWorkers() throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var barrier = new CyclicBarrier(3);
        try (var sandbox =
                        new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(15), 0, 1024 * 1024), 1024 * 1024);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 3; i++) {
                calls.add(executor.submit(() -> {
                    barrier.await();
                    var result = sandbox.apply(json.createObjectNode(), "reduce range(0;100000) as $i (0; . + $i)");
                    assertThat(result.isArray()).isTrue();
                    assertThat(result.size()).isEqualTo(1);
                    assertThat(result.get(0).asLong()).isEqualTo(4_999_950_000L);
                    return null;
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (sandbox.leasedWorkersForTesting() < 3 && System.nanoTime() < deadline) Thread.sleep(1);
            assertThat(sandbox.leasedWorkersForTesting()).isEqualTo(3);
            for (var call : calls) call.get(20, TimeUnit.SECONDS);
        }
    }
}
