package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Health checks are opt-in and share one version with routing. */
public record LlmHealthPolicy(int failureThreshold, int cooldownMs, Background background, Cooldown cooldown) {
    public static final LlmHealthPolicy DEFAULT = new LlmHealthPolicy(3, 30_000);
    private static final Set<String> FIELDS = Set.of("failure_threshold", "cooldown_ms", "background_check");
    private static final int MAX_STATUSES = 16;

    public LlmHealthPolicy(int failureThreshold, int cooldownMs) {
        this(failureThreshold, cooldownMs, null);
    }

    public LlmHealthPolicy(int failureThreshold, int cooldownMs, Background background) {
        this(failureThreshold, cooldownMs, background, Cooldown.DEFAULT);
    }

    /** Failure triggers apply only to observed requests. A zero hint limit keeps fixed cooldowns. */
    public record Cooldown(
            List<Integer> triggerStatuses, boolean triggerOnTimeout, boolean triggerOnTransport, int maxRetryAfterMs) {
        private static final Cooldown DEFAULT = new Cooldown(null, true, true, 0);
        private static final Set<String> FIELDS =
                Set.of("trigger_statuses", "trigger_on_timeout", "trigger_on_transport", "max_retry_after_ms");

        public Cooldown {
            if (maxRetryAfterMs != 0 && (maxRetryAfterMs < 250 || maxRetryAfterMs > 600_000))
                throw new IllegalArgumentException("Health max_retry_after_ms must be zero or between 250 and 600000");
            if (triggerStatuses != null) {
                triggerStatuses = List.copyOf(triggerStatuses);
                if (triggerStatuses.size() > MAX_STATUSES
                        || new HashSet<>(triggerStatuses).size() != triggerStatuses.size()
                        || !triggerStatuses.stream().allMatch(Cooldown::supported))
                    throw new IllegalArgumentException(
                            "Expected up to 16 distinct cooldown statuses from 401, 408, 409, 425, 429 and 5xx");
            }
        }

        private static boolean supported(int status) {
            return switch (status) {
                case 401, 408, 409, 425, 429 -> true;
                default -> status >= 500 && status <= 599;
            };
        }

        boolean counts(int status) {
            if (triggerStatuses != null) return triggerStatuses.contains(status);
            return status == 408 || status == 429 || status >= 500 && status <= 599;
        }

        private static Cooldown parse(JsonNode object, Cooldown current) {
            return new Cooldown(
                    statuses(object.get("trigger_statuses"), current.triggerStatuses, null),
                    flag(object, "trigger_on_timeout", current.triggerOnTimeout),
                    flag(object, "trigger_on_transport", current.triggerOnTransport),
                    integer(object, "max_retry_after_ms", current.maxRetryAfterMs));
        }

        private static boolean flag(JsonNode object, String name, boolean fallback) {
            var value = object.get(name);
            if (value == null) return fallback;
            if (!value.isBoolean()) throw new IllegalArgumentException(name + " must be a boolean");
            return value.booleanValue();
        }

        private ObjectNode options() {
            var json = OpenAiChatJson.JSON.createObjectNode();
            if (triggerStatuses != null) triggerStatuses.forEach(json.putArray("trigger_statuses")::add);
            if (!triggerOnTimeout) json.put("trigger_on_timeout", false);
            if (!triggerOnTransport) json.put("trigger_on_transport", false);
            if (maxRetryAfterMs > 0) json.put("max_retry_after_ms", maxRetryAfterMs);
            return json;
        }
    }

    private static List<Integer> statuses(JsonNode node, List<Integer> current, List<Integer> reset) {
        if (node == null) return current;
        if (node.isNull()) return reset;
        if (!node.isArray() || node.size() > MAX_STATUSES)
            throw new IllegalArgumentException("Expected an array of up to 16 health statuses");
        var result = new ArrayList<Integer>(node.size());
        for (var item : node) {
            if (!item.isIntegralNumber() || !item.canConvertToInt())
                throw new IllegalArgumentException("Expected integer health statuses");
            result.add(item.intValue());
        }
        return result;
    }

