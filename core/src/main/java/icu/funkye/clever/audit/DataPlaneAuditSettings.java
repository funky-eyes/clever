package icu.funkye.clever.audit;

/** Runtime switch for synchronous durable MCP data-plane audit writes. */
public record DataPlaneAuditSettings(boolean enabled) {
    public static DataPlaneAuditSettings fromSystem() {
        String value = System.getenv("CLEVER_DATA_PLANE_AUDIT_ENABLED");
        return new DataPlaneAuditSettings(value != null && !value.isBlank()
                && Boolean.parseBoolean(value.trim()));
    }
}
