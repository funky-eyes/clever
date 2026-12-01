package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Health checks are opt-in and share one version with routing. */
public record LlmHealthPolicy(int failureThreshold, int cooldownMs) {
    public static final LlmHealthPolicy DEFAULT = new LlmHealthPolicy(3, 30_000);
    private static final Set<String> FIELDS = Set.of("failure_threshold", "cooldown_ms");

    public LlmHealthPolicy {
        if (failureThreshold < 1 || failureThreshold > 10 || cooldownMs < 250 || cooldownMs > 300_000)
            throw new IllegalArgumentException("LLM health policy limits are out of range");
    }

    public static LlmHealthPolicy parse(JsonNode value, LlmHealthPolicy current) {
        if (value == null) return current;
        if (value.isNull()) return null;
        if (!value.isObject() || !FIELDS.containsAll(value.propertyNames()))
            throw new IllegalArgumentException("Invalid health_policy object");
        if (current == null) current = DEFAULT;
        return new LlmHealthPolicy(
                integer(value, "failure_threshold", current.failureThreshold()),
                integer(value, "cooldown_ms", current.cooldownMs()));
    }

    public static LlmHealthPolicy fromStorage(String value) {
        return value == null ? null : parse(OpenAiChatJson.JSON.readTree(value), null);
    }

    public ObjectNode toJson() {
        return OpenAiChatJson.JSON
                .createObjectNode()
                .put("failure_threshold", failureThreshold)
                .put("cooldown_ms", cooldownMs);
    }

    private static int integer(JsonNode object, String name, int fallback) {
        var value = object.get(name);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new IllegalArgumentException(name + " must be an integer");
        return value.intValue();
    }
}
