package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** An exact, nonrecursive mapping applied to the verified target's outgoing request. */
public record LlmEffortMapping(Map<String, String> entries) {
    private static final Set<String> EFFORTS = Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    static final LlmEffortMapping DEFAULT = new LlmEffortMapping(Map.of());

    public LlmEffortMapping {
        entries = Map.copyOf(entries);
        if (!EFFORTS.containsAll(entries.keySet()) || !EFFORTS.containsAll(entries.values())) throw invalid();
    }

    boolean isEmpty() {
        return entries.isEmpty();
    }

    static LlmEffortMapping read(JsonNode input, LlmEffortMapping previous) {
        if (input == null) return previous;
        if (!input.isObject() || input.size() > EFFORTS.size()) throw invalid();
        var result = new LinkedHashMap<String, String>();
        input.properties().forEach(entry -> {
            if (!entry.getValue().isTextual()) throw invalid();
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
        return LlmRegistry.openAiChatWire(wire)
                && request.originalEffort() != null
                && entries.containsKey(request.originalEffort());
    }

    ObjectNode chat(ObjectNode request) {
        var effort = request.path("reasoning_effort");
        var mapped = mapped(effort);
        return mapped == null || textEquals(effort, mapped)
                ? request
                : request.deepCopy().put("reasoning_effort", mapped);
    }

    OpenAiResponses.Request responses(OpenAiResponses.Request request) {
        if (request.originalEffort() == null) return request;
        var mapped = entries.get(request.originalEffort());
        var original = request.body().path("reasoning").path("effort");
        if (mapped == null || textEquals(original, mapped) || original.isMissingNode() && "none".equals(mapped))
            return request;
        var body = request.body().deepCopy();
        body.putObject("reasoning").put("effort", mapped);
        return new OpenAiResponses.Request(
                body,
                request.stream(),
                request.tools(),
                request.bridgeTools(),
                request.media(),
                request.originalEffort());
    }

    AnthropicMessages.Request messages(AnthropicMessages.Request request) {
        var input = request.body();
        if (textEquals(input.path("thinking").path("type"), "disabled")) return request;
        var body = nested(input, "output_config");
        if (body == input) return request;
        AnthropicRequestOptions.validateBody(body);
        return new AnthropicMessages.Request(body, request.stream(), request.outputTools(), request.options());
    }

    private ObjectNode nested(ObjectNode body, String parent) {
        var effort = body.path(parent).path("effort");
        var mapped = mapped(effort);
        if (mapped == null || textEquals(effort, mapped)) return body;
        var result = body.deepCopy();
        ((ObjectNode) result.get(parent)).put("effort", mapped);
        return result;
    }

    private String mapped(JsonNode effort) {
        return effort.isTextual() ? entries.get(effort.textValue()) : null;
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
