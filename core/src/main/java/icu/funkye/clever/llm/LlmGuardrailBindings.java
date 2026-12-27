package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Operator-owned guardrails resolved against authorized registrations and authenticated IDs. */
public final class LlmGuardrailBindings {
    private static final String SETTING = "CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS";
    private static final int MAX_CONFIG_UNITS = 64 * 1024;
    private static final int MAX_DEFINITIONS = 32;
    private static final int MAX_BINDINGS = 128;
    private static final int MAX_LOCAL_RULES = 64;
    private static final int MAX_SEMANTIC = 4;
    private static final int MAX_EXTERNAL = 4;
    private static final Set<String> DEFINITION_FIELDS = Set.of("id", "local", "semantic", "external", "exclude");
    private static final Set<Surface> EXTERNAL_SURFACES =
            Set.of(Surface.MESSAGES, Surface.RESPONSES, Surface.GEMINI, Surface.COMPLETIONS, Surface.RERANK);
    private static final Set<String> BINDING_FIELDS =
            Set.of("guardrail_id", "scope", "scope_id", "priority", "surface");
    static final LlmGuardrailBindings EMPTY = new LlmGuardrailBindings(List.of());

    private final List<Binding> bindings;

    enum Surface {
        CHAT,
        MCP,
        PASSTHROUGH,
        MESSAGES,
        RESPONSES,
        GEMINI,
        COMPLETIONS,
        RERANK,
        SPEECH,
        IMAGE_GENERATION,
        IMAGE_EDITING,
        EMBEDDINGS,
        AUDIO_TRANSCRIPTION,
        AUDIO_TRANSLATION,
        BATCHES,
        FINE_TUNING,
        REALTIME,
        FUN_ASR,
        VIDEO;

        boolean inputOnly() {
            return switch (this) {
                case SPEECH, IMAGE_GENERATION, IMAGE_EDITING, EMBEDDINGS, BATCHES, FINE_TUNING, VIDEO -> true;
                default -> false;
            };
        }

        boolean transcript() {
            return this == AUDIO_TRANSCRIPTION || this == AUDIO_TRANSLATION;
        }

        private static Surface parse(JsonNode raw, Surface fallback) {
            if (raw.isMissingNode()) return fallback;
            String value = raw.stringValue("");
            for (var surface : values()) {
                if (surface.name().toLowerCase(Locale.ROOT).equals(value)) return surface;
            }
            throw invalid();
        }
    }

    record Context(
            String model,
            String team,
            String caller,
            List<String> tags,
            String mcpServer,
            String virtualServer,
            String passthroughRoute) {
        static Context model(String model, String team, String caller, List<String> tags) {
            return new Context(model, team, caller, tags, null, null, null);
        }
    }

    private enum Scope {
        DEPLOYMENT(0),
        MODEL(1),
        MODEL_TAG(1),
        MCP_SERVER(1),
        VIRTUAL_SERVER(1),
        PASSTHROUGH_ROUTE(1),
        TEAM(2),
        CALLER(3);

        private final int specificity;

        Scope(int specificity) {
            this.specificity = specificity;
        }
    }

    private record Selector(Scope scope, String id) {
        boolean matches(Context ctx) {
            return switch (scope) {
                case DEPLOYMENT -> true;
                case MODEL -> id.equals(ctx.model());
                case MODEL_TAG -> ctx.tags().contains(id);
                case TEAM -> id.equals(ctx.team());
                case CALLER -> id.equals(ctx.caller());
                case MCP_SERVER -> id.equals(ctx.mcpServer());
                case VIRTUAL_SERVER -> id.equals(ctx.virtualServer());
                case PASSTHROUGH_ROUTE -> id.equals(ctx.passthroughRoute());
            };
        }

        Surface defaultSurface() {
            return switch (scope) {
                case MCP_SERVER, VIRTUAL_SERVER -> Surface.MCP;
                case PASSTHROUGH_ROUTE -> Surface.PASSTHROUGH;
                default -> Surface.CHAT;
            };
        }

        boolean supports(Surface surface) {
            return switch (scope) {
                case MCP_SERVER, VIRTUAL_SERVER -> surface == Surface.MCP;
                case PASSTHROUGH_ROUTE -> surface == Surface.PASSTHROUGH;
                case MODEL, MODEL_TAG, CALLER -> surface != Surface.MCP;
                case TEAM, DEPLOYMENT -> true;
            };
        }
    }

    record Definition(
            String id,
            LlmChatGuardrails.Policy local,
            LlmSemanticGuardrail.Settings semantic,
            External external,
            List<Selector> exclude) {
        Definition(
                String id,
                LlmChatGuardrails.Policy local,
                LlmSemanticGuardrail.Settings semantic,
                List<Selector> exclude) {
            this(id, local, semantic, null, exclude);
        }
    }

