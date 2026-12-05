package icu.funkye.clever.audit;

/** Runtime switch for best-effort asynchronous MCP data-plane audit writes. */
public record DataPlaneAuditSettings(boolean enabled, int queueCapacity, int maxRetries, int retryIntervalMillis) {
    public DataPlaneAuditSettings {
        if (queueCapacity <= 0) throw new IllegalArgumentException("audit queue capacity must be positive");
        if (maxRetries < 0) throw new IllegalArgumentException("audit retries must be nonnegative");
        if (retryIntervalMillis <= 0) throw new IllegalArgumentException("audit retry interval must be positive");
    }

    public DataPlaneAuditSettings(boolean enabled) {
        this(enabled, 10_000, 3, 1_000);
    }

    public static DataPlaneAuditSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static DataPlaneAuditSettings from(java.util.Map<String, String> settings) {
        return new DataPlaneAuditSettings(
                parseBooleanSetting(
                        "CLEVER_DATA_PLANE_AUDIT_ENABLED", settings.get("CLEVER_DATA_PLANE_AUDIT_ENABLED"), false),
                integer(settings, "CLEVER_DATA_PLANE_AUDIT_QUEUE_CAPACITY", 10_000),
                integer(settings, "CLEVER_DATA_PLANE_AUDIT_MAX_RETRIES", 3),
                integer(settings, "CLEVER_DATA_PLANE_AUDIT_RETRY_INTERVAL_MS", 1_000));
    }

    private static int integer(java.util.Map<String, String> settings, String name, int fallback) {
        String value = settings.get(name);
        if (value == null || value.isBlank()) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer", invalid);
        }
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }
}
