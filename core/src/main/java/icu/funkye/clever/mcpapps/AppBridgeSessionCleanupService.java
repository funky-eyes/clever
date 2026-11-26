package icu.funkye.clever.mcpapps;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Bounded, replica-safe cleanup of expired immutable AppBridge session rows. */
public final class AppBridgeSessionCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AppBridgeSessionCleanupService.class);

    private final AppBridgeSessionStore store;
    private final McpAppsSettings settings;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public AppBridgeSessionCleanupService(AppBridgeSessionStore store, McpAppsSettings settings) {
        this(store, settings, System::currentTimeMillis);
    }

    AppBridgeSessionCleanupService(AppBridgeSessionStore store, McpAppsSettings settings, LongSupplier clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = settings.enabled()
                ? Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                        .daemon(true)
                        .name("clever-mcp-apps-cleanup")
                        .unstarted(task))
                : null;
    }

    public void start() {
        if (!settings.enabled() || !started.compareAndSet(false, true)) return;
        long delay = settings.cleanupInterval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delay, delay, TimeUnit.MILLISECONDS);
        LOG.info(
                "MCP Apps session cleanup enabled: ttl={}, interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.sessionTtl(),
                settings.cleanupInterval(),
                settings.cleanupBatchSize(),
                settings.cleanupMaxBatchesPerRun());
    }

    int runOnce() throws Exception {
        if (!settings.enabled()) return 0;
        long now = clock.getAsLong();
        int total = 0;
        for (int batch = 0; batch < settings.cleanupMaxBatchesPerRun(); batch++) {
            int deleted = store.deleteExpired(now, settings.cleanupBatchSize());
            if (deleted < 0 || deleted > settings.cleanupBatchSize()) {
                throw new IllegalStateException("AppBridge store returned invalid cleanup count: " + deleted);
            }
            total += deleted;
            if (deleted < settings.cleanupBatchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired MCP Apps AppBridge sessions", deleted);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionCleanupService.java:70", e);
            LOG.warn("MCP Apps session cleanup failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("MCP Apps cleanup worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionCleanupService.java:85", e);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for the MCP Apps cleanup worker to stop");
        }
    }
}
