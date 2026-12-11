package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Operator-owned guardrails for the Chat Completions surface, resolved against authenticated IDs. */
public final class LlmGuardrailBindings {
    private static final String SETTING = "CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS";
    private static final int MAX_CONFIG_UNITS = 64 * 1024;
    private static final int MAX_DEFINITIONS = 32;
    private static final int MAX_BINDINGS = 128;
    private static final int MAX_LOCAL_RULES = 64;
    private static final int MAX_SEMANTIC = 4;
    private static final Set<String> DEFINITION_FIELDS = Set.of("id", "local", "semantic", "exclude");
    private static final Set<String> BINDING_FIELDS = Set.of("guardrail_id", "scope", "scope_id", "priority");
    static final LlmGuardrailBindings EMPTY = new LlmGuardrailBindings(List.of());

    private final List<Binding> bindings;

    private enum Scope {
        DEPLOYMENT(0),
        MODEL(1),
        MODEL_TAG(1),
        TEAM(2),
        CALLER(3);

        private final int specificity;

        Scope(int specificity) {
            this.specificity = specificity;
        }
    }

    private record Selector(Scope scope, String id) {
        boolean matches(String model, String team, String caller, List<String> tags) {
            return switch (scope) {
                case DEPLOYMENT -> true;
                case MODEL -> id.equals(model);
                case MODEL_TAG -> tags.contains(id);
                case TEAM -> id.equals(team);
                case CALLER -> id.equals(caller);
            };
        }
    }

    record Definition(
            String id,
            LlmChatGuardrails.Policy local,
            LlmSemanticGuardrail.Settings semantic,
            List<Selector> exclude) {}

    private record Binding(Definition definition, Selector selector, int priority) {}

    private LlmGuardrailBindings(List<Binding> bindings) {
        this.bindings = bindings;
    }

    public static LlmGuardrailBindings fromSystem() {
        return parse(RuntimeSettings.getenv(SETTING));
    }

    static LlmGuardrailBindings parse(String value) {
        if (value == null) return EMPTY;
        if (value.length() > MAX_CONFIG_UNITS) throw invalid();
        try {
            var root = OpenAiChatJson.requestObject(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (root == null || !root.propertyNames().equals(Set.of("definitions", "bindings"))) throw invalid();
            var definitions = parseDefinitions(root.path("definitions"));
            var raw = root.path("bindings");
            if (!raw.isArray() || raw.size() > MAX_BINDINGS) throw invalid();
            var bindings = new ArrayList<Binding>(raw.size());
            for (var row : raw) {
                if (!row.isObject() || !BINDING_FIELDS.containsAll(row.propertyNames())) throw invalid();
                var definition = definitions.get(id(row.path("guardrail_id")));
                if (definition == null) throw invalid();
                var priority = row.path("priority");
                if (!priority.isMissingNode() && (!priority.isIntegralNumber() || !priority.canConvertToInt()))
                    throw invalid();
                bindings.add(new Binding(definition, selector(row), priority.asInt(0)));
            }
            bindings.sort(Comparator.comparingInt(Binding::priority)
                    .reversed()
                    .thenComparing(binding -> binding.selector().scope().specificity, Comparator.reverseOrder()));
            return new LlmGuardrailBindings(List.copyOf(bindings));
        } catch (IllegalArgumentException | JacksonException failure) {
            // Avoid reflecting examples and expressions into startup logs.
            throw invalid();
        }
    }

    private static Map<String, Definition> parseDefinitions(JsonNode raw) {
        if (!raw.isArray() || raw.size() > MAX_DEFINITIONS) throw invalid();
        var definitions = new HashMap<String, Definition>();
        int localRules = 0;
        int semanticRules = 0;
        for (var row : raw) {
            if (!row.isObject()
                    || !DEFINITION_FIELDS.containsAll(row.propertyNames())
                    || row.has("local") == row.has("semantic")) throw invalid();
            String id = id(row.path("id"));
            var local = row.has("local") ? LlmChatGuardrails.Policy.parse(row.path("local")) : null;
            var semantic = row.has("semantic") ? LlmSemanticGuardrail.Settings.parse(row.path("semantic")) : null;
            if (local != null) localRules += local.rules().size();
            if (semantic != null) semanticRules++;
            if (localRules > MAX_LOCAL_RULES || semanticRules > MAX_SEMANTIC) throw invalid();
            if (definitions.putIfAbsent(id, new Definition(id, local, semantic, exclusions(row.path("exclude"))))
                    != null) throw invalid();
        }
        return definitions;
    }

    private static List<Selector> exclusions(JsonNode raw) {
        if (raw.isMissingNode()) return List.of();
        if (!raw.isArray() || raw.size() > MAX_DEFINITIONS) throw invalid();
        var exclusions = new ArrayList<Selector>(raw.size());
        for (var row : raw) {
            if (!row.isObject() || !row.propertyNames().equals(Set.of("scope", "scope_id"))) throw invalid();
            var selector = selector(row);
            if (selector.scope() == Scope.DEPLOYMENT) throw invalid();
            exclusions.add(selector);
        }
        return List.copyOf(exclusions);
    }

    private static Selector selector(JsonNode raw) {
        String name = raw.path("scope").stringValue("");
        var value = raw.path("scope_id");
        return switch (name) {
            case "deployment" -> {
                if (!value.isMissingNode()) throw invalid();
                yield new Selector(Scope.DEPLOYMENT, null);
            }
            case "model" -> new Selector(Scope.MODEL, id(value));
            case "model_tag" ->
                new Selector(
                        Scope.MODEL_TAG,
                        LlmRoutingTags.parse(
                                        OpenAiChatJson.JSON.createArrayNode().add(value), List.of())
                                .getFirst());
            case "team" -> new Selector(Scope.TEAM, id(value));
            case "caller" -> new Selector(Scope.CALLER, id(value));
            default -> throw invalid();
        };
    }

    static String id(JsonNode raw) {
        String id = raw.stringValue("");
        if (!id.matches("[A-Za-z0-9_-]{1,64}")) throw invalid();
        return id;
    }

    List<Definition> resolve(String model, String team, String caller, List<String> tags) {
        if (bindings.isEmpty()) return List.of();
        Set<String> seen = new HashSet<>();
        var selected = new ArrayList<Definition>();
        for (var binding : bindings) {
            var definition = binding.definition();
            if (binding.selector().matches(model, team, caller, tags)
                    && seen.add(definition.id())
                    && definition.exclude().stream().noneMatch(exclude -> exclude.matches(model, team, caller, tags))) {
                selected.add(definition);
            }
        }
        return selected;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid " + SETTING + " configuration.");
    }
}