    public record Background(
            int intervalSeconds,
            int timeoutSeconds,
            String prompt,
            int maxTokens,
            List<Integer> ignoreStatuses,
            Integer staleAfterSeconds) {
        private static final Set<String> FIELDS = Set.of(
                "interval_seconds",
                "timeout_seconds",
                "prompt",
                "max_tokens",
                "ignore_statuses",
                "stale_after_seconds");
        // Prompts are visible to routing readers. Only public probes may be stored or sent.
        private static final String DEFAULT_PROMPT = "Respond with OK.";
        private static final Set<String> PROMPTS = Set.of(DEFAULT_PROMPT, "Respond with OK", "ping");
        private static final List<Integer> DEFAULT_IGNORED = List.of(408, 429);
        private static final Background DEFAULT = new Background(60, 3);

        public Background(int intervalSeconds, int timeoutSeconds) {
            this(intervalSeconds, timeoutSeconds, DEFAULT_PROMPT, 8, DEFAULT_IGNORED, null);
        }

        public Background {
            if (intervalSeconds < 5
                    || intervalSeconds > 3600
                    || timeoutSeconds < 1
                    || timeoutSeconds > 10
                    || timeoutSeconds > intervalSeconds)
                throw new IllegalArgumentException("Background health interval or timeout is out of range");
            if (prompt == null || !PROMPTS.contains(prompt))
                throw new IllegalArgumentException("Expected a public background check prompt");
            if (maxTokens < 1 || maxTokens > 32)
                throw new IllegalArgumentException("Background max_tokens must be between 1 and 32");
            if (staleAfterSeconds != null && (staleAfterSeconds < 1 || staleAfterSeconds > 10_800))
                throw new IllegalArgumentException("Background stale_after_seconds must be between 1 and 10800");
            ignoreStatuses = List.copyOf(ignoreStatuses);
            if (ignoreStatuses.size() > MAX_STATUSES
                    || new HashSet<>(ignoreStatuses).size() != ignoreStatuses.size()
                    || ignoreStatuses.stream().anyMatch(s -> s < 300 || s > 599)) throw invalidStatuses();
        }

        public long staleAfterMillis() {
            return 1_000L * (staleAfterSeconds == null ? 3 * intervalSeconds : staleAfterSeconds);
        }

        private static IllegalArgumentException invalidStatuses() {
            return new IllegalArgumentException(
                    "Expected up to 16 distinct background ignore_statuses between 300 and 599");
        }

        private static Background parse(JsonNode value, Background current) {
            if (value == null) return current;
            if (value.isNull()) return null;
            if (!value.isObject() || !FIELDS.containsAll(value.propertyNames()))
                throw new IllegalArgumentException("Invalid background_check object");
            if (current == null) current = DEFAULT;
            String prompt = current.prompt;
            if (value.has("prompt"))
                prompt = value.get("prompt").isNull()
                        ? DEFAULT_PROMPT
                        : value.get("prompt").stringValue(null);
            return new Background(
                    integer(value, "interval_seconds", current.intervalSeconds),
                    integer(value, "timeout_seconds", current.timeoutSeconds),
                    prompt,
                    optionalInteger(value, "max_tokens", current.maxTokens, DEFAULT.maxTokens),
                    statuses(value.get("ignore_statuses"), current.ignoreStatuses, DEFAULT_IGNORED),
                    optionalInteger(value, "stale_after_seconds", current.staleAfterSeconds, null));
        }

        private static Integer optionalInteger(JsonNode object, String name, Integer current, Integer reset) {
            if (!object.has(name)) return current;
            if (object.get(name).isNull()) return reset;
            return integer(object, name, 0);
        }

        private ObjectNode options() {
            var json = OpenAiChatJson.JSON.createObjectNode();
            if (!DEFAULT_PROMPT.equals(prompt)) json.put("prompt", prompt);
            if (maxTokens != DEFAULT.maxTokens) json.put("max_tokens", maxTokens);
            if (!DEFAULT_IGNORED.equals(ignoreStatuses)) ignoreStatuses.forEach(json.putArray("ignore_statuses")::add);
            if (staleAfterSeconds != null) json.put("stale_after_seconds", staleAfterSeconds);
            return json;
        }

        private ObjectNode toJson(boolean complete) {
            var json = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("interval_seconds", intervalSeconds)
                    .put("timeout_seconds", timeoutSeconds);
            if (complete) json.setAll(options());
            return json;
        }
    }

