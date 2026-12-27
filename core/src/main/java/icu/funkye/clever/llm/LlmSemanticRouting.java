package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.exc.JsonNodeException;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Selects one existing Chat target using a caller-authorized embedding model. */
public final class LlmSemanticRouting {
    private static final int MAX_EXAMPLES = 8;
    private static final int MAX_EXAMPLE_LENGTH = 512;
    private static final int MAX_QUERY_LENGTH = 1024;
    private static final Set<String> SETTINGS_FIELDS =
            Set.of("embedding_model_id", "threshold", "default_provider_id", "failure_mode", "examples");
    private static final Set<String> CLASSIFIER_FIELDS =
            Set.of("default_provider_id", "failure_mode", "classifier", "routes");
    private static final Set<String> EXAMPLE_FIELDS = Set.of("text", "provider_id", "threshold");

    public enum FailureMode {
        DEFAULT("default"),
        ERROR("error");

        private final String wireName;

        FailureMode(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        private static FailureMode fromWire(String wire) {
            return switch (wire) {
                case "default" -> DEFAULT;
                case "error" -> ERROR;
                default -> throw invalidSettings();
            };
        }
    }

    private static boolean validThreshold(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    public record Example(String text, String providerId, Double threshold) {
        public Example(String text, String providerId) {
            this(text, providerId, null);
        }

        public Example {
            if (!validText(text, MAX_EXAMPLE_LENGTH)
                    || !validId(providerId)
                    || threshold != null && !validThreshold(threshold)) throw invalidSettings();
        }

        @Override
        public String toString() {
            return "Semantic routing example";
        }
    }

    public record SessionAffinity(boolean enabled, int ttlSeconds) {
        public SessionAffinity {
            if (ttlSeconds < 60 || ttlSeconds > 604800) throw invalidSettings();
        }

        private static SessionAffinity parse(JsonNode settings) {
            if (!settings.isObject() || !Set.of("enabled", "ttl_seconds").containsAll(settings.propertyNames()))
                throw invalidSettings();
            var enabled = settings.get("enabled");
            var ttl = settings.get("ttl_seconds");
            if (enabled != null && !enabled.isBoolean()
                    || ttl != null && (!ttl.isIntegralNumber() || !ttl.canConvertToInt())) throw invalidSettings();
            return new SessionAffinity(enabled != null && enabled.booleanValue(), ttl == null ? 3600 : ttl.intValue());
        }
    }

    public record Settings(
            String embeddingModelId,
            double threshold,
            String defaultProviderId,
            FailureMode failureMode,
            List<Example> examples,
            LlmNativeClassifier.Settings classifier,
            SessionAffinity sessionAffinity) {
        public Settings {
            if (!validId(defaultProviderId) || failureMode == null || examples == null) throw invalidSettings();
            if (classifier == null) {
                if (!validId(embeddingModelId)
                        || !validThreshold(threshold)
                        || examples.isEmpty()
                        || examples.size() > MAX_EXAMPLES
                        || examples.stream().anyMatch(Objects::isNull)) throw invalidSettings();
            } else if (embeddingModelId != null || threshold != 0 || !examples.isEmpty()) {
                throw invalidSettings();
            }
            examples = List.copyOf(examples);
        }

        public Settings(
                String embeddingModelId,
                double threshold,
                String defaultProviderId,
                FailureMode failureMode,
                List<Example> examples,
                LlmNativeClassifier.Settings classifier) {
            this(embeddingModelId, threshold, defaultProviderId, failureMode, examples, classifier, null);
        }

        public Settings(
                String embeddingModelId,
                double threshold,
                String defaultProviderId,
                FailureMode failureMode,
                List<Example> examples) {
            this(embeddingModelId, threshold, defaultProviderId, failureMode, examples, null);
        }

        public static Settings parse(JsonNode body) {
            if (body == null || !body.isObject()) throw invalidSettings();
            var fields = new HashSet<>(body.propertyNames());
            var affinity =
                    fields.remove("session_affinity") ? SessionAffinity.parse(body.get("session_affinity")) : null;
            if (fields.equals(CLASSIFIER_FIELDS))
                return new Settings(
                        null,
                        0,
                        requiredText(body, "default_provider_id"),
                        FailureMode.fromWire(requiredText(body, "failure_mode")),
                        List.of(),
                        LlmNativeClassifier.Settings.parse(body.path("classifier"), body.path("routes")),
                        affinity);
            if (!fields.equals(SETTINGS_FIELDS)) throw invalidSettings();
            var examples = body.path("examples");
            var threshold = body.path("threshold");
            if (!examples.isArray() || examples.isEmpty() || examples.size() > MAX_EXAMPLES || !threshold.isNumber())
                throw invalidSettings();
            try {
                var rules = new ArrayList<Example>(examples.size());
                for (var example : examples) {
                    if (!example.isObject() || !EXAMPLE_FIELDS.containsAll(example.propertyNames()))
                        throw invalidSettings();
                    var minimum = example.get("threshold");
                    if (minimum != null && !minimum.isNumber()) throw invalidSettings();
                    rules.add(new Example(
                            requiredText(example, "text"),
                            requiredText(example, "provider_id"),
                            minimum == null ? null : minimum.doubleValue()));
                }
                return new Settings(
                        requiredText(body, "embedding_model_id"),
                        threshold.doubleValue(),
                        requiredText(body, "default_provider_id"),
                        FailureMode.fromWire(requiredText(body, "failure_mode")),
                        rules,
                        null,
                        affinity);
            } catch (JsonNodeException failure) {
                throw invalidSettings();
            }
        }

        public ObjectNode toJson() {
            var result = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("default_provider_id", defaultProviderId)
                    .put("failure_mode", failureMode.wireName());
            if (sessionAffinity != null)
                result.putObject("session_affinity")
                        .put("enabled", sessionAffinity.enabled())
                        .put("ttl_seconds", sessionAffinity.ttlSeconds());
            if (classifier != null) {
                classifier.write(result);
                return result;
            }
            result.put("embedding_model_id", embeddingModelId).put("threshold", threshold);
            var rules = result.putArray("examples");
            for (var example : examples) {
                var entry = rules.addObject().put("text", example.text()).put("provider_id", example.providerId());
                if (example.threshold() != null) entry.put("threshold", example.threshold());
            }
            return result;
        }

        @Override
        public String toString() {
            return "Semantic routing settings";
        }
    }

    record Decision(LlmRegistry.Route route, boolean lookupOffered, LlmSemanticSessions.Update update) {
        Decision(LlmRegistry.Route route, boolean lookupOffered) {
            this(route, lookupOffered, null);
        }

        static GatewayResponse delivered(Decision decision, GatewayResponse response, RequestAbortSignal abort) {
            return decision == null || decision.update() == null
                    ? response
                    : decision.update().accept(response, abort);
        }
    }

    /** A null provider represents a successful lookup without a threshold match. */
    record Rank(LlmRegistry.Route route) {}

    private final LlmSemanticProbe probe;
    private final LlmSemanticSessions sessions = new LlmSemanticSessions(System::nanoTime);

    LlmSemanticRouting(LlmSemanticProbe probe) {
        this.probe = Objects.requireNonNull(probe);
    }

    LlmSemanticRouting(LlmCallerAccess callers, OpenAiChatAdapter adapter, TelemetryTracer telemetry) {
        this(new LlmSemanticProbe(callers, adapter, telemetry));
    }

    Decision select(
            Settings settings,
            ObjectNode body,
            List<LlmRegistry.Route> routes,
            LlmCallerAccess.Caller caller,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision)
            throws Exception {
        return select(settings, body, routes, caller, requestId, abort, deadline, guardRevision, null);
    }

    Decision select(
            Settings settings,
            ObjectNode body,
            List<LlmRegistry.Route> routes,
            LlmCallerAccess.Caller caller,
            String requestId,
            RequestAbortSignal abort,
            long deadline,
            LlmCallerStore.Recheck guardRevision,
            LlmSemanticSessions.Session session)
            throws Exception {
        if (abort.isAborted()) throw new IOException("Request aborted");
        if (routes.isEmpty()) throw unavailableTarget();
        String teamId = routes.getFirst().teamId();
        var pin = session == null ? null : sessions.find(session);
        if (pin != null) {
            var selected = target(pin.target().providerId(), routes);
            deadline = LlmSemanticProbe.sessionDeadline(settings, deadline);
            if (selected != null
                    && pin.target().equals(LlmSemanticSessions.Revision.of(selected))
                    && probe.currentSession(caller, teamId, settings, pin.auxiliary(), abort, deadline, guardRevision)
                    && sessions.find(session) == pin)
                return new Decision(selected, false, sessions.touch(session, pin));
            if (abort.isAborted()) throw new IOException("Request aborted");
            sessions.invalidate(session, pin);
        }
        String text = latestUserText(body);
        if (text == null) return new Decision(defaultRoute(settings, routes), false);

        LlmSemanticProbe.BatchAttempt<Rank> attempt;
        var classifier = settings.classifier();
        if (classifier != null) {
            var eligible = new java.util.LinkedHashMap<String, LlmRegistry.Route>();
            for (var rule : classifier.rules()) {
                var route = target(rule.providerId(), routes);
                if (route != null) eligible.put(rule.providerId(), route);
            }
            if (eligible.isEmpty()) return new Decision(defaultRoute(settings, routes), false);
            var input = LlmNativeClassifier.input(classifier, text, eligible);
            attempt = probe.lookupClassifier(
                    caller, teamId, classifier, input, requestId, abort, deadline, guardRevision);
        } else {
            var inputs = new ArrayList<String>(settings.examples().size() + 1);
            inputs.add(text);
            for (var example : settings.examples()) inputs.add(example.text());
            attempt = probe.lookupBatch(
                    caller,
                    teamId,
                    settings.embeddingModelId(),
                    inputs,
                    requestId,
                    abort,
                    deadline,
                    guardRevision,
                    response -> rank(settings, routes, response));
        }
        if (abort.isAborted()) throw new IOException("Request aborted");
        var ranked = attempt == null ? null : attempt.result();
        if (ranked == null && settings.failureMode() == FailureMode.ERROR) {
            throw new Failure(
                    503,
                    "server_error",
                    "semantic_routing_unavailable",
                    null,
                    "The semantic routing lookup is temporarily unavailable.");
        }
        if (ranked == null || ranked.route() == null)
            return new Decision(defaultRoute(settings, routes), attempt != null);
        var update = session != null && session.create()
                ? sessions.match(session, ranked.route(), LlmSemanticSessions.Revision.of(attempt.source()))
                : null;
        return new Decision(ranked.route(), true, update);
    }

    static String latestUserText(ObjectNode body) {
        var messages = body.path("messages");
        if (!messages.isArray()) return null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            var candidate = messages.get(i);
            if (!OpenAiChatJson.textEquals(candidate.path("role"), "user")) continue;
            var content = candidate.path("content");
            if (content.isTextual()) {
                var text = content.textValue();
                return validText(text, MAX_QUERY_LENGTH) ? text : null;
            }
            if (!content.isArray() || content.isEmpty()) return null;
            var combined = new StringBuilder();
            for (var part : content) {
                if (!OpenAiChatJson.textEquals(part.path("type"), "text")
                        || !part.path("text").isTextual()) return null;
                var text = part.path("text").textValue();
                if (text.length() + combined.length() + (combined.isEmpty() ? 0 : 1) > MAX_QUERY_LENGTH) return null;
                if (!combined.isEmpty()) combined.append('\n');
                combined.append(text);
            }
            var text = combined.toString();
            return validText(text, MAX_QUERY_LENGTH) ? text : null;
        }
        return null;
    }

