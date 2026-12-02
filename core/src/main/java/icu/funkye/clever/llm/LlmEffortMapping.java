package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** A single effort lookup applied to the verified target's outgoing request. */
public record LlmEffortMapping(Map<String, String> entries) {
    private static final Set<String> EFFORTS = Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    private static final Map<String, Integer> THINKING_BUDGETS =
            Map.of("low", 1024, "medium", 2048, "high", 4096, "xhigh", 8192, "max", 16384);
    private static final Pattern CLAUDE_FAMILY =
            Pattern.compile("(?:^|[./:])claude-(?:(?:haiku|sonnet|opus)-)?([0-9]{1,2})(?:-([0-9]{1,2}))?(?=[-@.]|$)");
    static final LlmEffortMapping DEFAULT = new LlmEffortMapping(Map.of());

    public LlmEffortMapping {
        entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
        for (var entry : entries.entrySet()) {
            var key = entry.getKey();
            var value = entry.getValue();
            if (key == null
                    || !("".equals(key) || "*".equals(key) || EFFORTS.contains(key))
                    || (value == null ? key.isEmpty() : !EFFORTS.contains(value))) throw invalid();
        }
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    static LlmEffortMapping read(JsonNode input, LlmEffortMapping previous) {
        if (input == null) return previous;
        if (!input.isObject() || input.size() > EFFORTS.size() + 2) throw invalid();
        var result = new LinkedHashMap<String, String>();
        input.properties().forEach(entry -> {
            if (!entry.getValue().isTextual() && !entry.getValue().isNull()) throw invalid();
            result.put(entry.getKey(), entry.getValue().textValue());
        });
        return new LlmEffortMapping(result);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Effort mappings must use supported effort names");
    }

    void write(ObjectNode output, String field) {
        if (!isEmpty()) entries.forEach(output.putObject(field)::put);
    }

    boolean allowsResponsesBridge(String wire, OpenAiResponses.Request request) {
        var rule = ruleFor(request.originalEffort());
        return rule != null && (entries.get(rule) == null || LlmRegistry.openAiChatWire(wire));
    }

    ObjectNode chat(ObjectNode request) {
        var effort = request.path("reasoning_effort");
        var rule = ruleFor(effort);
        if (rule == null) return request;
        var mapped = entries.get(rule);
        if (mapped != null && textEquals(effort, mapped)) return request;
        var outbound = request.deepCopy();
        if (mapped == null) outbound.remove("reasoning_effort");
        else outbound.put("reasoning_effort", mapped);
        return outbound;
    }

    OpenAiResponses.Request responses(OpenAiResponses.Request request) {
        var rule = ruleFor(request.originalEffort());
        if (rule == null) return request;
        var mapped = entries.get(rule);
        if ("none".equals(request.originalEffort())
                && "none".equals(mapped)
                && request.body().path("reasoning").path("effort").isMissingNode()) return request;
        var body = nested(request.body(), "reasoning", mapped);
        if (body == request.body()) return request;
        return new OpenAiResponses.Request(
                body,
                request.stream(),
                request.tools(),
                request.bridgeTools(),
                request.media(),
                request.originalEffort());
    }

    AnthropicMessages.Request messages(AnthropicMessages.Request request, String model) {
        var input = request.body();
        var rule = ruleFor(input.path("output_config").path("effort"));
        if (rule == null) return request;
        var mapped = entries.get(rule);
        if (mapped != null && textEquals(input.path("thinking").path("type"), "disabled")) return request;
        var body = rule.isEmpty() && legacyClaude(model)
                ? withThinkingBudget(input, mapped)
                : nested(input, "output_config", mapped);
        if (body == input) return request;
        AnthropicRequestOptions.validateBody(body);
        return new AnthropicMessages.Request(body, request.stream(), request.outputTools(), request.options());
    }

    private static ObjectNode nested(ObjectNode body, String parent, String mapped) {
        var effort = body.path(parent).path("effort");
        if (mapped == null ? effort.isMissingNode() : textEquals(effort, mapped)) return body;
        var result = body.deepCopy();
        if (mapped == null) {
            var config = (ObjectNode) result.get(parent);
            config.remove("effort");
            if (config.isEmpty()) result.remove(parent);
        } else if (result.get(parent) instanceof ObjectNode config) {
            config.put("effort", mapped);
        } else {
            result.putObject(parent).put("effort", mapped);
        }
        return result;
    }

    private String ruleFor(JsonNode effort) {
        return effort.isTextual() || effort.isMissingNode() || effort.isNull()
                ? ruleFor(effort.stringValue(null))
                : null;
    }

    private String ruleFor(String effort) {
        var key = effort == null ? "" : effort;
        if (entries.containsKey(key)) return key;
        return !key.isEmpty() && entries.containsKey("*") ? "*" : null;
    }

    private static boolean legacyClaude(String model) {
        var name = model.toLowerCase(Locale.ROOT);
        var family = CLAUDE_FAMILY.matcher(name);
        if (!family.find()) return false;
        int major = Integer.parseInt(family.group(1));
        int minor = family.group(2) == null ? 0 : Integer.parseInt(family.group(2));
        return major < 4 || major == 4 && (minor < 5 || minor == 5 && !name.contains("opus"));
    }

    private static ObjectNode withThinkingBudget(ObjectNode body, String mapped) {
        if (body.has("thinking")) return body;
        var budget = THINKING_BUDGETS.get(mapped);
        if (budget == null) return body;
        var max = body.path("max_tokens");
        if (max.isIntegralNumber()) {
            if (max.intValue() <= 1024) return body;
            budget = Math.min(budget, max.intValue() - 1);
        }
        var result = body.deepCopy();
        result.putObject("thinking").put("type", "enabled").put("budget_tokens", budget);
        return result;
    }

    public record Policy(LlmEffortMapping primary, Map<String, LlmEffortMapping> targets) {
        static final Policy DEFAULT = new Policy(LlmEffortMapping.DEFAULT, Map.of());

        public Policy {
            Objects.requireNonNull(primary);
            var active = new LinkedHashMap<String, LlmEffortMapping>();
            targets.forEach((provider, map) -> {
                if (!map.isEmpty()) active.put(provider, map);
            });
            targets = Map.copyOf(active);
            if (targets.size() > LlmRegistry.MAX_FALLBACKS) throw invalid();
        }

        LlmEffortMapping get(String provider) {
            return targets.getOrDefault(provider, LlmEffortMapping.DEFAULT);
        }

        public LlmEffortMapping select(int priority, String provider) {
            return priority == 0 ? primary : get(provider);
        }

        Policy retain(List<LlmRegistry.Target> selected) {
            var retained = new LinkedHashMap<String, LlmEffortMapping>();
            for (var target : selected) {
                var mapping = targets.get(target.providerId());
                if (mapping != null) retained.put(target.providerId(), mapping);
            }
            return new Policy(primary, retained);
        }

        public String toStorage() {
            if (equals(DEFAULT)) return null;
            var root = JSON.createObjectNode();
            primary.write(root, "primary");
            var entries = root.putObject("targets");
            targets.forEach((provider, mapping) -> mapping.write(entries, provider));
            return root.toString();
        }

        public static Policy fromStorage(String value) {
            if (value == null) return DEFAULT;
            var node = JSON.readTree(value);
            if (!node.isObject() || !node.path("targets").isObject()) throw invalid();
            var targets = new LinkedHashMap<String, LlmEffortMapping>();
            node.path("targets")
                    .properties()
                    .forEach(entry -> targets.put(entry.getKey(), read(entry.getValue(), LlmEffortMapping.DEFAULT)));
            return new Policy(read(node.get("primary"), LlmEffortMapping.DEFAULT), targets);
        }
    }
}
