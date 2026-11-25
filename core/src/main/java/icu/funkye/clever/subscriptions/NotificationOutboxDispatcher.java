package icu.funkye.clever.subscriptions;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Replica-safe background promotion of transactional notification outbox rows into the ordered journal.
 *
 * <p>The JDBC journal owns cross-replica exclusion through its database publish fence. This worker is deliberately
 * bounded per run so a large backlog cannot monopolize one process or hold the publish fence indefinitely.</p>
 */
public final class NotificationOutboxDispatcher implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationOutboxDispatcher.class);

    private final NotificationJournal journal;
    private final NotificationOutboxDispatcherSettings settings;
    private final PlatformRuntimeMetrics metrics;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicLong lastStatusSampleNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastRunCompletedNanos = new AtomicLong();

    public NotificationOutboxDispatcher(NotificationJournal journal, NotificationOutboxDispatcherSettings settings) {
        this(journal, settings, PlatformRuntimeMetrics.disabled());
    }

    public NotificationOutboxDispatcher(
            NotificationJournal journal,
            NotificationOutboxDispatcherSettings settings,
            PlatformRuntimeMetrics metrics) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        double intervalSeconds =
                settings.interval().getSeconds() + settings.interval().getNano() / 1_000_000_000.0d;
        this.metrics.notificationOutboxDispatchSettings(
                settings.batchSize(), settings.maxBatchesPerRun(), intervalSeconds);
        double statusSampleIntervalSeconds = settings.statusSampleInterval().getSeconds()
                + settings.statusSampleInterval().getNano() / 1_000_000_000.0d;
        this.metrics.notificationOutboxStatusSampleInterval(statusSampleIntervalSeconds);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-notification-outbox")
                .unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long delayNanos = settings.interval().toNanos();
        scheduler.scheduleWithFixedDelay(this::runSafely, 0L, delayNanos, TimeUnit.NANOSECONDS);
        LOG.info(
                "Notification outbox dispatcher enabled: interval={}, statusSampleInterval={}, batchSize={}, maxBatchesPerRun={}",
                settings.interval(),
                settings.statusSampleInterval(),
                settings.batchSize(),
                settings.maxBatchesPerRun());
    }

    int runOnce() throws Exception {
        int total = 0;
        int processedTotal = 0;
        try {
            for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
                long startedNanos = metrics.startTimer();
                NotificationJournal.NotificationOutboxDispatchResult result;
                try {
                    result = journal.dispatchPendingBatch(settings.batchSize());
                } catch (Exception e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java:76",
                            e);
                    metrics.observeNotificationOutboxDispatchFailure(startedNanos);
                    throw e;
                }
                if (result.processed() > settings.batchSize()) {
                    metrics.observeNotificationOutboxDispatchFailure(startedNanos);
                    throw new IllegalStateException(
                            "Notification journal returned invalid processed count: " + result.processed());
                }
                metrics.observeNotificationOutboxDispatch(
                        result.dispatched(),
                        result.processed(),
                        startedNanos,
                        result.publishFenceAcquired(),
                        result.publishFenceWaitNanos(),
                        result.publishFenceHoldNanos());
                if (result.publishFenceAcquired()) {
                    metrics.observeNotificationOutboxPublishFence(
                            result.dispatched(),
                            result.processed(),
                            settings.batchSize(),
                            result.publishFenceWaitNanos(),
                            result.publishFenceHoldNanos());
                    if (result.publishFencePhaseTimingsAvailable()) {
                        metrics.observeNotificationOutboxPublishFencePhases(
                                result.publishFencePrepareNanos(),
                                result.publishFenceJournalMutationNanos(),
                                result.publishFenceFinalizeNanos());
                    }
                }
                total += result.dispatched();
                processedTotal += result.processed();
                if (result.processed() < settings.batchSize()) {
                    metrics.notificationOutboxDispatchRunCompleted(false);
                    return total;
                }
            }
            metrics.notificationOutboxDispatchRunCompleted(true);
            metrics.notificationOutboxDispatchBudgetExhausted(total, processedTotal);
            return total;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java:119", e);
            metrics.notificationOutboxDispatchRunFailed();
            throw e;
        }
    }

    void runSafely() {
        long runStartedNanos = System.nanoTime();
        long previousRunCompletedNanos = lastRunCompletedNanos.get();
        if (previousRunCompletedNanos > 0L) {
            metrics.observeNotificationOutboxDispatchScheduleLag(
                    Math.max(0L, runStartedNanos - previousRunCompletedNanos),
                    settings.interval().toNanos());
        }
        try {
            int dispatched = runOnce();
            metrics.notificationOutboxDispatched(dispatched);
            if (dispatched > 0) {
                LOG.debug("Dispatched {} notification outbox events", dispatched);
            }
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java:141", e);
            metrics.notificationOutboxDispatchFailed();
            // Outbox rows are durable. Any failed transaction remains pending for the next scheduled attempt.
            LOG.warn("Notification outbox dispatch failed; the next scheduled run will retry", e);
        } finally {
            sampleStatusBestEffort();
            long measuredRunCompletedNanos = System.nanoTime();
            metrics.observeNotificationOutboxDispatchRunDuration(
                    Math.max(0L, measuredRunCompletedNanos - runStartedNanos));
            // Start the fixed-delay cadence boundary after timing bookkeeping so the next schedule-lag sample does
            // not attribute metrics overhead to executor/JVM scheduling.
            lastRunCompletedNanos.set(System.nanoTime());
        }
    }

    private void sampleStatusBestEffort() {
        long nowNanos = System.nanoTime();
        long previousSampleNanos = lastStatusSampleNanos.get();
        if (previousSampleNanos != Long.MIN_VALUE) {
            long elapsedNanos = nowNanos - previousSampleNanos;
            if (elapsedNanos >= 0L
                    && java.time.Duration.ofNanos(elapsedNanos).compareTo(settings.statusSampleInterval()) < 0) {
                return;
            }
        }
        // Gate best-effort status attempts on a monotonic clock. Wall-clock adjustments must not suppress sampling
        // or cause an early retry; wall time is reserved for the status snapshot's observation timestamp.
        if (!lastStatusSampleNanos.compareAndSet(previousSampleNanos, nowNanos)) return;

        long sampleStartedNanos = metrics.startTimer();
        try {
            NotificationJournal.NotificationOutboxStatus status = journal.outboxStatus();
            long completedAt = System.currentTimeMillis();
            // JDBC journals return the exact wall-clock used to classify ready/deferred rows. Compatibility journals
            // without an observation timestamp fall back to successful query completion.
            long observedAt = status.observedAt() == null ? completedAt : status.observedAt();
            metrics.notificationOutboxStatus(
                    status.pending(),
                    status.deferred(),
                    status.maxDispatchAttempts(),
                    status.oldestCreatedAt(),
                    status.oldestReadySince(),
                    observedAt);
            metrics.observeNotificationOutboxStatusSample("success", sampleStartedNanos);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java:187", e);
            metrics.observeNotificationOutboxStatusSample("failure", sampleStartedNanos);
            metrics.notificationOutboxStatusSampleFailed();
            // Keep the last good gauges and preserve the sampling cadence so a failing DB is not hammered by every
            // dispatch tick. Freshness metrics make the retained gauges explicitly detectable as stale.
            LOG.debug("Notification outbox status sampling failed", e);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Notification outbox dispatcher did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcher.java:205", e);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for notification outbox dispatcher to stop");
        }
    }
}
