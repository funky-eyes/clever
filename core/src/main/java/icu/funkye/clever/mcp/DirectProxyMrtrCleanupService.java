package icu.funkye.clever.mcp;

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
 * Bounded, replica-safe cleanup of expired encrypted Direct Proxy continuations.
 * The worker exists only when the separately opted-in MRTR runtime is enabled.
 * Cleanup is best effort and does not change per-request expiration or CAS fences.
 */
public final class DirectProxyMrtrCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DirectProxyMrtrCleanupService.class);
    private static final Duration INTERVAL = Duration.ofSeconds(60);
    private static final int BATCH_SIZE = 128;
    private static final int MAX_BATCHES = 4;

    private final DirectProxyMrtrStore store;
    private final LongSupplier clock;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean started = new AtomicBoolean();

    public DirectProxyMrtrCleanupService(DirectProxyMrtrStore store) {
        this(store, System::currentTimeMillis);
    }

    DirectProxyMrtrCleanupService(DirectProxyMrtrStore store, LongSupplier clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
        executor = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-direct-mrtr-cleanup")
                .unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long interval = INTERVAL.toMillis();
        executor.scheduleWithFixedDelay(this::sweepSafely, interval, interval, TimeUnit.MILLISECONDS);
        LOG.info(
                "Encrypted Direct Proxy MRTR cleanup enabled: interval={}, batchSize={}, maxBatches={}",
                INTERVAL,
                BATCH_SIZE,
                MAX_BATCHES);
    }

    int runOnce() throws Exception {
        int total = 0;
        long now = clock.getAsLong();
        for (int i = 0; i < MAX_BATCHES; i++) {
            int deleted = store.deleteExpired(now, BATCH_SIZE);
            if (deleted < 0 || deleted > BATCH_SIZE) {
                throw new IllegalStateException("MRTR store returned invalid cleanup count");
            }
            total = Math.addExact(total, deleted);
            if (deleted < BATCH_SIZE) break;
        }
        return total;
    }

    private void sweepSafely() {
        try {
            int removed = runOnce();
            if (removed != 0) LOG.info("Removed {} expired encrypted MRTR continuations", removed);
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMrtrCleanupService.java:72", failure);
            LOG.warn("Encrypted MRTR cleanup failed; next scheduled run will retry", failure);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Encrypted MRTR cleanup worker did not stop within five seconds");
            }
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMrtrCleanupService.java:86", interrupted);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while stopping encrypted MRTR cleanup worker");
        }
    }
}
