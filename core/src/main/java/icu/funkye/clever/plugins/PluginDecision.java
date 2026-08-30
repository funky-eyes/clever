package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Explicit plugin outcome. Denial is distinct from plugin failure so policy modes can treat them differently. */
public record PluginDecision(boolean allowed, JsonNode value, String reason) {
    public PluginDecision {
        value = value == null ? null : value.deepCopy();
        reason = reason == null ? "" : reason.trim();
    }

    public static PluginDecision allow(JsonNode value) { return new PluginDecision(true, value, ""); }
    public static PluginDecision deny(String reason) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("plugin denial reason is required");
        return new PluginDecision(false, null, reason);
    }
}
