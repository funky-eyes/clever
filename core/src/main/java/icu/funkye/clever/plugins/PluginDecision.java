package icu.funkye.clever.plugins;

import tools.jackson.databind.JsonNode;

/** Explicit plugin outcome. Denial is distinct from plugin failure so policy modes can treat them differently. */
public record PluginDecision(boolean allowed, JsonNode value, String reason, boolean rateLimited) {
    public PluginDecision(boolean allowed, JsonNode value, String reason) {
        this(allowed, value, reason, false);
    }

    public PluginDecision {
        value = value == null ? null : value.deepCopy();
        reason = reason == null ? "" : reason.trim();
    }

    public static PluginDecision allow(JsonNode value) {
        return new PluginDecision(true, value, "");
    }

    public static PluginDecision rateLimit(String reason) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("plugin denial reason is required");
        return new PluginDecision(false, null, reason, true);
    }

    public static PluginDecision deny(String reason) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("plugin denial reason is required");
        return new PluginDecision(false, null, reason);
    }
}
