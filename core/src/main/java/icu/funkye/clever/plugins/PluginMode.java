package icu.funkye.clever.plugins;

import java.util.Locale;

public enum PluginMode {
    ENFORCE("enforce"),
    ENFORCE_IGNORE_ERROR("enforce_ignore_error"),
    PERMISSIVE("permissive"),
    DISABLED("disabled");

    private final String wireName;

    PluginMode(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static PluginMode parse(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (PluginMode mode : values()) if (mode.wireName.equals(normalized)) return mode;
        throw new IllegalArgumentException("unknown plugin mode: " + value);
    }
}
