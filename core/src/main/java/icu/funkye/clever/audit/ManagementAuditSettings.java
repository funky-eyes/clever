package icu.funkye.clever.audit;

/** Optional management read events; mutation auditing is independent of this switch. */
public record ManagementAuditSettings(boolean readsEnabled) {
    public static ManagementAuditSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static ManagementAuditSettings from(java.util.Map<String, String> settings) {
        return new ManagementAuditSettings(DataPlaneAuditSettings.parseBooleanSetting(
                "CLEVER_MANAGEMENT_AUDIT_READS_ENABLED", settings.get("CLEVER_MANAGEMENT_AUDIT_READS_ENABLED"), false));
    }
}
