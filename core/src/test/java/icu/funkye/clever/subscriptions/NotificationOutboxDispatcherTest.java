package icu.funkye.clever.subscriptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class NotificationOutboxDispatcherTest {
    @Test
    void subMillisecondDispatchIntervalCanStart() {
        RecordingJournal journal = new RecordingJournal(result(0, 0));
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofNanos(500_000L), Duration.ofHours(1), 1, 1),
                PlatformRuntimeMetrics.disabled());

        dispatcher.start();
        dispatcher.close();
    }

    @Test
    void drainsUntilPartialBatchThenStops() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                result(3, 3), result(3, 3), result(1, 1), result(3, 3));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal, new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 3, 8), metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(7);
        assertThat(journal.dispatchCalls).isEqualTo(3);
        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"} 1");
        assertThat(text).doesNotContain("clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"}");
        assertThat(text).contains("clever_notification_outbox_dispatch_max_batches_per_run 8");
        dispatcher.close();
    }

    @Test
    void fullBacklogIsBoundedPerRun() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                result(4, 4), result(4, 4), result(4, 4), result(4, 4), result(4, 4));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal, new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 3), metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(12);
        assertThat(journal.dispatchCalls).isEqualTo(3);
        String text = metrics.prometheus();
        assertThat(text).contains(
                "clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"} 1");
        assertThat(text).contains(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"promoted_only\"} 1");
        assertThat(text).doesNotContain("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"}");
        assertThat(text).contains("clever_notification_outbox_dispatch_max_batches_per_run 3");
        dispatcher.close();
    }

    @Test
    void rejectsInvalidJournalDispatchCounts() {
        RecordingJournal journal = new RecordingJournal(result(5, 5));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 1),
                metrics);

        assertThatThrownBy(dispatcher::runOnce)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("invalid processed count");

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"failure\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"failure\"} 1");
        assertThat(text).doesNotContain("clever_notification_outbox_dispatch_attempts_total{outcome=\"promoted\"}");
        dispatcher.close();
    }

    @Test
    void safeCyclePublishesDispatchAndBacklogMetrics() {
        RecordingJournal journal = new RecordingJournal(result(2, 2), result(0, 0));
        journal.status = new NotificationJournal.NotificationOutboxStatus(
                3, 1, 7, System.currentTimeMillis() - 5_000L);
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 4, 1),
                metrics);

        dispatcher.runSafely();
        dispatcher.runSafely();

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatched_total 2");
        assertThat(text).contains("clever_notification_outbox_dispatch_failures_total 0");
        assertThat(text).contains("clever_notification_outbox_pending 3");
        assertThat(text).contains("clever_notification_outbox_deferred 1");
        assertThat(text).contains("clever_notification_outbox_ready 2");
        assertThat(text).contains("clever_notification_outbox_max_dispatch_attempts 7");
        assertThat(text).contains("clever_notification_outbox_oldest_age_seconds ");
        assertThat(text).contains("clever_notification_outbox_oldest_ready_age_seconds 0");
        assertThat(text).contains("clever_notification_outbox_oldest_ready_age_available 0");
        assertThat(text).contains("clever_notification_outbox_dispatch_run_duration_seconds_count 2");
        assertThat(text).contains("clever_notification_outbox_dispatch_schedule_lag_seconds_count 1");
        assertThat(journal.statusCalls).isEqualTo(1);
        dispatcher.close();
    }

    @Test
    void statusSamplingFailureLeavesLastGoodGaugeButMarksEvidenceStale() {
        RecordingJournal journal = new RecordingJournal(result(0, 0), result(0, 0));
        journal.status = new NotificationJournal.NotificationOutboxStatus(
                2, 0, 0, System.currentTimeMillis() - 1_000L);
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofNanos(1), 4, 1),
                metrics);

        dispatcher.runSafely();
        journal.failStatus = true;
        dispatcher.runSafely();

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_ready 2");
        assertThat(text).contains("clever_notification_outbox_status_sample_failures_total 1");
        assertThat(text).contains(
                "clever_notification_outbox_status_sample_duration_seconds_count{outcome=\"success\"} 1");
        assertThat(text).contains(
                "clever_notification_outbox_status_sample_duration_seconds_count{outcome=\"failure\"} 1");
        assertThat(text).doesNotContain(
                "clever_notification_outbox_status_last_success_unixtime_seconds 0\n");
        assertThat(journal.statusCalls).isEqualTo(2);
        dispatcher.close();
    }

    @Test
    void statusObservationTimestampDrivesFreshnessAndAgeEvidence() {
        RecordingJournal journal = new RecordingJournal(result(0, 0));
        long observedAt = System.currentTimeMillis() - 2_000L;
        journal.status = new NotificationJournal.NotificationOutboxStatus(
                1, 0, 0, observedAt - 5_000L, observedAt - 5_000L, observedAt);
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 4, 1),
                metrics);

        dispatcher.runSafely();

        String text = metrics.prometheus();
        assertThat(metricValue(
                text,
                "clever_notification_outbox_status_last_success_unixtime_seconds"))
                .isEqualTo(observedAt / 1000.0d);
        assertThat(metricValue(text, "clever_notification_outbox_oldest_age_seconds")).isEqualTo(5.0d);
        assertThat(metricValue(text, "clever_notification_outbox_oldest_ready_age_seconds")).isEqualTo(5.0d);
        dispatcher.close();
    }

    @Test
    void fencedBatchPublishesFenceTimingMetricsWithoutCountingIdleBatch() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                fencedResult(2, 2, 1_000_000L, 2_000_000L),
                result(0, 0));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 4, 1),
                metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(2);
        assertThat(dispatcher.runOnce()).isZero();

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatch_outside_fence_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_wait_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_hold_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_batches_total 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_processed_rows_total 2");
        assertThat(text).contains("clever_notification_outbox_publish_fence_promoted_rows_total 2");
        assertThat(text).contains("clever_notification_outbox_dispatch_batch_size 4");
        dispatcher.close();
    }

    @Test
    void phasedFenceDiagnosticsAreExportedOnlyWhenAvailable() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                phasedFencedResult(2, 2, 3_000_000L, 500_000L, 1_500_000L, 1_000_000L),
                fencedResult(1, 1, 1_000_000L, 2_000_000L));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 4, 1),
                metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(2);
        assertThat(dispatcher.runOnce()).isEqualTo(1);

        String text = metrics.prometheus();
        assertThat(text).contains(
                "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"prepare\"} 1");
        assertThat(text).contains(
                "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"journal_mutation\"} 1");
        assertThat(text).contains(
                "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"finalize\"} 1");
        dispatcher.close();
    }

    @Test
    void fencedEmptyRaceIsCountedSeparatelyFromIdleEmpty() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                fencedResult(0, 0, 1_000_000L, 2_000_000L),
                result(0, 0));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 8, 1),
                metrics);

        assertThat(dispatcher.runOnce()).isZero();
        assertThat(dispatcher.runOnce()).isZero();

        String text = metrics.prometheus();
        assertThat(text).contains(
                "clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"empty\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_outside_fence_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_batches_total 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_processed_rows_total 0");
        dispatcher.close();
    }

    @Test
    void failedDispatchStillRecordsLatency() {
        NotificationJournal failingJournal = new NotificationJournal() {
            @Override
            public NotificationOutboxDispatchResult dispatchPendingBatch(int limit) {
                throw new IllegalStateException("synthetic dispatch failure");
            }

            @Override
            public NotificationOutboxStatus outboxStatus() {
                return new NotificationOutboxStatus(0, 0, 0, null);
            }

            @Override public long publish(NotificationEventDraft event) { return 0L; }
            @Override public List<NotificationEvent> readAfter(long sequence, int limit) { return List.of(); }
            @Override public long latestSequence() { return 0L; }
            @Override public int deleteOlderThan(long createdAtExclusive) { return 0; }
        };
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                failingJournal,
                new NotificationOutboxDispatcherSettings(
                        Duration.ofSeconds(1), Duration.ofHours(1), 4, 1),
                metrics);

        dispatcher.runSafely();

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatch_failures_total 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_duration_seconds_count 1");
        dispatcher.close();
    }

    @Test
    void legacyDispatchPendingOverrideRemainsCompatible() throws Exception {
        NotificationJournal legacy = new NotificationJournal() {
            private int calls;

            @Override
            public int dispatchPending(int limit) {
                return calls++ == 0 ? 1 : 0;
            }

            @Override public long publish(NotificationEventDraft event) { return 0L; }
            @Override public List<NotificationEvent> readAfter(long sequence, int limit) { return List.of(); }
            @Override public long latestSequence() { return 0L; }
            @Override public int deleteOlderThan(long createdAtExclusive) { return 0; }
        };
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                legacy, new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 4));

        assertThat(dispatcher.runOnce()).isEqualTo(1);
        dispatcher.close();
    }

    @Test
    void poisonOnlyFullBatchDoesNotHideHealthyRowsBehindIt() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                result(0, 4),
                result(1, 1));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 4),
                metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(1);
        assertThat(journal.dispatchCalls).isEqualTo(2);
        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"} 1");
        assertThat(text).doesNotContain("clever_notification_outbox_dispatch_budget_exhaustions_total{");
        dispatcher.close();
    }

    @Test
    void poisonOnlyFullBatchesReportPoisonBudgetExhaustion() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                result(0, 4),
                result(0, 4),
                result(1, 1));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 2),
                metrics);

        assertThat(dispatcher.runOnce()).isZero();
        assertThat(journal.dispatchCalls).isEqualTo(2);
        String text = metrics.prometheus();
        assertThat(text).contains(
                "clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"} 1");
        assertThat(text).contains(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"poison_only\"} 1");
        assertThat(text).doesNotContain(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"promoted_only\"}");
        dispatcher.close();
    }

    @Test
    void mixedFullBatchesReportMixedBudgetExhaustion() throws Exception {
        RecordingJournal journal = new RecordingJournal(
                result(0, 4),
                result(4, 4),
                result(1, 1));
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                journal,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 4, 2),
                metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(4);
        assertThat(journal.dispatchCalls).isEqualTo(2);
        String text = metrics.prometheus();
        assertThat(text).contains(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"mixed\"} 1");
        assertThat(text).doesNotContain(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"poison_only\"}");
        assertThat(text).doesNotContain(
                "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"promoted_only\"}");
        dispatcher.close();
    }

    @Test
    void dispatchResultFenceTimingContractIsFailClosedAndLegacyCompatible() {
        NotificationJournal.NotificationOutboxDispatchResult legacy = result(1, 1);
        assertThat(legacy.publishFenceAcquired()).isFalse();
        assertThat(legacy.publishFenceWaitNanos()).isZero();
        assertThat(legacy.publishFenceHoldNanos()).isZero();
        assertThat(legacy.publishFencePhaseTimingsAvailable()).isFalse();

        NotificationJournal.NotificationOutboxDispatchResult legacyFence =
                fencedResult(1, 1, 1L, 3L);
        assertThat(legacyFence.publishFencePhaseTimingsAvailable()).isFalse();

        assertThatThrownBy(() -> new NotificationJournal.NotificationOutboxDispatchResult(
                1, 1, false, 1L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require an acquired fence");
        assertThatThrownBy(() -> new NotificationJournal.NotificationOutboxDispatchResult(
                1, 1, true, -1L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-negative");
        assertThatThrownBy(() -> new NotificationJournal.NotificationOutboxDispatchResult(
                1, 1, true, 0L, 2L, true, 1L, 1L, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must equal total hold time");
        assertThatThrownBy(() -> new NotificationJournal.NotificationOutboxDispatchResult(
                1, 1, true, 0L, 3L, false, 1L, 1L, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require phase timing availability");
    }

    @Test
    void settingsFailClosedOnUnboundedOrNonPositiveValues() {
        assertThatThrownBy(() -> new NotificationOutboxDispatcherSettings(Duration.ZERO, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationOutboxDispatcherSettings(
                Duration.ofSeconds(1), Duration.ZERO, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static double metricValue(String text, String metricName) {
        String prefix = metricName + " ";
        for (String line : text.split("\\R")) {
            if (line.startsWith(prefix)) return Double.parseDouble(line.substring(prefix.length()));
        }
        throw new AssertionError("Metric not found: " + metricName);
    }

    private static NotificationJournal.NotificationOutboxDispatchResult result(int dispatched, int processed) {
        return new NotificationJournal.NotificationOutboxDispatchResult(dispatched, processed);
    }

    private static NotificationJournal.NotificationOutboxDispatchResult fencedResult(
            int dispatched, int processed, long waitNanos, long holdNanos) {
        return new NotificationJournal.NotificationOutboxDispatchResult(
                dispatched, processed, true, waitNanos, holdNanos);
    }

    private static NotificationJournal.NotificationOutboxDispatchResult phasedFencedResult(
            int dispatched,
            int processed,
            long holdNanos,
            long prepareNanos,
            long journalMutationNanos,
            long finalizeNanos) {
        return new NotificationJournal.NotificationOutboxDispatchResult(
                dispatched,
                processed,
                true,
                1_000_000L,
                holdNanos,
                true,
                prepareNanos,
                journalMutationNanos,
                finalizeNanos);
    }

    private static final class RecordingJournal implements NotificationJournal {
        private final Queue<NotificationJournal.NotificationOutboxDispatchResult> results = new ArrayDeque<>();
        private int dispatchCalls;
        private int statusCalls;
        private boolean failStatus;
        private NotificationJournal.NotificationOutboxStatus status =
                new NotificationJournal.NotificationOutboxStatus(0, 0, 0, null);

        private RecordingJournal(NotificationJournal.NotificationOutboxDispatchResult... results) {
            this.results.addAll(List.of(results));
        }

        @Override
        public NotificationJournal.NotificationOutboxDispatchResult dispatchPendingBatch(int limit) {
            dispatchCalls++;
            return results.isEmpty()
                    ? new NotificationJournal.NotificationOutboxDispatchResult(0, 0)
                    : results.remove();
        }

        @Override
        public NotificationJournal.NotificationOutboxStatus outboxStatus() {
            statusCalls++;
            if (failStatus) throw new IllegalStateException("synthetic status failure");
            return status;
        }

        @Override public long publish(NotificationEventDraft event) { return 0L; }
        @Override public List<NotificationEvent> readAfter(long sequence, int limit) { return List.of(); }
        @Override public long latestSequence() { return 0L; }
        @Override public int deleteOlderThan(long createdAtExclusive) { return 0; }
    }
}
