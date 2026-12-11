package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction;
import static icu.funkye.clever.llm.LlmChatGuardrails.InputMessages;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode;

/** Deny/allow example classification through the caller's authorized embedding alias. */
final class LlmSemanticGuardrail {
    static final int MAX_TEXT_UNITS = 16 * 1024;
    static final int MAX_TEXTS = 16;
    private static final int MAX_EXAMPLES = 8;
    private static final int MAX_EXAMPLE_UNITS = 512;
    private static final Set<String> FIELDS = Set.of(
            "embedding_model_id",
            "direction",
            "mode",
            "input_messages",
            "deny_examples",
            "allow_examples",
            "deny_threshold",
            "allow_threshold",
            "timeout_ms",
            "input_fail_open",
            "output_fail_open");

    private LlmSemanticGuardrail() {}

    enum Decision {
        ALLOW,
        BLOCK,
        UNAVAILABLE
    }

    record Settings(
            String embeddingModelId,
            Direction direction,
            Mode mode,
            InputMessages inputMessages,
            List<String> deny,
            List<String> allow,
            double denyThreshold,
            double allowThreshold,
            int timeoutMs,
            boolean inputFailOpen,
            boolean outputFailOpen) {
        static Settings parse(JsonNode raw) {
            if (!raw.isObject() || !FIELDS.containsAll(raw.propertyNames())) throw invalid();
            var deny = examples(raw.path("deny_examples"));
            var allow = examples(raw.path("allow_examples"));
            if (deny.size() + allow.size() == 0 || deny.size() + allow.size() > MAX_EXAMPLES) throw invalid();
            var timeout = raw.path("timeout_ms");
            if (!timeout.isMissingNode()
                    && (!timeout.isIntegralNumber()
                            || !timeout.canConvertToInt()
                            || timeout.intValue() < 50
                            || timeout.intValue() > 1000)) throw invalid();
            return new Settings(
                    LlmGuardrailBindings.id(raw.path("embedding_model_id")),
                    wire(raw.path("direction"), Direction.values()),
                    wire(raw.path("mode"), Mode.values()),
                    raw.has("input_messages")
                            ? wire(raw.path("input_messages"), InputMessages.values())
                            : InputMessages.ALL,
                    deny,
                    allow,
                    threshold(raw.path("deny_threshold")),
                    threshold(raw.path("allow_threshold")),
                    timeout.asInt(1000),
                    flag(raw.path("input_fail_open")),
                    flag(raw.path("output_fail_open")));
        }

        @Override
        public String toString() {
            return "SemanticGuardrail[direction=" + direction + ", mode=" + mode + "]";
        }

        boolean applies(Direction phase) {
            return direction == phase || direction == Direction.BOTH;
        }

        boolean failsOpen(Direction phase) {
            return mode == Mode.MONITOR || (phase == Direction.INPUT ? inputFailOpen : outputFailOpen);
        }
    }

    private static List<String> examples(JsonNode array) {
        if (array.isMissingNode()) return List.of();
        if (!array.isArray() || array.size() > MAX_EXAMPLES) throw invalid();
        var values = new ArrayList<String>(array.size());
        for (var value : array) {
            String text = value.stringValue("");
            if (text.isBlank()
                    || text.length() > MAX_EXAMPLE_UNITS
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw invalid();
            values.add(text);
        }
        return List.copyOf(values);
    }

    private static double threshold(JsonNode raw) {
        if (raw.isMissingNode()) return 0.85;
        if (!raw.isNumber()) throw invalid();
        double number = raw.doubleValue();
        if (!Double.isFinite(number) || number < 0 || number > 1) throw invalid();
        return number;
    }

    private static boolean flag(JsonNode raw) {
        if (raw.isMissingNode()) return false;
        if (!raw.isBoolean()) throw invalid();
        return raw.booleanValue();
    }

    private static <E extends Enum<E>> E wire(JsonNode raw, E[] options) {
        String text = raw.stringValue("");
        for (E value : options) if (value.name().toLowerCase(Locale.ROOT).equals(text)) return value;
        throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Chat semantic guardrail.");
    }

    static Decision inspect(
            Settings settings,
            List<String> texts,
            LlmSemanticProbe probe,
            LlmCallerAccess.Caller caller,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch recheck) {
        if (texts.isEmpty()) return Decision.ALLOW;
        String team = LlmCallerAccess.singleTeam(caller.teams());
        if (team == null
                || texts.size() > MAX_TEXTS
                || texts.stream().mapToInt(String::length).sum() > MAX_TEXT_UNITS) return Decision.UNAVAILABLE;
        var batch = new ArrayList<String>(settings.deny());
        batch.addAll(settings.allow());
        batch.addAll(texts);
        try {
            var result = probe.inspectBatch(
                    caller,
                    team,
                    settings.embeddingModelId(),
                    batch,
                    UUID.randomUUID().toString(),
                    abort,
                    deadline,
                    TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs()),
                    recheck::run,
                    response -> classify(settings, batch.size(), response));
            return result == null || result.result() == null ? Decision.UNAVAILABLE : result.result();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Decision.UNAVAILABLE;
        }
    }

    static Decision classify(Settings settings, int count, GatewayResponse response) {
        if (response.status() != 200) return Decision.UNAVAILABLE;
        var json = OpenAiChatJson.object(response.body());
        if (json == null || !OpenAiChatJson.textEquals(json.path("object"), "list")) return Decision.UNAVAILABLE;
        var data = json.path("data");
        if (!data.isArray() || data.size() != count) return Decision.UNAVAILABLE;
        var vectors = new double[count][];
        int dimensions = 0;
        for (int i = 0; i < count; i++) {
            vectors[i] = OpenAiEmbeddings.normalizedVector(data.get(i), i, dimensions);
            if (vectors[i] == null) return Decision.UNAVAILABLE;
            dimensions = vectors[i].length;
        }
        int denyCount = settings.deny().size();
        int examples = denyCount + settings.allow().size();
        for (int i = examples; i < count; i++) {
            for (int e = 0; e < denyCount; e++)
                if (OpenAiEmbeddings.cosine(vectors[i], vectors[e]) >= settings.denyThreshold()) return Decision.BLOCK;
            if (examples > denyCount) {
                boolean accepted = false;
                for (int e = denyCount; e < examples && !accepted; e++)
                    accepted = OpenAiEmbeddings.cosine(vectors[i], vectors[e]) >= settings.allowThreshold();
                if (!accepted) return Decision.BLOCK;
            }
        }
        return Decision.ALLOW;
    }
}