    public LlmHealthPolicy {
        java.util.Objects.requireNonNull(cooldown, "cooldown");
        if (failureThreshold < 1 || failureThreshold > 10 || cooldownMs < 250 || cooldownMs > 300_000)
            throw new IllegalArgumentException("LLM health policy limits are out of range");
    }

    public static LlmHealthPolicy parse(JsonNode value, LlmHealthPolicy current) {
        if (value == null) return current;
        if (value.isNull()) return null;
        if (!value.isObject()
                || value.propertyNames().stream()
                        .anyMatch(name -> !FIELDS.contains(name) && !Cooldown.FIELDS.contains(name)))
            throw new IllegalArgumentException("Invalid health_policy object");
        if (current == null) current = DEFAULT;
        return new LlmHealthPolicy(
                integer(value, "failure_threshold", current.failureThreshold()),
                integer(value, "cooldown_ms", current.cooldownMs()),
                Background.parse(value.get("background_check"), current.background()),
                Cooldown.parse(value, current.cooldown()));
    }

    public static LlmHealthPolicy fromStorage(String value) {
        return value == null ? null : parse(OpenAiChatJson.JSON.readTree(value), null);
    }

    /** Resolve the hint only when a failure actually starts a cooldown. */
    public long cooldownMillis(long retryAfterMs) {
        if (cooldown.maxRetryAfterMs == 0 || retryAfterMs <= 0) return cooldownMs;
        return Math.clamp(retryAfterMs, 250L, cooldown.maxRetryAfterMs);
    }

    /** Keep the original VARCHAR(128) shape and the scheduler's background_check marker. */
    public String toStorage() {
        return toJson(false).toString();
    }

    ObjectNode backgroundOptions() {
        return background == null ? null : background.options();
    }

    public static LlmHealthPolicy fromStorage(String value, String routingOptions) {
        var base = fromStorage(value);
        if (base == null || routingOptions == null) return base;
        var routing = OpenAiChatJson.JSON.readTree(routingOptions);
        var options = routing.get("background_options");
        var background = base.background;
        if (background != null && options != null) {
            if (!options.isObject() || options.has("interval_seconds") || options.has("timeout_seconds"))
                throw new IllegalArgumentException("Invalid persisted background options");
            background = Background.parse(options, background);
        }
        var overrides = routing.get("cooldown_options");
        if (overrides != null && (!overrides.isObject() || !Cooldown.FIELDS.containsAll(overrides.propertyNames())))
            throw new IllegalArgumentException("Invalid persisted cooldown options");
        return new LlmHealthPolicy(
                base.failureThreshold,
                base.cooldownMs,
                background,
                overrides == null ? base.cooldown : Cooldown.parse(overrides, base.cooldown));
    }

    ObjectNode cooldownOptions() {
        return cooldown.equals(Cooldown.DEFAULT) ? null : cooldown.options();
    }

    public ObjectNode toJson() {
        return toJson(true);
    }

    private ObjectNode toJson(boolean complete) {
        var result = OpenAiChatJson.JSON
                .createObjectNode()
                .put("failure_threshold", failureThreshold)
                .put("cooldown_ms", cooldownMs);
        if (background != null) result.set("background_check", background.toJson(complete));
        if (complete && !cooldown.equals(Cooldown.DEFAULT)) result.setAll(cooldown.options());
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
