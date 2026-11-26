package icu.funkye.clever.audit;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Explicit, bounded retention policy for durable compliance audit records. */
public record AuditRetentionSettings(
        boolean enabled,
        Duration retention,
        Duration interval,
        int batchSize,
        int maxBatchesPerRun,
        String requiredArchiveDestination) {

    private static final Duration MAX_RETENTION = Duration.ofDays(3650);
    private static final Duration MIN_INTERVAL = Duration.ofSeconds(1);
    private static final Duration MAX_INTERVAL = Duration.ofDays(1);

    public AuditRetentionSettings(
            boolean enabled, Duration retention, Duration interval, int batchSize, int maxBatchesPerRun) {
        this(enabled, retention, interval, batchSize, maxBatchesPerRun, null);
    }

    public AuditRetentionSettings {
        Objects.requireNonNull(retention, "retention");
        Objects.requireNonNull(interval, "interval");
        if (enabled) {
            if (retention.isZero() || retention.isNegative() || retention.compareTo(MAX_RETENTION) > 0) {
                throw new IllegalArgumentException("Audit retention must be between 1ms and 3650d when enabled");
            }
        } else if (!retention.isZero()) {
            throw new IllegalArgumentException("Disabled audit retention must use a zero retention period");
        }
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("Audit retention interval must be between 1s and 24h");
        }
        if (batchSize <= 0 || batchSize > 5000) {
            throw new IllegalArgumentException("Audit retention batch size must be between 1 and 5000");
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Audit retention max batches must be between 1 and 100");
        }
        if (requiredArchiveDestination != null) {
            requiredArchiveDestination = AuditArchiveReceipt.normalizeDestination(requiredArchiveDestination);
        }
    }

    public static AuditRetentionSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static AuditRetentionSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        String retentionDays = nonBlank(env.get("CLEVER_AUDIT_RETENTION_DAYS"));
        if (retentionDays == null) return disabled();
        int days = integer(retentionDays, "CLEVER_AUDIT_RETENTION_DAYS");
        if (days <= 0 || days > 3650) {
            throw new IllegalArgumentException("CLEVER_AUDIT_RETENTION_DAYS must be between 1 and 3650");
        }
        int intervalSeconds = integer(env, "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", 300);
        int batchSize = integer(env, "CLEVER_AUDIT_RETENTION_BATCH_SIZE", 500);
        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);
        String requiredArchiveDestination = nonBlank(env.get("CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION"));
        return new AuditRetentionSettings(
                true,
                Duration.ofDays(days),
                Duration.ofSeconds(intervalSeconds),
                batchSize,
                maxBatches,
                requiredArchiveDestination);
    }

    public static AuditRetentionSettings disabled() {
        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20, null);
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String value = nonBlank(env.get(name));
        return value == null ? fallback : integer(value, name);
    }

    private static int integer(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java:86", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
