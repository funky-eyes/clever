package icu.funkye.clever.tasks;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Bounded, replica-safe cleanup of expired durable Task routing state. */
public final class TaskCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TaskCleanupService.class);

    private final TaskStore store;
    private final TaskCleanupSettings settings;
    private final LongSupplier clock;
    private final PlatformRuntimeMetrics metrics;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public TaskCleanupService(TaskStore store, TaskCleanupSettings settings) {
        this(store, settings, System::currentTimeMillis, PlatformRuntimeMetrics.disabled());
    }

    public TaskCleanupService(TaskStore store, TaskCleanupSettings settings, PlatformRuntimeMetrics metrics) {
        this(store, settings, System::currentTimeMillis, metrics);
    }

    TaskCleanupService(TaskStore store, TaskCleanupSettings settings, LongSupplier clock) {
        this(store, settings, clock, PlatformRuntimeMetrics.disabled());
    }

    TaskCleanupService(
            TaskStore store, TaskCleanupSettings settings, LongSupplier clock, PlatformRuntimeMetrics metrics) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task ->
                Thread.ofPlatform().daemon(true).name("clever-task-cleanup").unstarted(task));
    }

    public void start() {
        if (!started.compareAndSet(false, true)) return;
        long delay = settings.interval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delay, delay, TimeUnit.MILLISECONDS);
        LOG.info(
                "Task cleanup enabled: interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.interval(),
                settings.batchSize(),
                settings.maxBatchesPerRun());
    }

    int runOnce() throws Exception {
        long started = metrics.startTimer();
        long now = clock.getAsLong();
        int total = 0;
        try {
            for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
                int deleted = store.deleteExpired(now, settings.batchSize());
                if (deleted < 0 || deleted > settings.batchSize()) {
                    throw new IllegalStateException("Task store returned invalid cleanup count: " + deleted);
                }
                total += deleted;
                if (deleted < settings.batchSize()) break;
            }
            metrics.observeTaskCleanup(true, total, started);
            return total;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskCleanupService.java:73", failure);
            metrics.observeTaskCleanup(false, total, started);
            throw failure;
        }
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired Task bindings", deleted);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskCleanupService.java:85", e);
            LOG.warn("Task cleanup failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Task cleanup worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskCleanupService.java:99", e);
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for Task cleanup worker to stop");
        }
    }
}
