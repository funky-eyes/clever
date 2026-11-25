package icu.funkye.clever.mcpapps;

import java.util.Locale;

/** Persisted MCP Apps View/Host handshake state for one AppBridge security binding. */
public enum AppBridgeLifecycleState {
    CREATED,
    INITIALIZING,
    INITIALIZE_READY,
    INITIALIZED;

    public String storageValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static AppBridgeLifecycleState fromStorage(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("AppBridge lifecycle state is missing");
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeLifecycleState.java:22", invalid);
            throw new IllegalArgumentException("Unknown AppBridge lifecycle state: " + value, invalid);
        }
    }
}
