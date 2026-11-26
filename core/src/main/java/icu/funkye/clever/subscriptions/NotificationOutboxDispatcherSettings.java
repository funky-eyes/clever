package icu.funkye.clever.subscriptions;

import java.time.Duration;

/** Bounded scheduling policy for durable notification outbox promotion. */
public record NotificationOutboxDispatcherSettings(
        Duration interval, Duration statusSampleInterval, int batchSize, int maxBatchesPerRun) {

    public NotificationOutboxDispatcherSettings(Duration interval, int batchSize, int maxBatchesPerRun) {
        this(interval, Duration.ofSeconds(10), batchSize, maxBatchesPerRun);
    }

    public NotificationOutboxDispatcherSettings {
        if (interval == null || interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("notification outbox dispatch interval must be positive");
        }
        if (statusSampleInterval == null || statusSampleInterval.isNegative() || statusSampleInterval.isZero()) {
            throw new IllegalArgumentException("notification outbox status sample interval must be positive");
        }
        if (batchSize <= 0 || batchSize > 10_000) {
            throw new IllegalArgumentException("notification outbox dispatch batch size must be in [1,10000]");
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 1_000) {
            throw new IllegalArgumentException("notification outbox max batches per run must be in [1,1000]");
        }
    }

    public static NotificationOutboxDispatcherSettings fromSystem() {
        return new NotificationOutboxDispatcherSettings(
                Duration.ofMillis(intValue("CLEVER_NOTIFICATION_OUTBOX_DISPATCH_INTERVAL_MS", 1_000)),
                Duration.ofMillis(intValue("CLEVER_NOTIFICATION_OUTBOX_STATUS_INTERVAL_MS", 10_000)),
                intValue("CLEVER_NOTIFICATION_OUTBOX_BATCH_SIZE", 256),
                intValue("CLEVER_NOTIFICATION_OUTBOX_MAX_BATCHES_PER_RUN", 8));
    }

    private static int intValue(String key, int fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/subscriptions/NotificationOutboxDispatcherSettings.java:41",
                    e);
            throw new IllegalArgumentException(key + " must be an integer", e);
        }
    }
}
