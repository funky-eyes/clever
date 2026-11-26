package icu.funkye.clever.subscriptions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Bounded background retention for the durable notification journal.
 *
 * <p>Retention is based on the journal publication clock, not the original business-event timestamp. Multiple
 * replicas may run this worker concurrently; deleting the same immutable journal row is idempotent.</p>
 */
public final class NotificationJournalRetentionService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationJournalRetentionService.class);
    private static final int DEFAULT_BATCH_SIZE = 512;
    private static final int DEFAULT_MAX_BATCHES_PER_RUN = 8;

    private final NotificationJournal journal;
    private final Duration retention;
    private final Duration interval;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public NotificationJournalRetentionService(NotificationJournal journal, Duration retention) {
        this(
                journal,
                retention,
                defaultInterval(retention),
                DEFAULT_BATCH_SIZE,
                DEFAULT_MAX_BATCHES_PER_RUN,
                System::currentTimeMillis);
    }

    NotificationJournalRetentionService(
            NotificationJournal journal,
            Duration retention,
            Duration interval,
            int batchSize,
            int maxBatchesPerRun,
            LongSupplier clock) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.retention = requirePositive(retention, "retention");
        this.interval = requirePositive(interval, "interval");
        if (batchSize <= 0 || batchSize > 10_000) {
            throw new IllegalArgumentException("journal retention batch size must be in [1,10000]");
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 1_000) {
            throw new IllegalArgumentException("journal retention max batches per run must be in [1,1000]");
        }
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-notification-retention")
                .unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long delayNanos = toNanosSaturated(interval);
        scheduler.scheduleWithFixedDelay(this::runSafely, 0L, delayNanos, TimeUnit.NANOSECONDS);
        LOG.info(
                "Notification journal retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}",
                retention,
                interval,
                batchSize,
                maxBatchesPerRun);
    }

    int runOnce() throws Exception {
        long now = clock.getAsLong();
        // Journal publication timestamps are stored in epoch milliseconds. Round a positive fractional-millisecond
        // retention window up, never down, so precision loss cannot make an event eligible for deletion early.
        long retentionMillis = toMillisCeilSaturated(retention);
        long cutoff = now <= retentionMillis ? 0L : now - retentionMillis;
        int total = 0;
        for (int batch = 0; batch < maxBatchesPerRun; batch++) {
            int deleted = journal.deleteOlderThan(cutoff, batchSize);
            if (deleted < 0 || deleted > batchSize) {
                throw new IllegalStateException(
                        "Notification journal returned invalid retention delete count: " + deleted);
            }
            total += deleted;
            if (deleted < batchSize) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.debug("Deleted {} expired notification journal rows", deleted);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationJournalRetentionService.java:104",
                    e);
            LOG.warn("Notification journal retention failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Notification journal retention worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationJournalRetentionService.java:119",
                    e);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for notification journal retention worker to stop");
        }
    }

    private static Duration defaultInterval(Duration retention) {
        if (retention == null) return null;
        Duration ceiling = Duration.ofSeconds(60);
        return retention.compareTo(ceiling) <= 0 ? retention : ceiling;
    }

    private static long toNanosSaturated(Duration value) {
        long seconds = value.getSeconds();
        int nanos = value.getNano();
        long maxSeconds = Long.MAX_VALUE / 1_000_000_000L;
        if (seconds > maxSeconds) return Long.MAX_VALUE;
        long base = seconds * 1_000_000_000L;
        return nanos > Long.MAX_VALUE - base ? Long.MAX_VALUE : base + nanos;
    }

    private static long toMillisCeilSaturated(Duration value) {
        long seconds = value.getSeconds();
        int nanos = value.getNano();
        long maxSeconds = Long.MAX_VALUE / 1_000L;
        if (seconds > maxSeconds) return Long.MAX_VALUE;
        long base = seconds * 1_000L;
        long fractionalMillis = nanos / 1_000_000L;
        if (nanos % 1_000_000 != 0) fractionalMillis++;
        return fractionalMillis > Long.MAX_VALUE - base ? Long.MAX_VALUE : base + fractionalMillis;
    }

    private static Duration requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