    record External(LlmExternalChatInspector.Config config, String credential) {
        static External parse(JsonNode raw) {
            if (!(raw instanceof ObjectNode object)) throw invalid();
            var fields = object.deepCopy();
            var token = fields.remove("credential");
            var config = LlmExternalChatInspector.Config.parse(fields);
            if (config.action() != LlmChatGuardrails.Action.BLOCK
                    || config.inputMessages() != LlmChatGuardrails.InputMessages.ALL) throw invalid();
            if (token == null) {
                if (config.requiresCredential()) throw invalid();
                return new External(config, null);
            }
            if (!token.isTextual()) throw invalid();
            LlmScreeningClient.validateCredential(config.service(), token.textValue());
            return new External(config, token.textValue());
        }

        @Override
        public String toString() {
            return "External[redacted]";
        }
    }

    private record Binding(Definition definition, Selector selector, int priority, Surface surface) {}

    private LlmGuardrailBindings(List<Binding> bindings) {
        this.bindings = bindings;
    }

    private static final class SystemBindings {
        private static final LlmGuardrailBindings VALUE = parse(RuntimeSettings.getenv(SETTING));
    }

    public static LlmGuardrailBindings fromSystem() {
        return SystemBindings.VALUE;
    }

    public static LlmGuardrailBindings parse(String value) {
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
                var selector = selector(row);
                var surface = Surface.parse(row.path("surface"), selector.defaultSurface());
                if (!selector.supports(surface)) throw invalid();
                validateSurface(definition, surface);
                bindings.add(new Binding(definition, selector, priority.asInt(0), surface));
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

    private static void validateSurface(Definition definition, Surface surface) {
        if (definition.external() != null) {
            if (!EXTERNAL_SURFACES.contains(surface)) throw invalid();
            return;
        }
        if (surface == Surface.CHAT) return;
        if (definition.semantic() != null) {
            if (surface == Surface.MCP
                    || surface == Surface.PASSTHROUGH
                    || surface == Surface.REALTIME
                    || surface == Surface.FUN_ASR
                    || surface.inputOnly()
                    || surface.transcript()
                    || definition.semantic().inputMessages() != LlmChatGuardrails.InputMessages.ALL) throw invalid();
        } else if (definition.local().inputMessages() != LlmChatGuardrails.InputMessages.ALL
                || definition.local().rules().stream()
                        .anyMatch(rule -> rule.inputMessages() == LlmChatGuardrails.InputMessages.LATEST_TURN
                                || rule.joinMessages()
                                || surface.inputOnly() && rule.direction() != LlmChatGuardrails.Direction.INPUT)) {
            throw invalid();
        }
    }

    private static Map<String, Definition> parseDefinitions(JsonNode raw) {
        if (!raw.isArray() || raw.size() > MAX_DEFINITIONS) throw invalid();
        var definitions = new HashMap<String, Definition>();
        int localRules = 0;
        int semanticRules = 0;
        int externalRules = 0;
        for (var row : raw) {
            if (!row.isObject()
                    || !DEFINITION_FIELDS.containsAll(row.propertyNames())
                    || (row.has("local") ? 1 : 0) + (row.has("semantic") ? 1 : 0) + (row.has("external") ? 1 : 0) != 1)
                throw invalid();
            String id = id(row.path("id"));
            var local = row.has("local") ? LlmChatGuardrails.Policy.parse(row.path("local")) : null;
            var semantic = row.has("semantic") ? LlmSemanticGuardrail.Settings.parse(row.path("semantic")) : null;
            var external = row.has("external") ? External.parse(row.path("external")) : null;
            if (external != null && ++externalRules > MAX_EXTERNAL) throw invalid();
            if (local != null) localRules += local.rules().size();
            if (semantic != null) semanticRules++;
            if (localRules > MAX_LOCAL_RULES || semanticRules > MAX_SEMANTIC) throw invalid();
            if (definitions.putIfAbsent(
                            id, new Definition(id, local, semantic, external, exclusions(row.path("exclude"))))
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
            case "mcp_server" -> new Selector(Scope.MCP_SERVER, id(value));
            case "virtual_server" -> new Selector(Scope.VIRTUAL_SERVER, id(value));
            case "passthrough_route" -> new Selector(Scope.PASSTHROUGH_ROUTE, id(value));
            default -> throw invalid();
        };
    }

    static String id(JsonNode raw) {
        String id = raw.stringValue("");
        if (!id.matches("[A-Za-z0-9_-]{1,64}")) throw invalid();
        return id;
    }

    List<Definition> resolve(String model, String team, String caller, List<String> tags) {
        return resolve(Surface.CHAT, Context.model(model, team, caller, tags));
    }

    List<Definition> resolve(Surface surface, Context context) {
        return resolve(surface, List.of(context));
    }

    List<Definition> resolve(Surface surface, List<Context> contexts) {
        if (bindings.isEmpty()) return List.of();
        Set<String> seen = new HashSet<>();
        var selected = new ArrayList<Definition>();
        for (var binding : bindings) {
            var definition = binding.definition();
            if (binding.surface() == surface
                    && !seen.contains(definition.id())
                    && contexts.stream()
                            .anyMatch(context -> binding.selector().matches(context)
                                    && definition.exclude().stream().noneMatch(exclude -> exclude.matches(context)))) {
                seen.add(definition.id());
                selected.add(definition);
            }
        }
        return selected;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid " + SETTING + " configuration.");
    }
}
