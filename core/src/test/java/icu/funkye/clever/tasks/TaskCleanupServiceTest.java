package icu.funkye.clever.tasks;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskCleanupServiceTest {

    @Test
    void runOnceStopsAfterShortBatchAndUsesSingleCutoff() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TaskStore store = store((now, limit) -> {
            assertThat(now).isEqualTo(1234L);
            assertThat(limit).isEqualTo(5);
            return calls.getAndIncrement() == 0 ? 5 : 2;
        });
        TaskCleanupService service =
                new TaskCleanupService(store, new TaskCleanupSettings(Duration.ofMinutes(1), 5, 10), () -> 1234L);
        try {
            assertThat(service.runOnce()).isEqualTo(7);
            assertThat(calls.get()).isEqualTo(2);
        } finally {
            service.close();
        }
    }

    @Test
    void runOnceRecordsPartialDeletesWhenLaterBatchFails() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TaskStore store = store((now, limit) -> {
            if (calls.getAndIncrement() == 0) return limit;
            throw new IllegalStateException("boom");
        });
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        TaskCleanupService service =
                new TaskCleanupService(store, new TaskCleanupSettings(Duration.ofMinutes(1), 3, 4), () -> 1L, metrics);
        try {
            assertThatThrownBy(service::runOnce)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("boom");
            String text = metrics.prometheus();
            assertThat(text).contains("clever_task_cleanup_runs_total{outcome=\"failure\"} 1");
            assertThat(text).contains("clever_task_cleanup_deleted_total 3");
            assertThat(text).contains("clever_task_cleanup_duration_seconds_count 1");
        } finally {
            service.close();
        }
    }

    @Test
    void runOnceNeverExceedsConfiguredBatchCount() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TaskStore store = store((now, limit) -> {
            calls.incrementAndGet();
            return limit;
        });
        TaskCleanupService service =
                new TaskCleanupService(store, new TaskCleanupSettings(Duration.ofMinutes(1), 3, 4), () -> 1L);
        try {
            assertThat(service.runOnce()).isEqualTo(12);
            assertThat(calls.get()).isEqualTo(4);
        } finally {
            service.close();
        }
    }

    @Test
    void settingsRejectUnboundedValues() {
        assertThatThrownBy(() -> new TaskCleanupSettings(Duration.ZERO, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TaskCleanupSettings(Duration.ofMinutes(1), 10_001, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TaskCleanupSettings(Duration.ofMinutes(1), 1, 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static TaskStore store(DeleteExpired deleteExpired) {
        return new TaskStore() {
            @Override
            public TaskBinding create(TaskBinding binding) {
                return binding;
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public int deleteExpired(long now, int limit) throws Exception {
                return deleteExpired.apply(now, limit);
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    @FunctionalInterface
    private interface DeleteExpired {
        int apply(long now, int limit) throws Exception;
    }
}
