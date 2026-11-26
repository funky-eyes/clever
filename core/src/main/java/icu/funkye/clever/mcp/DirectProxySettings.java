package icu.funkye.clever.mcp;

/**
 * Direct Proxy features are explicitly disabled unless opted in.
 * MRTR never becomes active merely because its JDBC migration exists.
 */
public record DirectProxySettings(boolean enabled, boolean tasksEnabled, boolean mrtrEnabled) {
    public DirectProxySettings(boolean enabled) {
        this(enabled, false, false);
    }

    public DirectProxySettings(boolean enabled, boolean tasksEnabled) {
        this(enabled, tasksEnabled, false);
    }

    public DirectProxySettings {
        if (tasksEnabled && !enabled) {
            throw new IllegalArgumentException(
                    "CLEVER_DIRECT_PROXY_TASKS_ENABLED requires CLEVER_DIRECT_PROXY_ENABLED=true");
        }
        if (mrtrEnabled && !enabled) {
            throw new IllegalArgumentException(
                    "CLEVER_DIRECT_PROXY_MRTR_ENABLED requires CLEVER_DIRECT_PROXY_ENABLED=true");
        }
    }

    public static DirectProxySettings fromSystem() {
        return new DirectProxySettings(
                parseEnabled(icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_DIRECT_PROXY_ENABLED")),
                parseTasksEnabled(icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_DIRECT_PROXY_TASKS_ENABLED")),
                parseMrtrEnabled(icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_DIRECT_PROXY_MRTR_ENABLED")));
    }

    static boolean parseMrtrEnabled(String raw) {
        if (raw == null || raw.isBlank()) return false;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException("CLEVER_DIRECT_PROXY_MRTR_ENABLED must be true or false");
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
