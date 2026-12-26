package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** Converts the validated, size-limited Chat response format without modifying a possible fallback request. */
final class LlmStructuredOutput {
    private static final Set<String> CONVERSE = Set.of(
            "amazon.nova-pro-v1:0",
            "qwen.qwen3-next-80b-a3b",
            "mistral.mistral-large-3-675b-instruct",
            "anthropic.claude-sonnet-4-5-20250929-v1:0",
            "anthropic.claude-3-5-sonnet-20240620-v1:0");

    private LlmStructuredOutput() {}

    static boolean translated(String wire, String model, ObjectNode body) {
        var type = body.path("response_format").path("type");
        if (VertexLlm.ADAPTER.equals(wire))
            return VertexLlm.supportsModel(LlmRegistry.Capability.CHAT, model)
                    && !VertexLlm.claudeModel(model)
                    && (textEquals(type, "json_schema") || textEquals(type, "json_object"));
        return "bedrock".equals(wire) && textEquals(type, "json_schema") && converseModel(model);
    }

    private static boolean converseModel(String model) {
        if (model == null) return false;
        String base = BedrockLlm.profileModel(model);
        return base != null && CONVERSE.contains(base);
    }

    static void gemini(JsonNode format, ObjectNode config) {
        if (format == null || textEquals(format.path("type"), "text")) return;
        config.put("responseMimeType", "application/json");
        if (textEquals(format.path("type"), "json_object")) return;
        if (!textEquals(format.path("type"), "json_schema")) throw unsupported();
        config.set("responseJsonSchema", schema(format));
    }

    // Only buffered Chat schemas for the selected Claude IDs use InvokeModel. All streams use Converse.
    static boolean bufferedClaude(ObjectNode body, String model) {
        return !body.path("stream").asBoolean(false)
                && textEquals(body.path("response_format").path("type"), "json_schema")
                && converseModel(model)
                && model.contains("anthropic.claude-");
    }

    static ObjectNode messages(ObjectNode body, String model) {
        var result = AnthropicChat.request(body, model, false);
        result.remove(java.util.List.of("model", "stream"));
        result.put("anthropic_version", "bedrock-2023-05-31");
        result.putObject("output_config")
                .putObject("format")
                .put("type", "json_schema")
                .set("schema", claudeSchema(body.get("response_format")));
        return result;
    }

    private static ObjectNode claudeSchema(JsonNode format) {
        var value = schema(format).deepCopy();
        seal(value, 0);
        return value;
    }

    static void converse(JsonNode format, String model, ObjectNode result) {
        if (format == null || textEquals(format.path("type"), "text")) return;
        if (!textEquals(format.path("type"), "json_schema") || !converseModel(model)) throw unsupported();
        var options = format.get("json_schema");
        var value = model.contains("anthropic.claude-") ? claudeSchema(format) : schema(format);
        var definition = result.putObject("outputConfig")
                .putObject("textFormat")
                .put("type", "json_schema")
                .putObject("structure")
                .putObject("jsonSchema");
        definition.set("name", options.get("name"));
        if (options.has("description")) definition.set("description", options.get("description"));
        definition.put("schema", JSON.writeValueAsString(value));
    }

    private static ObjectNode schema(JsonNode format) {
        var options = format.path("json_schema");
        if (!options.path("name").isTextual() || !(options.path("schema") instanceof ObjectNode value))
            throw unsupported();
        return value;
    }

    // Claude requires closed objects, but an optional field must remain optional. Walk schema positions only.
    private static void seal(JsonNode node, int depth) {
        if (depth > 64 || !(node instanceof ObjectNode schema)) throw unsupported();
        var type = schema.path("type");
        var additional = schema.get("additionalProperties");
        if (additional != null && (!additional.isBoolean() || additional.booleanValue())) throw unsupported();
        if (textEquals(type, "object") || schema.has("properties") || objectUnion(type)) {
            schema.put("additionalProperties", false);
        }
        for (var field : schema.properties()) {
            var value = field.getValue();
            switch (field.getKey()) {
                case "properties", "$defs", "definitions" -> {
                    if (!value.isObject()) throw unsupported();
                    for (var nested : value) seal(nested, depth + 1);
                }
                case "anyOf" -> {
                    if (!value.isArray()) throw unsupported();
                    for (var nested : value) seal(nested, depth + 1);
                }
                case "items" -> seal(value, depth + 1);
                case "type",
                        "title",
                        "description",
                        "enum",
                        "const",
                        "required",
                        "additionalProperties",
                        "$ref",
                        "$schema" -> {}
                default -> throw unsupported();
            }
        }
    }

    private static boolean objectUnion(JsonNode type) {
        if (type.isArray()) for (var branch : type) if (textEquals(branch, "object")) return true;
        return false;
    }

    private static OpenAiApi.Failure unsupported() {
        return OpenAiApi.Failure.invalid("response_format", "Unsupported structured output for this model.");
    }
}
