package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Bounded provider-owned request options applied after protocol normalization. */
public record LlmProviderParameters(
        Map<String, String> renames,
        Map<String, BigDecimal> defaults,
        BigDecimal temperatureMin,
        BigDecimal temperatureMax) {
    private static final Set<String> TOKEN_LIMITS = Set.of("max_tokens", "max_completion_tokens", "max_output_tokens");
    private static final Set<String> FIELDS = Set.of("param_renames", "param_constraints", "default_body_fields");
    private static final Set<String> CONSTRAINTS = Set.of("temperature_min", "temperature_max");
    private static final Set<String> CHAT_DEFAULTS =
            Set.of("temperature", "top_p", "frequency_penalty", "presence_penalty");
    private static final Set<String> RESPONSES_DEFAULTS = Set.of("temperature", "top_p");
    private static final Set<String> MESSAGES_DEFAULTS = Set.of("temperature", "top_p", "top_k");
    private static final BigDecimal TWO = BigDecimal.valueOf(2);
    private static final BigDecimal MAX_INT = BigDecimal.valueOf(Integer.MAX_VALUE);
    public static final LlmProviderParameters NONE = new LlmProviderParameters(Map.of(), Map.of(), null, null);

    public LlmProviderParameters {
        renames = Map.copyOf(renames);
        defaults = Map.copyOf(defaults);
        var destinations = new HashSet<String>();
        for (var entry : renames.entrySet()) {
            var source = entry.getKey();
            var destination = entry.getValue();
            if (!TOKEN_LIMITS.contains(source)
                    || !TOKEN_LIMITS.contains(destination)
                    || !source.equals(destination)
                            && (renames.containsKey(destination) || !destinations.add(destination))) throw invalid();
        }
        defaults.forEach(LlmProviderParameters::validateDefault);
        if (temperatureMin != null) range(temperatureMin, BigDecimal.ZERO, TWO);
        if (temperatureMax != null) range(temperatureMax, BigDecimal.ZERO, TWO);
        if (temperatureMin != null && temperatureMax != null && temperatureMin.compareTo(temperatureMax) > 0)
            throw invalid();
    }

    private static void validateDefault(String name, BigDecimal value) {
        switch (name) {
            case "temperature" -> range(value, BigDecimal.ZERO, TWO);
            case "top_p" -> range(value, BigDecimal.ZERO, BigDecimal.ONE);
            case "frequency_penalty", "presence_penalty" -> range(value, TWO.negate(), TWO);
            case "top_k" -> {
                range(value, BigDecimal.ZERO, MAX_INT);
                if (value.stripTrailingZeros().scale() > 0) throw invalid();
            }
            default -> throw invalid();
        }
    }

    private static void range(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.precision() > 32
                || Math.abs((long) value.scale()) > 32
                || value.compareTo(min) < 0
                || value.compareTo(max) > 0) throw invalid();
    }

    public void requireAdapter(String adapter) {
        if (equals(NONE)) return;
        if ("anthropic".equals(adapter)) {
            if (!MESSAGES_DEFAULTS.containsAll(defaults.keySet())) throw invalid();
            if (temperatureMin != null) range(temperatureMin, BigDecimal.ZERO, BigDecimal.ONE);
            if (temperatureMax != null) range(temperatureMax, BigDecimal.ZERO, BigDecimal.ONE);
            if (defaults.containsKey("temperature"))
                range(defaults.get("temperature"), BigDecimal.ZERO, BigDecimal.ONE);
        } else if (!LlmRegistry.openAiChatWire(adapter) || !CHAT_DEFAULTS.containsAll(defaults.keySet())) {
            throw invalid();
        }
    }

    static LlmProviderParameters read(JsonNode body) {
        if (body == null || !body.isObject() || !FIELDS.containsAll(body.propertyNames())) throw invalid();
        var renameSpec = object(body, "param_renames", TOKEN_LIMITS);
        var renames = new LinkedHashMap<String, String>();
        renameSpec.properties().forEach(entry -> {
            if (!entry.getValue().isTextual()) throw invalid();
            renames.put(entry.getKey(), entry.getValue().textValue());
        });
        var defaultSpec = body.path("default_body_fields");
        if (body.has("default_body_fields") && (!defaultSpec.isObject() || defaultSpec.size() > 5)) throw invalid();
        var defaults = new LinkedHashMap<String, BigDecimal>();
        defaultSpec.properties().forEach(entry -> defaults.put(entry.getKey(), number(entry.getValue())));
        var constraints = object(body, "param_constraints", CONSTRAINTS);
        var min = constraints.has("temperature_min") ? number(constraints.get("temperature_min")) : null;
        var max = constraints.has("temperature_max") ? number(constraints.get("temperature_max")) : null;
        return new LlmProviderParameters(renames, defaults, min, max);
    }

    private static JsonNode object(JsonNode body, String field, Set<String> keys) {
        var node = body.path(field);
        if (body.has(field) && (!node.isObject() || !keys.containsAll(node.propertyNames()))) throw invalid();
        return node;
    }

    private static BigDecimal number(JsonNode value) {
        if (!value.isNumber()) throw invalid();
        return value.decimalValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid provider request parameters");
    }

    public static LlmProviderParameters fromStorage(String value) {
        return value == null ? NONE : read(OpenAiChatJson.requestObject(value.getBytes(StandardCharsets.UTF_8)));
    }

    public String toStorage() {
        return equals(NONE) ? null : toJson().toString();
    }

    ObjectNode toJson() {
        var result = JSON.createObjectNode();
        if (!renames.isEmpty()) renames.forEach(result.putObject("param_renames")::put);
        if (!defaults.isEmpty()) defaults.forEach(result.putObject("default_body_fields")::put);
        if (temperatureMin != null || temperatureMax != null) {
            var constraints = result.putObject("param_constraints");
            if (temperatureMin != null) constraints.put("temperature_min", temperatureMin);
            if (temperatureMax != null) constraints.put("temperature_max", temperatureMax);
        }
        return result;
    }

    ObjectNode chat(ObjectNode outbound, boolean anthropic) {
        return apply(outbound, anthropic ? MESSAGES_DEFAULTS : CHAT_DEFAULTS);
    }

    ObjectNode responses(ObjectNode outbound) {
        return apply(outbound, RESPONSES_DEFAULTS);
    }

    ObjectNode messages(ObjectNode outbound) {
        return apply(outbound, MESSAGES_DEFAULTS);
    }

    private ObjectNode apply(ObjectNode outbound, Set<String> allowedDefaults) {
        renames.forEach((source, destination) -> {
            if (!source.equals(destination) && outbound.has(source)) outbound.set(destination, outbound.remove(source));
        });
        var temperature = outbound.path("temperature");
        if ((temperatureMin != null || temperatureMax != null) && temperature.isNumber()) {
            var original = temperature.decimalValue();
            if (temperatureMax != null && original.compareTo(temperatureMax) > 0)
                outbound.put("temperature", temperatureMax);
            else if (temperatureMin != null && original.compareTo(temperatureMin) < 0)
                outbound.put("temperature", temperatureMin);
        }
        defaults.forEach((key, value) -> {
            if (allowedDefaults.contains(key) && !outbound.has(key)) {
                if ("top_k".equals(key)) outbound.put(key, value.intValueExact());
                else outbound.put(key, value);
            }
        });
        return outbound;
    }
}
