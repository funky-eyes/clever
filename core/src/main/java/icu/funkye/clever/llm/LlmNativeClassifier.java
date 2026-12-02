package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** The Gemini Decisions and TypeSafe System One classifier wires. */
final class LlmNativeClassifier {
    static final String GOOGLE = "google";
    static final String TYPESAFE = "typesafe";
    static final String GEMINI_MODEL = "gemini-decision-1";
    private static final String NO_MATCH = "no_match";

    enum Backend {
        GEMINI("gemini_decision", GOOGLE, "input", "x-goog-api-key", "/v1beta/decisions"),
        JEV("jev", TYPESAFE, "state", "Authorization", "/v1/systemone");

        final String wire;
        final String adapter;
        final String input;
        final String credentialHeader;
        final String endpoint;

        Backend(String wire, String adapter, String input, String credentialHeader, String endpoint) {
            this.wire = wire;
            this.adapter = adapter;
            this.input = input;
            this.credentialHeader = credentialHeader;
            this.endpoint = endpoint;
        }

        static Backend parse(String input) {
            for (var backend : values()) if (backend.wire.equals(input)) return backend;
            throw invalid();
        }

        String header(String secret) {
            return this == JEV ? "Bearer " + secret : secret;
        }
    }

    record Rule(String name, String description, String providerId) {
        Rule {
            if (name == null
                    || !name.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")
                    || !LlmSemanticRouting.validId(providerId)
                    || !LlmSemanticRouting.validText(description, 512)) throw invalid();
        }
    }

    record Settings(Backend backend, String modelId, double minConfidence, int timeoutMs, List<Rule> rules) {
        Settings {
            if (backend == null
                    || !LlmSemanticRouting.validId(modelId)
                    || !probability(minConfidence)
                    || timeoutMs < 1
                    || timeoutMs > 30_000
                    || rules == null
                    || rules.size() < (backend == Backend.GEMINI ? 2 : 1)
                    || rules.size() > 8) throw invalid();
            rules = List.copyOf(rules);
            var names = new HashSet<String>();
            for (var rule : rules) if (!names.add(rule.name())) throw invalid();
        }

        static Settings parse(JsonNode input, JsonNode routes) {
            if (!input.isObject()
                    || !Set.of("type", "model_id", "min_confidence", "timeout_ms")
                            .containsAll(input.propertyNames())
                    || !routes.isArray()
                    || routes.size() > 8) throw invalid();
            var minimum = input.path("min_confidence");
            var timeout = input.path("timeout_ms");
            if (!minimum.isMissingNode() && !minimum.isNumber()
                    || !timeout.isMissingNode() && (!whole(timeout) || !timeout.canConvertToInt())) throw invalid();
            var rules = new ArrayList<Rule>(routes.size());
            for (var rule : routes) {
                if (!rule.isObject()
                        || !Set.of("name", "description", "provider_id").equals(rule.propertyNames())) throw invalid();
                rules.add(new Rule(
                        rule.path("name").stringValue(null),
                        rule.path("description").stringValue(null),
                        rule.path("provider_id").stringValue(null)));
            }
            return new Settings(
                    Backend.parse(input.path("type").stringValue(null)),
                    input.path("model_id").stringValue(null),
                    minimum.asDouble(0.5),
                    timeout.asInt(3_000),
                    rules);
        }

        void write(ObjectNode root) {
            root.putObject("classifier")
                    .put("type", backend.wire)
                    .put("model_id", modelId)
                    .put("min_confidence", minConfidence)
                    .put("timeout_ms", timeoutMs);
            var routes = root.putArray("routes");
            for (var rule : rules)
                routes.addObject()
                        .put("name", rule.name())
                        .put("description", rule.description())
                        .put("provider_id", rule.providerId());
        }
    }

    record Input(Backend backend, ObjectNode body, Map<String, LlmRegistry.Route> choices, boolean supplemental) {}

    record Result(ObjectNode body, LlmUsageStore.Counts counts) implements OpenAiChatAdapter.JsonResult {}

    private LlmNativeClassifier() {}

    static boolean adapter(String adapter) {
        return GOOGLE.equals(adapter) || TYPESAFE.equals(adapter);
    }

    static boolean supportsModel(String adapter, String model) {
        return GOOGLE.equals(adapter)
                ? GEMINI_MODEL.equals(model)
                : TYPESAFE.equals(adapter) && model != null && model.matches("jev-[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    }

    static void validateBase(String adapter, URI base) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null) throw invalid();
        boolean google = GOOGLE.equals(adapter);
        String path = base.getRawPath();
        var allowed = google
                ? Set.of("", "/", "/v1", "/v1/", "/v1beta", "/v1beta/", "/v1beta/decisions")
                : Set.of("", "/", "/v1", "/v1/", "/v1/systemone");
        if (!allowed.contains(path)) throw invalid();
        if ("http".equals(base.getScheme())
                && VertexLlm.loopback(base)
                && base.getPort() > 0
                && base.getPort() <= 65535) return;
        if (!"https".equals(base.getScheme())
                || !(google ? "generativelanguage.googleapis.com" : "api.typesafe.ai").equals(base.getHost())
                || base.getPort() != -1 && base.getPort() != 443) throw invalid();
    }

