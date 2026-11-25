package icu.funkye.clever.snapshot;

import icu.funkye.clever.config.RuntimeSettings;

import java.time.Duration;
import java.util.Map;

/** Startup settings for the experimental shadow snapshot, which does not serve requests. */
public record ShadowSnapshotSettings(boolean enabled, Duration maxStaleness, Duration refreshInterval) {
    public static final String ENABLED = "CLEVER_SNAPSHOT_SHADOW_ENABLED";
    public static final String MAX_STALENESS = "CLEVER_SNAPSHOT_MAX_STALENESS_MS";

    public static ShadowSnapshotSettings fromSystem() {
        return from(RuntimeSettings.getenv());
    }

    public static ShadowSnapshotSettings from(Map<String, String> values) {
        String rawEnabled = values.get(ENABLED);
        boolean enabled = false;
        if (rawEnabled != null) {
            if ("true".equalsIgnoreCase(rawEnabled)) enabled = true;
            else if (!"false".equalsIgnoreCase(rawEnabled)) {
                throw new IllegalArgumentException(ENABLED + " must be true or false");
            }
        }
        String rawAge = values.get(MAX_STALENESS);
        long millis = 5_000;
        if (rawAge != null) {
            if (!rawAge.matches("[0-9]+"))
                throw new IllegalArgumentException(MAX_STALENESS + " must be positive milliseconds");
            try {
                millis = Long.parseLong(rawAge);
            } catch (NumberFormatException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/snapshot/ShadowSnapshotSettings.java:33", e);
                throw new IllegalArgumentException(MAX_STALENESS + " must be positive milliseconds");
            }
        }
        if (millis < 2 || millis > Long.MAX_VALUE / 1_000_000L) {
            throw new IllegalArgumentException(
                    MAX_STALENESS + " must be at least 2 milliseconds and within nanosecond range");
        }
        Duration max = Duration.ofMillis(millis);
        return new ShadowSnapshotSettings(enabled, max, Duration.ofNanos(max.toNanos() / 4));
    }
}
