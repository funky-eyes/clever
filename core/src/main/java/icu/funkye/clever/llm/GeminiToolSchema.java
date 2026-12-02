package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

final class GeminiToolSchema {
    private static final int MAX_DEPTH = 24;
    private static final Set<String> LEGACY_FIELDS = Set.of(
            "type",
            "title",
            "description",
            "properties",
            "required",
            "items",
            "enum",
            "format",
            "anyOf",
            "minItems",
            "maxItems",
            "minLength",
            "maxLength",
            "minimum",
            "maximum",
            "pattern",
            "default",
            "additionalProperties");
    private static final Set<String> UNSUPPORTED_REFERENCES =
            Set.of("$id", "$schema", "$anchor", "$dynamicAnchor", "$dynamicRef", "$recursiveRef");
    private static final Set<String> TYPES =
            Set.of("object", "array", "number", "integer", "string", "boolean", "null");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,18}");

    private GeminiToolSchema() {}

    static ObjectNode legacy(JsonNode source, int depth) {
        if (depth > MAX_DEPTH || !source.isObject() || !LEGACY_FIELDS.containsAll(source.propertyNames()))
            throw invalid();
        var result = JSON.createObjectNode();
        for (var property : source.properties()) {
            var value = property.getValue();
            switch (property.getKey()) {
                case "type" -> {
                    String type = value.stringValue("").toLowerCase(Locale.ROOT);
                    if (!TYPES.contains(type)) throw invalid();
                    result.put("type", type);
                }
                case "properties" -> {
                    if (!value.isObject()) throw invalid();
                    var properties = result.putObject("properties");
                    for (var child : value.properties())
                        properties.set(child.getKey(), legacy(child.getValue(), depth + 1));
                }
                case "items" -> result.set("items", legacy(value, depth + 1));
                case "additionalProperties" ->
                    result.set("additionalProperties", value.isBoolean() ? value : legacy(value, depth + 1));
                case "anyOf" -> {
                    if (!value.isArray() || value.isEmpty()) throw invalid();
                    var variants = result.putArray("anyOf");
                    for (var child : value) variants.add(legacy(child, depth + 1));
                }
                case "minItems", "maxItems", "minLength", "maxLength" -> {
                    if (OpenAiChatJson.whole(value)) result.set(property.getKey(), value);
                    else if (value.isTextual()
                            && DECIMAL.matcher(value.stringValue(null)).matches())
                        result.put(property.getKey(), Long.parseLong(value.stringValue(null)));
                    else throw invalid();
                }
                default -> {
                    bounded(value, depth + 1);
                    result.set(property.getKey(), value);
                }
            }
        }
        if (depth == 0 && !"object".equals(result.path("type").stringValue(null))) throw invalid();
        return result;
    }

    static void validate(JsonNode schema) {
        if (!schema.isObject()
                || (schema.has("type") && !"object".equals(schema.path("type").stringValue(null)))) throw invalid();
        bounded(schema, 0);
    }

    private static void bounded(JsonNode node, int depth) {
        if (depth > MAX_DEPTH) throw invalid();
        if (node.isObject()) {
            for (var property : node.properties()) {
                if (UNSUPPORTED_REFERENCES.contains(property.getKey())) throw invalid();
                if ("$ref".equals(property.getKey())
                        && !property.getValue().stringValue("").startsWith("#/")) throw invalid();
                bounded(property.getValue(), depth + 1);
            }
        } else if (node.isArray()) {
            for (var item : node) bounded(item, depth + 1);
        }
    }

    private static Failure invalid() {
        return Failure.invalid("tools", "Unsupported Gemini function parameter schema.");
    }
}
