package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction;
import static icu.funkye.clever.llm.LlmChatGuardrails.InputMessages;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode;

/** Bounded external inspection of already-projected inference text. */
public final class LlmExternalChatInspector {
    static final int MAX_IN_FLIGHT = 16;
    static final int MAX_TEXT_FIELDS = 16;
    static final int MAX_TEXT_UNITS = 16 * 1024;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final int MAX_SPANS = 128;
    private static final int MAX_ENTITIES = 32;
    private static final String MODERATION_ENDPOINT = "https://api.openai.com/v1/moderations";
    private static final String LAKERA_PATH = "/v2/guard";
    private static final String LAKERA_ENDPOINT = "https://api.lakera.ai" + LAKERA_PATH;
    private static final String MODERATION_MODEL = "omni-moderation-latest";
    private static final Pattern LAKERA_PROJECT = Pattern.compile("project-[A-Za-z0-9_-]{1,120}");
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2}");
    private static final Pattern ENTITY = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/-]++=*+");
    private static final ObjectReader READER = OpenAiChatJson.JSON
            .readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final Set<String> PRESIDIO_FIELDS =
            Set.of("endpoint", "direction", "mode", "action", "language", "entities", "timeout_ms", "input_messages");

    private static final Set<String> MODERATION_FIELDS =
            Set.of("backend", "direction", "mode", "action", "timeout_ms", "fail_open", "input_messages");

    private static final Set<String> LAKERA_FIELDS = Set.of(
            "backend",
            "direction",
            "mode",
            "action",
            "timeout_ms",
            "fail_open",
            "input_messages",
            "output_fail_open",
            "project_id",
            "lakera_base_url",
            "mask_pii");

    public enum Backend {
        PRESIDIO(null),
        PRESIDIO_PIPELINE(null),
        OPENAI_MODERATION(MODERATION_ENDPOINT),
        LAKERA(LAKERA_ENDPOINT),
        AZURE_CONTENT_SAFETY(null),
        AZURE_CONTENT_SAFETY_TEXT_MODERATION(null),
        ALIYUN_TEXT_MODERATION(null),
        ALIYUN_AI_GUARDRAIL(null),
        BEDROCK(null),
        CUSTOM(null);

        private final String fixedEndpoint;

        Backend(String fixedEndpoint) {
            this.fixedEndpoint = fixedEndpoint;
        }
    }

    public record Config(
            String endpoint,
            Direction direction,
            Mode mode,
            Action action,
            String language,
            List<String> entities,
            int timeoutMs,
            InputMessages inputMessages,
            Backend backend,
            boolean failOpen,
            boolean outputFailOpen,
            String projectId,
            LlmScreeningService service) {
        public Config(
                String endpoint,
                Direction direction,
                Mode mode,
                Action action,
                String language,
                List<String> entities,
                int timeoutMs,
                InputMessages inputMessages,
                Backend backend,
                boolean failOpen,
                boolean outputFailOpen,
                String projectId) {
            this(
                    endpoint,
                    direction,
                    mode,
                    action,
                    language,
                    entities,
                    timeoutMs,
                    inputMessages,
                    backend,
                    failOpen,
                    outputFailOpen,
                    projectId,
                    null);
        }

        public Config(
                String endpoint,
                Direction direction,
                Mode mode,
                Action action,
                String language,
                List<String> entities,
                int timeoutMs,
                InputMessages inputMessages,
                Backend backend,
                boolean failOpen,
                boolean outputFailOpen) {
            this(
                    endpoint,
                    direction,
                    mode,
                    action,
                    language,
                    entities,
                    timeoutMs,
                    inputMessages,
                    backend,
                    failOpen,
                    outputFailOpen,
                    null);
        }

        public Config(
                String endpoint,
                Direction direction,
                Mode mode,
                Action action,
                String language,
                List<String> entities,
                int timeoutMs,
                InputMessages inputMessages,
                Backend backend,
                boolean failOpen) {
            this(
                    endpoint,
                    direction,
                    mode,
                    action,
                    language,
                    entities,
                    timeoutMs,
                    inputMessages,
                    backend,
                    failOpen,
                    false);
        }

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

        public Config(
                String endpoint,
                Direction direction,
                Mode mode,
                Action action,
                String language,
                List<String> entities,
                int timeoutMs,
                InputMessages inputMessages) {
            this(
                    endpoint,
                    direction,
                    mode,
                    action,
                    language,
                    entities,
                    timeoutMs,
                    inputMessages,
                    Backend.PRESIDIO,
                    false);
        }

        public Config {
            if (direction == null
                    || mode == null
                    || action == null
                    || inputMessages == null
                    || backend == null
                    || timeoutMs < 50
                    || timeoutMs > (service == null ? 2000 : 5000)) throw invalidConfig();
            if (projectId != null
                    && (backend != Backend.LAKERA
                            || !LAKERA_PROJECT.matcher(projectId).matches())) throw invalidConfig();
            if (outputFailOpen && (service == null && backend != Backend.LAKERA || direction == Direction.INPUT))
                throw invalidConfig();
            if (service != null) {
                if (backend != service.backend()
                        || !service.endpoint().equals(endpoint)
                        || language != null
                        || !List.of().equals(entities)
                        || action == Action.REDACT && !service.supportsRedaction()
                        || direction == Direction.OUTPUT && (failOpen || inputMessages != InputMessages.ALL))
                    throw invalidConfig();
            } else if (backend.fixedEndpoint != null) {
                if (backend == Backend.LAKERA) {
                    if (endpoint == null
                            || !endpoint.endsWith(LAKERA_PATH)
                            || endpoint.length() > 2048
                            || !LlmScreeningService.httpsBase(lakeraBase(endpoint))
                                    .equals(lakeraBase(endpoint))) throw invalidConfig();
                }
                if (backend != Backend.LAKERA && !backend.fixedEndpoint.equals(endpoint)
                        || backend == Backend.OPENAI_MODERATION && direction != Direction.INPUT
                        || direction == Direction.OUTPUT && (failOpen || inputMessages != InputMessages.ALL)
                        || backend != Backend.LAKERA && action != Action.BLOCK
                        || language != null
                        || !List.of().equals(entities)) throw invalidConfig();
            } else {
                if (backend != Backend.PRESIDIO) throw invalidConfig();
                validateEndpoint(endpoint);
                if (failOpen
                        || language == null
                        || !LANGUAGE.matcher(language).matches()
                        || entities == null
                        || entities.isEmpty()
                        || entities.size() > MAX_ENTITIES) throw invalidConfig();
                var unique = new HashSet<String>();
                for (var entity : entities) {
                    if (entity == null || !ENTITY.matcher(entity).matches() || !unique.add(entity))
                        throw invalidConfig();
                }
            }
            entities = List.copyOf(entities);
        }

        private static String lakeraBase(String endpoint) {
            return endpoint.substring(0, endpoint.length() - LAKERA_PATH.length());
        }

        // Preserve the exact context of every existing unscoped credential. A project-specific
        // binding cannot be mistaken for an HTTPS endpoint supplied by another inspector.
        public String credentialScope() {
            if (backend == Backend.LAKERA && usesOperatorEndpoint())
                return "lakera:" + endpoint + ":" + Objects.toString(projectId, "");
            if (service instanceof LlmScreeningService.Presidio pipeline)
                return wire(backend) + ":" + endpoint.length() + ":" + endpoint + pipeline.anonymizerEndpoint();
            if (service != null) return wire(backend) + ":" + endpoint;
            return projectId == null ? endpoint : "lakera-project:" + projectId + ":" + endpoint;
        }

        boolean usesOperatorEndpoint() {
            return backend == Backend.PRESIDIO
                    || backend == Backend.PRESIDIO_PIPELINE
                    || backend == Backend.CUSTOM
                    || backend == Backend.LAKERA && !LAKERA_ENDPOINT.equals(endpoint)
                    || backend == Backend.OPENAI_MODERATION && !MODERATION_ENDPOINT.equals(endpoint);
        }

        public boolean requiresCredential() {
            return backend != Backend.PRESIDIO && backend != Backend.PRESIDIO_PIPELINE;
        }

        public static Config parse(JsonNode input) {
            if (input == null || !input.isObject()) throw invalidConfig();
            var timeout = input.path("timeout_ms");
            if (!timeout.isIntegralNumber() || !timeout.canConvertToInt()) throw invalidConfig();
            var window = input.has("input_messages")
                    ? wireValue(input, "input_messages", InputMessages.values())
                    : InputMessages.ALL;
            if (input.has("backend")) {
                var backend = wireValue(input, "backend", Backend.values());
                var fields = backend == Backend.LAKERA ? LAKERA_FIELDS : MODERATION_FIELDS;
                // The nested option explicitly opts in. Keep existing fixed-origin input policies unchanged.
                var service =
                        backend.fixedEndpoint == null || backend == Backend.OPENAI_MODERATION && input.has("moderation")
                                ? LlmScreeningService.parse(backend, input)
                                : null;
                if (service == null && !fields.containsAll(input.propertyNames())) throw invalidConfig();
                var project = input.get("project_id");
                if (project != null && !project.isTextual()) throw invalidConfig();
                var direction = wireValue(input, "direction", Direction.values());
                if (direction == Direction.OUTPUT && (input.has("input_messages") || input.has("fail_open")))
                    throw invalidConfig();
                if (direction == Direction.INPUT && input.has("output_fail_open")) throw invalidConfig();
                var action = wireValue(input, "action", Action.values());
                if (backend == Backend.LAKERA
                        && (input.has("mask_pii") != (action == Action.REDACT)
                                || input.has("mask_pii") && !optionalBoolean(input, "mask_pii"))) throw invalidConfig();
                var endpoint = service == null ? backend.fixedEndpoint : service.endpoint();
                if (backend == Backend.LAKERA && input.has("lakera_base_url"))
                    endpoint = LlmScreeningService.httpsBase(string(input, "lakera_base_url")) + LAKERA_PATH;
                return new Config(
                        endpoint,
                        direction,
                        wireValue(input, "mode", Mode.values()),
                        action,
                        null,
                        List.of(),
                        timeout.intValue(),
                        window,
                        backend,
                        optionalBoolean(input, "fail_open"),
                        optionalBoolean(input, "output_fail_open"),
                        project == null ? null : project.textValue(),
                        service);
            }
            if (!PRESIDIO_FIELDS.containsAll(input.propertyNames())) throw invalidConfig();
            var entities = input.path("entities");
            if (!entities.isArray() || entities.isEmpty() || entities.size() > MAX_ENTITIES) throw invalidConfig();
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
                    window);
        }

        private static boolean optionalBoolean(JsonNode input, String key) {
            var value = input.get(key);
            if (value == null) return false;
            if (!value.isBoolean()) throw invalidConfig();
            return value.booleanValue();
        }

        public ObjectNode toJson() {
            var node = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("direction", wire(direction))
                    .put("mode", wire(mode))
                    .put("action", wire(action))
                    .put("timeout_ms", timeoutMs);
            if (inputMessages != InputMessages.ALL) node.put("input_messages", wire(inputMessages));
            if (backend != Backend.PRESIDIO) {
                node.put("backend", wire(backend));
                if (service != null) service.writeTo(node);
                if (projectId != null) node.put("project_id", projectId);
                if (backend == Backend.LAKERA && usesOperatorEndpoint())
                    node.put("lakera_base_url", lakeraBase(endpoint));
                if (backend == Backend.LAKERA && action == Action.REDACT) node.put("mask_pii", true);
                if (direction != Direction.OUTPUT) node.put("fail_open", failOpen);
                if (direction != Direction.INPUT) node.put("output_fail_open", outputFailOpen);
                return node;
            }
            node.put("endpoint", endpoint).put("language", language);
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
    private final String moderationEndpoint;
    private final String lakeraEndpoint;
    private final URI loopbackOrigin;

    public LlmExternalChatInspector(ApacheLlmTransport http, UpstreamTargetPolicy targets) {
        this(http, targets, URI.create(MODERATION_ENDPOINT));
    }

    // Package-local test injection for the legacy default origins.
    LlmExternalChatInspector(ApacheLlmTransport http, UpstreamTargetPolicy targets, URI moderationEndpoint) {
        this(http, targets, moderationEndpoint, URI.create(LAKERA_ENDPOINT));
    }

    LlmExternalChatInspector(
            ApacheLlmTransport http, UpstreamTargetPolicy targets, URI moderationEndpoint, URI lakeraEndpoint) {
        this(http, targets, moderationEndpoint, lakeraEndpoint, null);
    }

    // Only a loopback origin may replace the host in wire tests. The adapter still supplies the path and query.
    LlmExternalChatInspector(
            ApacheLlmTransport http,
            UpstreamTargetPolicy targets,
            URI moderationEndpoint,
            URI lakeraEndpoint,
            URI loopbackOrigin) {
        if (loopbackOrigin != null && !loopbackOrigin.toString().matches("http://127[.]0[.]0[.]1:[0-9]{1,5}"))
            throw invalidConfig();
        this.loopbackOrigin = loopbackOrigin;
        this.http = Objects.requireNonNull(http);
        this.targets = Objects.requireNonNull(targets);
        this.moderationEndpoint = testableEndpoint(moderationEndpoint, MODERATION_ENDPOINT);
        this.lakeraEndpoint = testableEndpoint(lakeraEndpoint, LAKERA_ENDPOINT);
    }

    private static String testableEndpoint(URI endpoint, String fixed) {
        if (!fixed.equals(endpoint.toString())
                && !("http".equals(endpoint.getScheme())
                        && "127.0.0.1".equals(endpoint.getHost())
                        && endpoint.getUserInfo() == null
                        && endpoint.getRawQuery() == null
                        && endpoint.getRawFragment() == null
                        && URI.create(fixed).getRawPath().equals(endpoint.getRawPath()))) throw invalidConfig();
        return endpoint.toString();
    }

    public static void validateCredential(String credential) {
        if (credential != null
                && (credential.length() > 8192 || !BEARER.matcher(credential).matches()))
            throw new IllegalArgumentException("Invalid external Chat inspector credential.");
    }

    List<BitSet> inspect(
            Direction direction,
            Config config,
            String credential,
            List<String> texts,
            long deadline,
            RequestAbortSignal abort,
            BeforeDispatch check) {
        return review(direction, config, credential, texts, deadline, abort, check)
                .spans();
    }

    LlmScreeningResult review(
            Direction direction,
            Config config,
            String credential,
            List<String> texts,
            long deadline,
            RequestAbortSignal abort,
            BeforeDispatch check) {
        return review(direction, config, credential, texts, deadline, abort, check, null);
    }

    LlmScreeningResult review(
            Direction direction,
            Config config,
            String credential,
            List<String> texts,
            long deadline,
            RequestAbortSignal abort,
            BeforeDispatch check,
            String requestedModel) {
        if (texts.isEmpty()) return LlmScreeningResult.masks(List.of());
        long now = System.nanoTime();
        long budget = Math.min(deadline - now, TimeUnit.MILLISECONDS.toNanos(config.timeoutMs()));
        if (budget <= 0 || abort.isAborted() || !inFlight.tryAcquire()) throw new Unavailable();
        var phase = new InspectionPhase(
                now + budget, abort, new CompletableFuture<>(), new AtomicBoolean(), new AtomicBoolean());
        var task = new FutureTask<>(
                () -> inspectFields(direction, config, credential, texts, phase, check, requestedModel));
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
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof AuthorizationCheckFailed denied) throw denied.response;
            throw phase.failure(deadline);
        } catch (Exception failure) {
            // Policy, DNS, authorization and transport errors may contain operator values.
            throw phase.failure(deadline);
        } finally {
            cancel.run();
        }
    }

    private LlmScreeningResult inspectFields(
            Direction direction,
            Config config,
            String credential,
            List<String> texts,
            InspectionPhase phase,
            BeforeDispatch check,
            String requestedModel)
            throws Exception {
        phase.remaining();
        validateTexts(texts);
        if (credential != null) LlmScreeningClient.validateCredential(config.service(), credential);
        if (config.requiresCredential() || config.service() != null) {
            if (config.requiresCredential() && credential == null) throw new Unavailable();
            if (config.service() != null) {
                return LlmScreeningClient.inspect(
                        config.service(), direction, credential, texts, requestedModel, (url, headers, body, type) -> {
                            phase.authorizedModeration().set(false);
                            phase.remaining();
                            var uri = URI.create(url);
                            var endpoint = loopbackOrigin == null
                                    ? uri
                                    : loopbackOrigin.resolve(uri.getRawPath()
                                            + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
                            var target = targets.validate(endpoint.toString());
                            var request = new ApacheLlmTransport.Request(target, headers, body, type);
                            checkModerationAuthority(phase, check);
                            var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
                            checkModerationAuthority(phase, check);
                            var result = responseJson(response);
                            if (config.backend() == Backend.PRESIDIO_PIPELINE
                                    && config.endpoint().equals(url)) {
                                if (!result.isArray()) throw new Unavailable();
                                if (!result.isEmpty()) phase.finding().set(true);
                            } else if (!result.isObject()) throw new Unavailable();
                            return result;
                        });
            }
            if (config.backend() == Backend.LAKERA) return lakera(direction, config, credential, texts, phase, check);
            return LlmScreeningResult.masks(moderate(credential, texts, phase, check));
        }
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
            checkAuthority(check);
            var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
            phase.remaining();
            try {
                results.add(spans(response, config, text));
            } catch (Exception invalid) {
                // A policy change must take precedence over an invalid analyzer response.
                checkAuthority(check);
                throw invalid;
            }
        }
        phase.remaining();
        checkAuthority(check);
        phase.remaining();
        return LlmScreeningResult.masks(results);
    }

    static JsonNode readJson(String value) {
        return READER.readValue(value);
    }

    private LlmScreeningResult lakera(
            Direction direction,
            Config config,
            String credential,
            List<String> texts,
            InspectionPhase phase,
            BeforeDispatch check)
            throws Exception {
        var payload = OpenAiChatJson.JSON.createObjectNode();
        if (config.projectId() != null) payload.put("project_id", config.projectId());
        var role = direction == Direction.OUTPUT ? "assistant" : "user";
        var messages = payload.putArray("messages");
        boolean masking = config.action() == Action.REDACT;
        if (masking) {
            payload.put("payload", true).put("breakdown", true);
            for (String text : texts) messages.addObject().put("role", role).put("content", text);
        } else {
            // The default policy keeps one verdict across field boundaries.
            var content = String.join("\n", texts);
            if (content.length() > MAX_TEXT_UNITS) throw new Unavailable();
            messages.addObject().put("role", role).put("content", content);
        }
        var endpoint = config.usesOperatorEndpoint() ? config.endpoint() : lakeraEndpoint;
        if (config.usesOperatorEndpoint() && loopbackOrigin != null)
            endpoint = loopbackOrigin.resolve(URI.create(endpoint).getRawPath()).toString();
        var parsed = sendModeration(endpoint, credential, payload, phase, check);
        var flagged = parsed.path("flagged");
        if (!flagged.isBoolean()) throw new Unavailable();
        if (!flagged.booleanValue() && parsed.has("error")) throw new Unavailable();
        if (masking && flagged.booleanValue()) return LakeraMask.apply(parsed, texts);
        return LlmScreeningResult.verdict(texts, flagged.booleanValue());
    }

    private JsonNode sendModeration(
            String endpoint, String credential, ObjectNode payload, InspectionPhase phase, BeforeDispatch check)
            throws Exception {
        var target = targets.validate(endpoint);
        var request = new ApacheLlmTransport.Request(
                target,
                Map.of("Accept", "application/json", "Authorization", "Bearer " + credential),
                OpenAiChatJson.JSON.writeValueAsBytes(payload));
        checkModerationAuthority(phase, check);
        var response = http.send(request, phase.remaining(), MAX_RESPONSE_BYTES, phase);
        checkModerationAuthority(phase, check);
        return responseJson(response);
    }

    private List<BitSet> moderate(String credential, List<String> texts, InspectionPhase phase, BeforeDispatch check)
            throws Exception {
        var payload = OpenAiChatJson.JSON.createObjectNode().put("model", MODERATION_MODEL);
        if (texts.size() == 1) payload.put("input", texts.getFirst());
        else texts.forEach(payload.putArray("input")::add);
        var parsed = sendModeration(moderationEndpoint, credential, payload, phase, check);
        var verdicts = parsed == null ? null : parsed.get("results");
        if (parsed == null
                || !parsed.isObject()
                || verdicts == null
                || !verdicts.isArray()
                || verdicts.size() != texts.size()) throw new Unavailable();
        var results = new ArrayList<BitSet>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            var verdict = verdicts.get(i);
            var flagged = verdict.get("flagged");
            if (!verdict.isObject() || flagged == null || !flagged.isBoolean()) throw new Unavailable();
            results.add(decision(texts.get(i), flagged.booleanValue()));
        }
        return results;
    }

    static BitSet decision(String text, boolean flagged) {
        var decision = new BitSet();
        if (flagged) decision.set(0, text.length());
        return decision;
    }

    private static void checkAuthority(BeforeDispatch check) throws Exception {
        try {
            check.run();
        } catch (LlmCallerAccess.Denied | LlmRegistry.Conflict | OpenAiApi.Failure stale) {
            throw new AuthorizationCheckFailed(stale);
        } catch (AuthenticationException stale) {
            throw new AuthorizationCheckFailed(new OpenAiApi.Failure(
                    401, "authentication_error", "invalid_api_key", null, "A valid Clever API token is required."));
        }
    }

    private static void checkModerationAuthority(InspectionPhase phase, BeforeDispatch check) {
        phase.authorizedModeration().set(false);
        phase.remaining();
        try {
            checkAuthority(check);
        } catch (AuthorizationCheckFailed stale) {
            throw stale;
        } catch (Exception unavailable) {
            throw new AuthorizationCheckFailed(new OpenAiApi.Failure(
                    503, "server_error", "service_unavailable", null, "Guardrail authorization is unavailable."));
        }
        phase.remaining();
        phase.authorizedModeration().set(true);
    }

    private static final class AuthorizationCheckFailed extends RuntimeException {
        private final RuntimeException response;

        private AuthorizationCheckFailed(RuntimeException response) {
            super(null, null, false, false);
            this.response = response;
        }
    }

    private record InspectionPhase(
            long deadline,
            RequestAbortSignal request,
            CompletableFuture<Void> cancelled,
            AtomicBoolean authorizedModeration,
            AtomicBoolean finding)
            implements RequestAbortSignal {
        @Override
        public boolean isAborted() {
            return cancelled.isDone() || request.isAborted() || deadline - System.nanoTime() <= 0;
        }

        @Override
        public CompletionStage<Void> whenAborted() {
            return cancelled.minimalCompletionStage();
        }

        Unavailable failure(long requestDeadline) {
            // Failure bypass is only for a remote service error after authorization.
            // It must never turn caller cancellation or a spent request budget into permission.
            return new Unavailable(authorizedModeration.get()
                    && !finding.get()
                    && !request.isAborted()
                    && requestDeadline - System.nanoTime() > 0);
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

    private static JsonNode responseJson(ApacheLlmTransport.Response response) throws Exception {
        var types = response.headers().allValues("content-type");
        if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw new Unavailable();
        try (var reader =
                new InputStreamReader(new ByteArrayInputStream(response.body()), StandardCharsets.UTF_8.newDecoder())) {
            return READER.readValue(reader);
        }
    }

    private static BitSet spans(ApacheLlmTransport.Response response, Config config, String text) throws Exception {
        var result = responseJson(response);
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
        private final boolean failOpenAllowed;

        Unavailable() {
            this(false);
        }

        Unavailable(boolean failOpenAllowed) {
            super(null, null, false, false);
            this.failOpenAllowed = failOpenAllowed;
        }

        boolean failOpenAllowed() {
            return failOpenAllowed;
        }
    }
}
