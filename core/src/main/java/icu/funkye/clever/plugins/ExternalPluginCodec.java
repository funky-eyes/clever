package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Strict ContextForge-compatible PluginResult decoder. */
final class ExternalPluginCodec {
    private ExternalPluginCodec() {}

    static PluginDecision decode(JsonNode mcpResult, PluginHook hook, JsonNode unchanged) {
        if (mcpResult == null || !mcpResult.isObject()) throw new IllegalArgumentException("external plugin MCP result must be an object");
        if (!"complete".equals(mcpResult.path("resultType").asText())) {
            throw new IllegalArgumentException("external plugin must return a complete MCP result");
        }
        JsonNode body = mcpResult.get("structuredContent");
        if (body == null || !body.isObject()) throw new IllegalArgumentException("external plugin structuredContent must be an object");
        JsonNode continueNode = body.get("continue_processing");
        if (continueNode == null || !continueNode.isBoolean()) throw new IllegalArgumentException("external plugin continue_processing must be boolean");
        boolean proceed = continueNode.booleanValue();
        JsonNode modified = body.get("modified_payload");
        JsonNode violation = body.get("violation");
        if (!proceed) {
            if (modified != null && !modified.isNull()) throw new IllegalArgumentException("blocked external plugin result cannot include modified_payload");
            String reason = violation != null && violation.isObject() ? text(violation, "reason") : null;
            if (reason == null || reason.isBlank()) reason = "Blocked by external plugin";
            return PluginDecision.deny(reason);
        }
        if (violation != null && !violation.isNull()) throw new IllegalArgumentException("continuing external plugin result cannot include violation");
        if (modified == null || modified.isNull()) return PluginDecision.allow(unchanged);
        if (!modified.isObject()) throw new IllegalArgumentException("external plugin modified_payload must be an object");
        String field = hook == PluginHook.TOOL_PRE_INVOKE ? "args" : "result";
        JsonNode value = modified.get(field);
        if (value == null || !value.isObject()) throw new IllegalArgumentException("external plugin modified_payload." + field + " must be an object");
        String returnedName = text(modified, "name");
        if (returnedName != null && !returnedName.isBlank()) {
            // Tool identity is immutable; caller validates the exact expected name before decoding.
        }
        return PluginDecision.allow(value);
    }

    static String payloadName(JsonNode mcpResult) {
        JsonNode body = mcpResult == null ? null : mcpResult.get("structuredContent");
        JsonNode modified = body == null ? null : body.get("modified_payload");
        return modified != null && modified.isObject() ? text(modified, "name") : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value=node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
