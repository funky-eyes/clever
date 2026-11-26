package icu.funkye.clever.mcpapps;

import java.time.Duration;

/** Environment-backed MCP Apps settings kept out of the core gateway configuration surface. */
public record McpAppsSettings(
        boolean enabled,
        Duration sessionTtl,
        Duration cleanupInterval,
        int cleanupBatchSize,
        int cleanupMaxBatchesPerRun) {

    private static final Duration MAX_SESSION_TTL = Duration.ofMinutes(30);

    public McpAppsSettings {
        if (sessionTtl == null
                || sessionTtl.isZero()
                || sessionTtl.isNegative()
                || sessionTtl.compareTo(MAX_SESSION_TTL) > 0) {
            throw new IllegalArgumentException("MCP Apps session TTL must be > 0 and <= 30 minutes");
        }
        if (cleanupInterval == null || cleanupInterval.isZero() || cleanupInterval.isNegative()) {
            throw new IllegalArgumentException("MCP Apps cleanup interval must be positive");
        }
        if (cleanupBatchSize <= 0 || cleanupBatchSize > 10_000) {
            throw new IllegalArgumentException("MCP Apps cleanup batch size must be between 1 and 10000");
        }
        if (cleanupMaxBatchesPerRun <= 0 || cleanupMaxBatchesPerRun > 100) {
            throw new IllegalArgumentException("MCP Apps cleanup max batches must be between 1 and 100");
        }
    }

    public static McpAppsSettings fromSystem() {
        return new McpAppsSettings(
                bool("CLEVER_MCP_APPS_ENABLED", false),
                Duration.ofSeconds(integer("CLEVER_MCP_APPS_SESSION_TTL_SECONDS", 900)),
                Duration.ofSeconds(integer("CLEVER_MCP_APPS_SESSION_CLEANUP_INTERVAL_SECONDS", 300)),
                integer("CLEVER_MCP_APPS_SESSION_CLEANUP_BATCH_SIZE", 1000),
                integer("CLEVER_MCP_APPS_SESSION_CLEANUP_MAX_BATCHES", 10));
    }

    private static boolean bool(String name, boolean fallback) {
        return parseBooleanSetting(name, icu.funkye.clever.config.RuntimeSettings.getenv(name), fallback);
    }

    static boolean parseBooleanSetting(String name, String value, boolean fallback) {
        if (value == null || value.isBlank()) return fallback;
        String normalized = value.trim();
        if ("true".equalsIgnoreCase(normalized)) return true;
        if ("false".equalsIgnoreCase(normalized)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static int integer(String name, int fallback) {
        String value = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/McpAppsSettings.java:59", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }
}
