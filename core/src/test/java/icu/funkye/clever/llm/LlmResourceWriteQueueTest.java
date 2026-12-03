package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmResourceWriteQueueTest {
    @Test
    void reservationsApplyBackpressureBeforeDispatchAndPreserveOrderDuringOutage() throws Exception {
        var attempts = new AtomicInteger();
        var available = new AtomicBoolean();
        var persisted = new CopyOnWriteArrayList<Integer>();
        var failed = new CountDownLatch(1);
        try (var queue = new LlmResourceWriteQueue(2, Duration.ofSeconds(5))) {
            var first = queue.reserve();
            var second = queue.reserve();
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(queue.reserve()).isNull();
            first.submit(() -> {
                attempts.incrementAndGet();
                if (!available.get()) {
                    failed.countDown();
                    throw new SQLException("offline", "08006");
                }
                persisted.add(1);
            });
            second.submit(() -> persisted.add(2));
            assertThat(failed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(persisted).isEmpty();
            assertThat(queue.reserve()).isNull();
            available.set(true);
        }
        assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
        assertThat(persisted).containsExactlyElementsOf(List.of(1, 2));
    }

    @Test
    void cancellingAReservationFreesCapacityWithoutEnqueueingAWrite() throws Exception {
        try (var queue = new LlmResourceWriteQueue(1, Duration.ofSeconds(2))) {
            try (var reservation = queue.reserve()) {
                assertThat(reservation).isNotNull();
                assertThat(queue.reserve()).isNull();
            }
            try (var replacement = queue.reserve()) {
                assertThat(replacement).isNotNull();
            }
        }
    }
}
