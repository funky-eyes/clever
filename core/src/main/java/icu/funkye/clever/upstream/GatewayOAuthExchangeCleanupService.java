package icu.funkye.clever.upstream;

import icu.funkye.clever.oauth.GatewayOAuthStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Best-effort maintenance outside request threads; distributed lease fences remain in the store. */
public final class GatewayOAuthExchangeCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayOAuthExchangeCleanupService.class);
    private static final Duration INTERVAL = Duration.ofSeconds(60);

    private final GatewayOAuthStore store;
    private final LongSupplier epochSeconds;
    private final Duration interval;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public GatewayOAuthExchangeCleanupService(GatewayOAuthStore store) {
        this(store, () -> Instant.now().getEpochSecond(), INTERVAL);
    }

    GatewayOAuthExchangeCleanupService(GatewayOAuthStore store, LongSupplier epochSeconds, Duration interval) {
        this.store = store;
        this.epochSeconds = Objects.requireNonNull(epochSeconds, "epochSeconds");
        this.interval = Objects.requireNonNull(interval, "interval");
        if (interval.isNegative() || interval.isZero() || interval.toMillis() == 0) {
            throw new IllegalArgumentException("cleanup interval must be at least one millisecond");
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-oauth-exchange-cleanup")
                .unstarted(task));
    }

    public void start() {
        if (store == null || !started.compareAndSet(false, true)) return;
        long delay = interval.toMillis();
        scheduler.scheduleWithFixedDelay(this::sweepSafely, delay, delay, TimeUnit.MILLISECONDS);
    }

    private void sweepSafely() {
        try {
            if (store.available() && store.supportsTokenExchangeCache()) {
                store.deleteExpiredExchangeTokens(epochSeconds.getAsLong());
            }
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthExchangeCleanupService.java:55",
                    ignored);
            // Do not log credentials or database details; the next scheduled run retries.
            LOG.warn("OAuth exchange cache cleanup failed; the next scheduled run will retry");
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("OAuth exchange cleanup worker did not stop within 5 seconds");
            }
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthExchangeCleanupService.java:71",
                    interrupted);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while stopping OAuth exchange cleanup worker");
        }
    }
}
