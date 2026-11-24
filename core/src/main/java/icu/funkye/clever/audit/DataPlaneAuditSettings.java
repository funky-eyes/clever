package icu.funkye.clever.audit;

/** Runtime switch for best-effort asynchronous MCP data-plane audit writes. */
public record DataPlaneAuditSettings(boolean enabled) {
    public static DataPlaneAuditSettings fromSystem() {
        return new DataPlaneAuditSettings(parseBooleanSetting(
                "CLEVER_DATA_PLANE_AUDIT_ENABLED",
                icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_DATA_PLANE_AUDIT_ENABLED"),
                false));
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }
}