    static Rank rank(Settings settings, List<LlmRegistry.Route> routes, GatewayResponse response) {
        if (response == null || response.streaming() || response.status() != 200) return null;
        var body = OpenAiChatJson.object(response.body());
        if (body == null || !OpenAiChatJson.textEquals(body.path("object"), "list")) return null;
        var data = body.path("data");
        if (!data.isArray() || data.size() != settings.examples().size() + 1) return null;
        var query = OpenAiEmbeddings.normalizedVector(data.get(0), 0, 0);
        if (query == null) return null;
        LlmRegistry.Route best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < settings.examples().size(); i++) {
            var example = OpenAiEmbeddings.normalizedVector(data.get(i + 1), i + 1, query.length);
            if (example == null) return null;
            double score = OpenAiEmbeddings.cosine(query, example);
            var rule = settings.examples().get(i);
            var target = target(rule.providerId(), routes);
            double threshold = rule.threshold() == null ? settings.threshold() : rule.threshold();
            if (target != null && score >= threshold && score > bestScore) {
                best = target;
                bestScore = score;
            }
        }
        return new Rank(best);
    }

    private static LlmRegistry.Route defaultRoute(Settings settings, List<LlmRegistry.Route> routes) {
        var route = target(settings.defaultProviderId(), routes);
        if (route == null) throw unavailableTarget();
        return route;
    }

    private static LlmRegistry.Route target(String providerId, List<LlmRegistry.Route> routes) {
        if (routes.isEmpty()) return null;
        var alias = routes.getFirst();
        for (var route : routes) {
            if (providerId.equals(route.providerId())
                    && alias.teamId().equals(route.teamId())
                    && alias.alias().equals(route.alias())
                    && alias.modelId().equals(route.modelId())
                    && (route.health() == null || !route.health().phase().blocked())) return route;
        }
        return null;
    }

    static boolean validId(String text) {
        return text != null && text.matches("[A-Za-z0-9_-]{1,36}");
    }

    static boolean validText(String text, int limit) {
        return text != null
                && text.length() <= limit
                && !text.isBlank()
                && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }

    private static String requiredText(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isTextual()) throw invalidSettings();
        return value.textValue();
    }

    private static IllegalArgumentException invalidSettings() {
        return new IllegalArgumentException("Invalid semantic routing settings.");
    }

    private static Failure unavailableTarget() {
        return new Failure(
                503,
                "server_error",
                "semantic_routing_target_unavailable",
                null,
                "The configured semantic routing target is temporarily unavailable.");
    }
}