    static void validateKey(String key) {
        if (key == null || key.isEmpty() || !key.chars().allMatch(c -> c >= 33 && c <= 126 && c != ','))
            throw invalid();
    }

    static Input input(Settings settings, String prompt, Map<String, LlmRegistry.Route> eligible) {
        var backend = settings.backend();
        var body = JSON.createObjectNode().put(backend.input, prompt);
        var criteria = body.putObject("questions")
                .putObject("route")
                .put("type", "choice")
                .put("instructions", "Which route best fits the user's request?")
                .putObject("criteria");
        var choices = new LinkedHashMap<String, LlmRegistry.Route>();
        for (var rule : settings.rules()) {
            var route = eligible.get(rule.providerId());
            if (route == null) continue;
            String key =
                    backend == Backend.GEMINI ? String.format(Locale.ROOT, "route_%03d", choices.size()) : rule.name();
            choices.put(key, route);
            criteria.put(key, backend == Backend.GEMINI ? rule.name() + ": " + rule.description() : rule.description());
        }
        boolean supplemental = backend == Backend.GEMINI && choices.size() == 1;
        if (supplemental) criteria.put(NO_MATCH, "The request does not fit the offered route.");
        return new Input(backend, body, Map.copyOf(choices), supplemental);
    }

    static ApacheLlmTransport.Request prepare(Input input, LlmRegistry.Model model, URI base, String secret) {
        var backend = input.backend();
        validateBase(backend.adapter, base);
        validateKey(secret);
        if (!supportsModel(backend.adapter, model.providerModel())
                || input.choices().isEmpty()) throw OpenAiApi.Failure.provider();
        byte[] payload = JSON.writeValueAsBytes(input.body().deepCopy().put("model", model.providerModel()));
        return new ApacheLlmTransport.Request(
                base.resolve(backend.endpoint),
                Map.of(backend.credentialHeader, backend.header(secret), "Accept", "application/json"),
                payload);
    }

    static Result response(Backend backend, byte[] reply) {
        ObjectNode root;
        try {
            root = OpenAiChatJson.requestObject(reply);
        } catch (ArithmeticException | NumberFormatException invalid) {
            root = null;
        }
        if (root == null || root.has("error")) throw OpenAiApi.Failure.provider();
        var result = JSON.createObjectNode();
        var answer = root.path("answers").path("route");
        var choice = answer.path("choice");
        var confidence = answer.path("confidence");
        if (choice.isTextual()
                && choice.textValue().length() <= 64
                && confidence.isNumber()
                && probability(confidence.doubleValue())) {
            result.set("choice", choice);
            result.set("confidence", confidence);
        }
        return new Result(result, counts(backend, root.path("usage")));
    }

    static LlmSemanticRouting.Rank rank(Input input, ObjectNode result, double minimum) {
        String choice = result.path("choice").stringValue(null);
        if (choice == null) return null;
        boolean declined = input.supplemental() && NO_MATCH.equals(choice);
        var route = input.choices().get(choice);
        if (route == null && !declined) return null;
        return new LlmSemanticRouting.Rank(result.path("confidence").doubleValue() >= minimum ? route : null);
    }

    private static LlmUsageStore.Counts counts(Backend backend, JsonNode usage) {
        if (usage.isMissingNode()) return null;
        String inputField = backend == Backend.GEMINI ? "total_input_tokens" : "input_tokens";
        String outputField = backend == Backend.GEMINI ? "total_output_tokens" : "output_tokens";
        if (!usage.isObject()) throw OpenAiApi.Failure.provider();
        long input = count(usage, inputField);
        long output = count(usage, outputField);
        long total = usage.has("total_tokens") ? count(usage, "total_tokens") : input + output;
        if (!usage.has(inputField) && !usage.has(outputField) && !usage.has("total_tokens")) return null;
        if (total < input + output) throw OpenAiApi.Failure.provider();
        return new LlmUsageStore.Counts(input, output, null, total);
    }

    private static long count(JsonNode usage, String field) {
        var value = usage.path(field);
        if (value.isMissingNode()) return 0;
        if (!whole(value) || !value.canConvertToInt()) throw OpenAiApi.Failure.provider();
        return value.longValue();
    }

    private static boolean probability(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid semantic routing classifier settings");
    }
}
