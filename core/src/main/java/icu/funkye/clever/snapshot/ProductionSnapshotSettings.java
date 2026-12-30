package icu.funkye.clever.snapshot;

import icu.funkye.clever.config.RuntimeSettings;

import java.time.Duration;
import java.util.Map;

/** Production MCP snapshot policy; freshness uses the same bound as the shadow snapshot. */
public record ProductionSnapshotSettings(
        boolean enabled,
        boolean explicit,
        Duration maxStaleness,
        Duration refreshInterval,
        Duration outageMaxAge,
        Delegation delegation) {
    /** Authority for human API tokens on verified MCP routes. Other data planes choose independently. */
    public enum Delegation {
        MEMORY,
        DATABASE
    }

    public static final String AUTHORIZATION_MODE = "CLEVER_MCP_AUTHORIZATION_MODE";
    public static final String ENABLED = "CLEVER_SNAPSHOT_ENABLED";

    /** Keep the original constructor available to deployments choosing the established live check. */
    public ProductionSnapshotSettings(
            boolean enabled, boolean explicit, Duration maxStaleness, Duration refreshInterval, Duration outageMaxAge) {
        this(enabled, explicit, maxStaleness, refreshInterval, outageMaxAge, Delegation.DATABASE);
    }

    public ProductionSnapshotSettings {
        java.util.Objects.requireNonNull(delegation);
        if (!enabled && delegation == Delegation.MEMORY) {
            throw new IllegalArgumentException(AUTHORIZATION_MODE + "=memory requires " + ENABLED + "=true");
        }
    }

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
        var delegation =
                switch (values.getOrDefault(AUTHORIZATION_MODE, enabled ? "memory" : "database")) {
                    case "memory" -> Delegation.MEMORY;
                    case "database" -> Delegation.DATABASE;
                    default -> throw new IllegalArgumentException(AUTHORIZATION_MODE + " must be memory or database");
                };
        var timing = ShadowSnapshotSettings.from(values);
        return new ProductionSnapshotSettings(
                enabled,
                raw != null || "memory".equals(values.get(AUTHORIZATION_MODE)),
                timing.maxStaleness(),
                timing.refreshInterval(),
                timing.outageMaxAge(),
                delegation);
    }
}
