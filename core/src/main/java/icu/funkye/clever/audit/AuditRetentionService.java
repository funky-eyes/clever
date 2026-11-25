package icu.funkye.clever.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Bounded background deletion of audit records older than an explicitly configured retention window. */
public final class AuditRetentionService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AuditRetentionService.class);

    private final AuditTrailStore store;
    private final AuditRetentionSettings settings;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public AuditRetentionService(AuditTrailStore store, AuditRetentionSettings settings) {
        this(store, settings, System::currentTimeMillis);
    }

    AuditRetentionService(AuditTrailStore store, AuditRetentionSettings settings, LongSupplier clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = settings.enabled()
                ? Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                        .daemon(true)
                        .name("clever-audit-retention")
                        .unstarted(task))
                : null;
    }

    public void start() {
        if (!settings.enabled() || !started.compareAndSet(false, true)) return;
        long delayMillis = settings.interval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
        LOG.info(
                "Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}, requiredArchiveDestination={}",
                settings.retention(),
                settings.interval(),
                settings.batchSize(),
                settings.maxBatchesPerRun(),
                settings.requiredArchiveDestination() == null ? "none" : settings.requiredArchiveDestination());
    }

    int runOnce() throws Exception {
        if (!settings.enabled()) return 0;
        long now = clock.getAsLong();
        long retentionMillis = settings.retention().toMillis();
        long cutoff = now <= retentionMillis ? 0L : now - retentionMillis;
        int total = 0;
        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int deleted = settings.requiredArchiveDestination() == null
                    ? store.deleteOlderThan(cutoff, settings.batchSize())
                    : store.deleteArchivedOlderThan(
                            cutoff, settings.requiredArchiveDestination(), settings.batchSize());
            if (deleted < 0 || deleted > settings.batchSize()) {
                throw new IllegalStateException("Audit store returned an invalid retention delete count: " + deleted);
            }
            total += deleted;
            if (deleted < settings.batchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired audit records", deleted);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java:76", e);
            LOG.warn("Audit retention cleanup failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Audit retention worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java:91", e);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for the audit retention worker to stop");
        }
    }
}
