package icu.funkye.clever.snapshot;

import icu.funkye.clever.config.RuntimeSettings;

import java.time.Duration;
import java.util.Map;

/** Production MCP snapshot policy; freshness uses the same bound as the shadow snapshot. */
public record ProductionSnapshotSettings(
        boolean enabled, boolean explicit, Duration maxStaleness, Duration refreshInterval, Duration outageMaxAge) {
    public static final String ENABLED = "CLEVER_SNAPSHOT_ENABLED";

    public static ProductionSnapshotSettings fromSystem() {
        return from(RuntimeSettings.getenv());
    }

    public static ProductionSnapshotSettings from(Map<String, String> values) {
        String raw = values.get(ENABLED);
        boolean enabled = true;
        if (raw != null) {
            if ("true".equalsIgnoreCase(raw)) enabled = true;
            else if ("false".equalsIgnoreCase(raw)) enabled = false;
            else throw new IllegalArgumentException(ENABLED + " must be true or false");
        }
        var timing = ShadowSnapshotSettings.from(values);
        return new ProductionSnapshotSettings(
                enabled, raw != null, timing.maxStaleness(), timing.refreshInterval(), timing.outageMaxAge());
    }
}
