package icu.funkye.clever.snapshot;

import icu.funkye.clever.config.RuntimeSettings;

import java.time.Duration;
import java.util.Map;

/** Startup settings for the experimental shadow snapshot, which does not serve requests. */
public record ShadowSnapshotSettings(
        boolean enabled, Duration maxStaleness, Duration refreshInterval, Duration outageMaxAge) {
    public static final String ENABLED = "CLEVER_SNAPSHOT_SHADOW_ENABLED";
    public static final String MAX_STALENESS = "CLEVER_SNAPSHOT_MAX_STALENESS_MS";
    public static final String REFRESH_INTERVAL = "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS";
    public static final String OUTAGE_MAX_AGE = "CLEVER_SNAPSHOT_OUTAGE_MAX_AGE_MS";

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
        Duration max = rawAge == null ? BoundedSnapshot.DEFAULT_MAX_STALENESS : milliseconds(rawAge, MAX_STALENESS, 2);
        String rawRefresh = values.get(REFRESH_INTERVAL);
        Duration refresh = rawRefresh == null ? defaultInterval(max) : milliseconds(rawRefresh, REFRESH_INTERVAL, 1);
        if (refresh.compareTo(max) > 0) {
            throw new IllegalArgumentException(REFRESH_INTERVAL + " must not exceed " + MAX_STALENESS);
        }
        String rawOutage = values.get(OUTAGE_MAX_AGE);
        Duration outage =
                rawOutage == null ? BoundedSnapshot.DEFAULT_OUTAGE_MAX_AGE : milliseconds(rawOutage, OUTAGE_MAX_AGE, 0);
        return new ShadowSnapshotSettings(enabled, max, refresh, outage);
    }

    private static Duration defaultInterval(Duration max) {
        // Preserve the existing cadence for explicit sub-five-second freshness policies.
        return max.compareTo(BoundedSnapshot.DEFAULT_MAX_STALENESS) < 0
                ? max.dividedBy(4)
                : BoundedSnapshot.DEFAULT_MAX_STALENESS;
    }

    private static Duration milliseconds(String raw, String setting, long minimum) {
        if (!raw.matches("[0-9]+")) throw new IllegalArgumentException(setting + " must be an integer in milliseconds");
        long millis;
        try {
            millis = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(setting + " must be within nanosecond range");
        }
        if (millis < minimum || millis > Long.MAX_VALUE / 1_000_000L) {
            throw new IllegalArgumentException(
                    setting + " must be at least " + minimum + " milliseconds and within nanosecond range");
        }
        return Duration.ofMillis(millis);
    }
}
