package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Health checks are opt-in and share one version with routing. */
public record LlmHealthPolicy(int failureThreshold, int cooldownMs, Background background) {
    public static final LlmHealthPolicy DEFAULT = new LlmHealthPolicy(3, 30_000);
    private static final Set<String> FIELDS = Set.of("failure_threshold", "cooldown_ms", "background_check");

    public LlmHealthPolicy(int failureThreshold, int cooldownMs) {
        this(failureThreshold, cooldownMs, null);
    }

    public record Background(int intervalSeconds, int timeoutSeconds) {
        private static final Set<String> FIELDS = Set.of("interval_seconds", "timeout_seconds");

        public Background {
            if (intervalSeconds < 5
                    || intervalSeconds > 3600
                    || timeoutSeconds < 1
                    || timeoutSeconds > 10
                    || timeoutSeconds > intervalSeconds)
                throw new IllegalArgumentException("Background health interval or timeout is out of range");
        }

        private static Background parse(JsonNode value, Background current) {
            if (value == null) return current;
            if (value.isNull()) return null;
            if (!value.isObject() || !FIELDS.containsAll(value.propertyNames()))
                throw new IllegalArgumentException("Invalid background_check object");
            int interval = integer(value, "interval_seconds", current == null ? 60 : current.intervalSeconds());
            int timeout = integer(value, "timeout_seconds", current == null ? 3 : current.timeoutSeconds());
            return new Background(interval, timeout);
        }

        private ObjectNode toJson() {
            return OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("interval_seconds", intervalSeconds)
                    .put("timeout_seconds", timeoutSeconds);
        }
    }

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
                integer(value, "cooldown_ms", current.cooldownMs()),
                Background.parse(value.get("background_check"), current.background()));
    }

    public static LlmHealthPolicy fromStorage(String value) {
        return value == null ? null : parse(OpenAiChatJson.JSON.readTree(value), null);
    }

    public ObjectNode toJson() {
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("failure_threshold", failureThreshold)
                .put("cooldown_ms", cooldownMs);
        if (background != null) result.set("background_check", background.toJson());
        return result;
    }

    private static int integer(JsonNode object, String name, int fallback) {
        var value = object.get(name);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new IllegalArgumentException(name + " must be an integer");
        return value.intValue();
    }
}
