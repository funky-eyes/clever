package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction;
import static icu.funkye.clever.llm.LlmChatGuardrails.InputMessages;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode;

/** Bounded Presidio Analyzer HTTP client for already-projected Chat text. */
public final class LlmExternalChatInspector {
    static final int MAX_IN_FLIGHT = 16;
    static final int MAX_TEXT_FIELDS = 16;
    static final int MAX_TEXT_UNITS = 16 * 1024;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_SPANS = 128;
    private static final int MAX_ENTITIES = 32;
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2}");
    private static final Pattern ENTITY = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/-]++=*+");
    private static final ObjectReader READER = OpenAiChatJson.JSON
            .readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> FIELDS =
            Set.of("endpoint", "direction", "mode", "action", "language", "entities", "timeout_ms");
    private static final Set<String> FIELDS_WITH_INPUT_MESSAGES =
            Set.of("endpoint", "direction", "mode", "action", "language", "entities", "timeout_ms", "input_messages");

    public record Config(
            String endpoint,
            Direction direction,
            Mode mode,
            Action action,
            String language,
            List<String> entities,
            int timeoutMs,
            InputMessages inputMessages) {
        public Config(
                String endpoint,
                Direction direction,
                Mode mode,
                Action action,
                String language,
                List<String> entities,
                int timeoutMs) {
            this(endpoint, direction, mode, action, language, entities, timeoutMs, InputMessages.ALL);
        }

        public Config {
            validateEndpoint(endpoint);
            if (direction == null
                    || mode == null
                    || action == null
                    || inputMessages == null
                    || language == null
                    || !LANGUAGE.matcher(language).matches()
                    || entities == null
                    || entities.isEmpty()
                    || entities.size() > MAX_ENTITIES
                    || timeoutMs < 50
                    || timeoutMs > 2000) throw invalidConfig();
            var unique = new HashSet<String>();
            for (var entity : entities) {
                if (entity == null || !ENTITY.matcher(entity).matches() || !unique.add(entity)) throw invalidConfig();
            }
            entities = List.copyOf(entities);
        }

        public static Config parse(JsonNode input) {
            if (input == null
                    || !input.isObject()
                    || !(input.propertyNames().equals(FIELDS)
                            || input.propertyNames().equals(FIELDS_WITH_INPUT_MESSAGES))) throw invalidConfig();
            var entities = input.path("entities");
            var timeout = input.path("timeout_ms");
            if (!entities.isArray()
                    || entities.isEmpty()
                    || entities.size() > MAX_ENTITIES
                    || !timeout.isIntegralNumber()
                    || !timeout.canConvertToInt()) throw invalidConfig();
            var names = new ArrayList<String>(entities.size());
            for (var entity : entities) {
                if (!entity.isString()) throw invalidConfig();
                names.add(entity.stringValue());
            }
            return new Config(
                    string(input, "endpoint"),
                    wireValue(input, "direction", Direction.values()),
                    wireValue(input, "mode", Mode.values()),
                    wireValue(input, "action", Action.values()),
                    string(input, "language"),
                    names,
                    timeout.intValue(),
                    LlmChatGuardrails.readInputMessages(input.get("input_messages")));
        }

        public ObjectNode toJson() {
            var node = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("endpoint", endpoint)
                    .put("direction", wire(direction))
                    .put("mode", wire(mode))
                    .put("action", wire(action))
                    .put("language", language)
                    .put("timeout_ms", timeoutMs)
                    .put("input_messages", wire(inputMessages));
            var array = node.putArray("entities");
            entities.forEach(array::add);
            return node;
        }

        boolean applies(Direction phase) {
            return direction == phase || direction == Direction.BOTH;
        }
    }

    @FunctionalInterface
    public interface BeforeDispatch {
        void run() throws Exception;
    }

    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
    private final ApacheLlmTransport http;
    private final UpstreamTargetPolicy targets;

    public LlmExternalChatInspector(ApacheLlmTransport http, UpstreamTargetPolicy targets) {
        this.http = Objects.requireNonNull(http);
        this.targets = Objects.requireNonNull(targets);
    }

    public static void validateCredential(String credential) {
        if (credential != null
                && (credential.length() > 8192 || !BEARER.matcher(credential).matches()))
            throw new IllegalArgumentException("Invalid external Chat inspector credential.");
    }

    List<BitSet> inspect(
            Config config,
            String credential,
            List<String> texts,
            long deadline,
            RequestAbortSignal abort,
            BeforeDispatch check) {
        if (texts.isEmpty()) return List.of();
        long now = System.nanoTime();
        long budget = Math.min(deadline - now, TimeUnit.MILLISECONDS.toNanos(config.timeoutMs()));
        if (budget <= 0 || abort.isAborted() || !inFlight.tryAcquire()) throw new Unavailable();
        var phase = new InspectionPhase(now + budget, abort, new CompletableFuture<>());
        var task = new FutureTask<>(() -> inspectFields(config, credential, texts, phase, check));
        try {
            Thread.startVirtualThread(() -> {
                try {
                    task.run();
                } finally {
                    // A timed-out resolver or authorization call can remain blocked despite interruption.
                    inFlight.release();
                }
            });
        } catch (RuntimeException failure) {
            inFlight.release();
            throw new Unavailable();
        } catch (Error failure) {
            inFlight.release();
            throw failure;
        }

        Runnable cancel = () -> {
            phase.cancelled().complete(null);
            task.cancel(true);
        };
        try {
            if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(cancel);
            var result = task.get(phase.remaining().toNanos(), TimeUnit.NANOSECONDS);
            phase.remaining();
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (Exception failure) {
            // Policy, DNS, authorization and transport errors may contain operator values.
            throw new Unavailable();
        } finally {
            cancel.run();
        }
    }

    private List<BitSet> inspectFields(
            Config config, String credential, List<String> texts, InspectionPhase phase, BeforeDispatch check)
            throws Exception {
        phase.remaining();
        validateCredential(credential);
        validateTexts(texts);
        var results = new ArrayList<BitSet>(texts.size());
        for (var text : texts) {
            phase.remaining();
            var target = targets.validate(config.endpoint());
            var headers = credential == null
                    ? Map.of("Accept", "application/json")
                    : Map.of("Accept", "application/json", "Authorization", "Bearer " + credential);
            var payload =
                    OpenAiChatJson.JSON.createObjectNode().put("text", text).put("language", config.language());
            var entities = payload.putArray("entities");
            config.entities().forEach(entities::add);
            var request =
                    new ApacheLlmTransport.Request(target, headers, OpenAiChatJson.JSON.writeValueAsBytes(payload));
            phase.remaining();
            check.run();
            var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
            phase.remaining();
            results.add(spans(response, config, text));
        }
        phase.remaining();
        check.run();
        phase.remaining();
        return results;
    }

    private record InspectionPhase(long deadline, RequestAbortSignal request, CompletableFuture<Void> cancelled)
            implements RequestAbortSignal {
        @Override
        public boolean isAborted() {
            return cancelled.isDone() || request.isAborted() || deadline - System.nanoTime() <= 0;
        }

        @Override
        public CompletionStage<Void> whenAborted() {
            return cancelled.minimalCompletionStage();
        }

        Duration remaining() {
            long nanos = deadline - System.nanoTime();
            if (nanos <= 0 || isAborted() || Thread.currentThread().isInterrupted()) throw new Unavailable();
            return Duration.ofNanos(nanos);
        }
    }

    private static void validateTexts(List<String> texts) {
        if (texts.size() > MAX_TEXT_FIELDS) throw new Unavailable();
        int remaining = MAX_TEXT_UNITS;
        var encoder = StandardCharsets.UTF_8.newEncoder();
        for (var text : texts) {
            if (text.isEmpty() || text.length() > remaining || !encoder.canEncode(text)) throw new Unavailable();
            remaining -= text.length();
        }
    }

    private static BitSet spans(ApacheLlmTransport.Response response, Config config, String text) throws Exception {
        var types = response.headers().allValues("content-type");
        if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Unavailable();
        JsonNode result;
        try (var reader =
                new InputStreamReader(new ByteArrayInputStream(response.body()), StandardCharsets.UTF_8.newDecoder())) {
            result = READER.readValue(reader);
        }
        if (result == null || !result.isArray() || result.size() > MAX_SPANS) throw new Unavailable();

        // Presidio reports Python string offsets. Preserve UTF-16 surrogate pairs when applying them in Java.
        int codePoints = text.codePointCount(0, text.length());
        var masks = new BitSet();
        for (var hit : result) {
            var entity = hit.path("entity_type");
            var score = hit.path("score");
            var start = hit.path("start");
            var end = hit.path("end");
            if (!hit.isObject()
                    || !entity.isString()
                    || !config.entities().contains(entity.stringValue())
                    || !score.isNumber()
                    || score.decimalValue().signum() < 0
                    || score.decimalValue().compareTo(BigDecimal.ONE) > 0
                    || !start.isIntegralNumber()
                    || !start.canConvertToInt()
                    || !end.isIntegralNumber()
                    || !end.canConvertToInt()
                    || start.intValue() < 0
                    || end.intValue() <= start.intValue()
                    || end.intValue() > codePoints) throw new Unavailable();
            masks.set(text.offsetByCodePoints(0, start.intValue()), text.offsetByCodePoints(0, end.intValue()));
        }
        return masks;
    }

    private static void validateEndpoint(String endpoint) {
        if (endpoint == null || endpoint.length() > 2048) throw invalidConfig();
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw invalidConfig();
        }
        String scheme = uri.getScheme();
        if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65_535
                || !uri.getRawPath().endsWith("/analyze")
                || !uri.getRawPath().equals(uri.normalize().getRawPath())) throw invalidConfig();
    }

    private static String string(JsonNode input, String field) {
        var value = input.path(field);
        if (!value.isString()) throw invalidConfig();
        return value.stringValue();
    }

    private static <E extends Enum<E>> E wireValue(JsonNode input, String field, E[] options) {
        String value = string(input, field);
        for (var option : options) {
            if (wire(option).equals(value)) return option;
        }
        throw invalidConfig();
    }

    private static String wire(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static IllegalArgumentException invalidConfig() {
        return new IllegalArgumentException("Invalid external Chat inspector configuration.");
    }

    static final class Unavailable extends RuntimeException {
        Unavailable() {
            super(null, null, false, false);
        }
    }
}
