package icu.funkye.clever.plugins;

import java.time.Duration;

public record PluginExecutionSettings(Duration timeout, Duration stageTimeout, int maxConcurrent) {
    public PluginExecutionSettings {
        validateDuration(timeout, "plugin timeout", Duration.ofSeconds(30));
        validateDuration(stageTimeout, "plugin stage timeout", Duration.ofSeconds(60));
        if (maxConcurrent <= 0 || maxConcurrent > 4096) {
            throw new IllegalArgumentException("plugin max concurrency must be between 1 and 4096");
        }
    }

    /** Backward-compatible constructor: the whole hook stage is bounded by the prior per-plugin timeout. */
    public PluginExecutionSettings(Duration timeout, int maxConcurrent) {
        this(timeout, timeout, maxConcurrent);
    }

    public PluginExecutionSettings(Duration timeout) {
        this(timeout, timeout, 64);
    }

    public static PluginExecutionSettings fromSystem() {
        String rawTimeout = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_PLUGIN_TIMEOUT_MS");
        long millis = rawTimeout == null || rawTimeout.isBlank() ? 5000L : Long.parseLong(rawTimeout.trim());
        String rawStage = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_PLUGIN_STAGE_TIMEOUT_MS");
        long stageMillis = rawStage == null || rawStage.isBlank() ? millis : Long.parseLong(rawStage.trim());
        String rawConcurrent = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_PLUGIN_MAX_CONCURRENT");
        int maxConcurrent =
                rawConcurrent == null || rawConcurrent.isBlank() ? 64 : Integer.parseInt(rawConcurrent.trim());
        return new PluginExecutionSettings(Duration.ofMillis(millis), Duration.ofMillis(stageMillis), maxConcurrent);
    }

    private static void validateDuration(Duration value, String name, Duration maximum) {
        if (value == null || value.isZero() || value.isNegative() || value.compareTo(maximum) > 0) {
            throw new IllegalArgumentException(name + " must be > 0 and <= " + maximum.toSeconds() + " seconds");
        }
    }
}
