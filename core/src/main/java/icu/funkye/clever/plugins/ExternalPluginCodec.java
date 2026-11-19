package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Strict ContextForge-compatible PluginResult decoder. */
final class ExternalPluginCodec {
    private ExternalPluginCodec() {}

    static PluginDecision decode(JsonNode mcpResult, PluginHook hook, JsonNode unchanged) {
        JsonNode modified = validatedModifiedPayload(mcpResult);
        JsonNode body = mcpResult.get("structuredContent");
        boolean proceed = body.get("continue_processing").booleanValue();
        JsonNode violation = body.get("violation");
        if (!proceed) {
            if (modified != null)
                throw new IllegalArgumentException("blocked external plugin result cannot include modified_payload");
            String reason = violation != null && violation.isObject() ? text(violation, "reason") : null;
            if (reason == null || reason.isBlank()) reason = "Blocked by external plugin";
            return PluginDecision.deny(reason);
        }
        if (violation != null && !violation.isNull())
            throw new IllegalArgumentException("continuing external plugin result cannot include violation");
        if (modified == null) return PluginDecision.allow(unchanged);

        return switch (hook) {
            case TOOL_PRE_INVOKE, PROMPT_PRE_FETCH -> objectField(modified, "args", hook.wireName());
            case TOOL_POST_INVOKE, PROMPT_POST_FETCH -> objectField(modified, "result", hook.wireName());
            case RESOURCE_POST_FETCH -> objectField(modified, "content", hook.wireName());
            case RESOURCE_PRE_FETCH -> resourcePre(modified);
            case AGENT_PRE_INVOKE -> agentPre(modified);
            case AGENT_POST_INVOKE -> PluginDecision.allow(unchanged);
            case HTTP_PRE_REQUEST -> objectField(modified, "headers", hook.wireName());
            case HTTP_POST_REQUEST -> objectField(modified, "response_headers", hook.wireName());
            default ->
                throw new IllegalArgumentException("unsupported external plugin hook result: " + hook.wireName());
        };
    }

    static String payloadText(JsonNode mcpResult, String field) {
        JsonNode modified = modifiedPayload(mcpResult);
        return modified != null && modified.isObject() ? text(modified, field) : null;
    }

    private static PluginDecision agentPre(JsonNode modified) {
        JsonNode parameters = modified.get("parameters");
        JsonNode headers = modified.get("headers");
        if (parameters == null || !parameters.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.parameters must be an object");
        }
        if (headers == null || !headers.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.headers must be an object");
        }
        com.fasterxml.jackson.databind.node.ObjectNode out =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        out.set("parameters", parameters.deepCopy());
        out.set("headers", headers.deepCopy());
        return PluginDecision.allow(out);
    }

    private static PluginDecision resourcePre(JsonNode modified) {
        JsonNode uri = modified.get("uri");
        JsonNode metadata = modified.get("metadata");
        if (uri == null || !uri.isTextual() || uri.asText().isBlank()) {
            throw new IllegalArgumentException("external plugin modified_payload.uri must be non-blank text");
        }
        if (metadata == null || !metadata.isObject()) {
            throw new IllegalArgumentException("external plugin modified_payload.metadata must be an object");
        }
        return PluginDecision.allow(modified.deepCopy());
    }

    private static PluginDecision objectField(JsonNode modified, String field, String hook) {
        JsonNode value = modified.get(field);
        if (value == null || !value.isObject()) {
            throw new IllegalArgumentException(
                    "external plugin " + hook + " modified_payload." + field + " must be an object");
        }
        return PluginDecision.allow(value.deepCopy());
    }

    private static JsonNode validatedModifiedPayload(JsonNode mcpResult) {
        if (mcpResult == null || !mcpResult.isObject())
            throw new IllegalArgumentException("external plugin MCP result must be an object");
        if (!"complete".equals(mcpResult.path("resultType").asText())) {
            throw new IllegalArgumentException("external plugin must return a complete MCP result");
        }
        JsonNode body = mcpResult.get("structuredContent");
        if (body == null || !body.isObject())
            throw new IllegalArgumentException("external plugin structuredContent must be an object");
        JsonNode continueNode = body.get("continue_processing");
        if (continueNode == null || !continueNode.isBoolean())
            throw new IllegalArgumentException("external plugin continue_processing must be boolean");
        JsonNode modified = body.get("modified_payload");
        if (modified == null || modified.isNull()) return null;
        if (!modified.isObject())
            throw new IllegalArgumentException("external plugin modified_payload must be an object");
        return modified;
    }

    private static JsonNode modifiedPayload(JsonNode mcpResult) {
        JsonNode body = mcpResult == null ? null : mcpResult.get("structuredContent");
        JsonNode modified = body == null ? null : body.get("modified_payload");
        return modified != null && !modified.isNull() ? modified : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
