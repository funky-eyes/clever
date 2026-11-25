package icu.funkye.clever.tasks;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Environment-backed bounds for deleting expired durable Task routing state. */
public record TaskCleanupSettings(Duration interval, int batchSize, int maxBatchesPerRun) {

    private static final Duration MIN_INTERVAL = Duration.ofSeconds(1);
    private static final Duration MAX_INTERVAL = Duration.ofDays(1);

    public TaskCleanupSettings {
        Objects.requireNonNull(interval, "interval");
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("Task cleanup interval must be between 1s and 24h");
        }
        if (batchSize <= 0 || batchSize > 10_000) {
            throw new IllegalArgumentException("Task cleanup batch size must be between 1 and 10000");
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Task cleanup max batches must be between 1 and 100");
        }
    }

    public static TaskCleanupSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static TaskCleanupSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        return new TaskCleanupSettings(
                Duration.ofSeconds(integer(env, "CLEVER_TASK_CLEANUP_INTERVAL_SECONDS", 300)),
                integer(env, "CLEVER_TASK_CLEANUP_BATCH_SIZE", 1000),
                integer(env, "CLEVER_TASK_CLEANUP_MAX_BATCHES", 10));
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String raw = env.get(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskCleanupSettings.java:43", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }
}
