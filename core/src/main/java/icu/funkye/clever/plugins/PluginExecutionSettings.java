package icu.funkye.clever.plugins;

import java.time.Duration;

public record PluginExecutionSettings(Duration timeout, int maxConcurrent) {
    public PluginExecutionSettings {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("plugin timeout must be > 0 and <= 30 seconds");
        }
        if (maxConcurrent <= 0 || maxConcurrent > 4096) {
            throw new IllegalArgumentException("plugin max concurrency must be between 1 and 4096");
        }
    }
    public PluginExecutionSettings(Duration timeout) { this(timeout, 64); }
    public static PluginExecutionSettings fromSystem() {
        String rawTimeout = System.getenv("CLEVER_PLUGIN_TIMEOUT_MS");
        long millis = rawTimeout == null || rawTimeout.isBlank() ? 5000L : Long.parseLong(rawTimeout.trim());
        String rawConcurrent = System.getenv("CLEVER_PLUGIN_MAX_CONCURRENT");
        int maxConcurrent = rawConcurrent == null || rawConcurrent.isBlank() ? 64 : Integer.parseInt(rawConcurrent.trim());
        return new PluginExecutionSettings(Duration.ofMillis(millis), maxConcurrent);
    }
}
