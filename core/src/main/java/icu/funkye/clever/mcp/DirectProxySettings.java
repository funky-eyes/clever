package icu.funkye.clever.mcp;

/** Direct Proxy is an explicit opt-in; persisted gateway_mode alone never enables execution. */
public record DirectProxySettings(boolean enabled, boolean tasksEnabled) {
    public DirectProxySettings(boolean enabled) {
        this(enabled, false);
    }

    public DirectProxySettings {
        if (tasksEnabled && !enabled) {
            throw new IllegalArgumentException(
                    "CLEVER_DIRECT_PROXY_TASKS_ENABLED requires CLEVER_DIRECT_PROXY_ENABLED=true");
        }
    }
    public static DirectProxySettings fromSystem() {
        return new DirectProxySettings(
                parseEnabled(System.getenv("CLEVER_DIRECT_PROXY_ENABLED")),
                parseTasksEnabled(System.getenv("CLEVER_DIRECT_PROXY_TASKS_ENABLED")));
    }

    static boolean parseTasksEnabled(String raw) {
        if (raw == null || raw.isBlank()) return false;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException("CLEVER_DIRECT_PROXY_TASKS_ENABLED must be true or false");
    }

    static boolean parseEnabled(String raw) {
        if (raw == null || raw.isBlank()) return false;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException("CLEVER_DIRECT_PROXY_ENABLED must be true or false");
    }
}
