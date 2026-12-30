package icu.funkye.clever.llm;

import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheRemoteMediaClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** OpenAI-compatible LLM data plane. All public model names come from the caller's registry grants. */
public final class OpenAiApi {
    private static final Map<String, String> JSON_HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private static final String REQUEST_ID_HEADER = "x-clever-request-id";
    private final LlmCallerAccess callers;
    private final OpenAiChatAdapter adapter;
    private final LlmTargetSelection targetSelection = new LlmTargetSelection();
    private final LlmChatGuardrails guardrails;
    private final ApacheRemoteMediaClient remoteMedia;
    private final LlmHeadroom headroom;
    private final LlmExactChatCache chatCache;
    private final LlmCacheHeaders cacheHeaders;
    private final boolean exactTextBlocks;
    private final boolean exactJsonObject;
    private final LlmSemanticProbe semanticProbe;
    private final LlmSemanticRouting semanticRouting;
    private final LlmChatEnsemble ensemble;
    private final int maxRequestBytes;
    private final int maxUploadBytes;
    private final LlmResponsesAffinity affinity;
    private final TelemetryTracer telemetry;
    private final SecurityAuditService securityAudit;

    private enum AnthropicAction {
        GENERATE,
        COUNT
    }

    public OpenAiApi(LlmCallerAccess callers, OpenAiChatAdapter adapter, int maxRequestBytes) {
        this(callers, adapter, maxRequestBytes, null);
    }

    public OpenAiApi(
            LlmCallerAccess callers, OpenAiChatAdapter adapter, int maxRequestBytes, SecretCipher secretCipher) {
        this(callers, adapter, maxRequestBytes, secretCipher, TelemetryTracer.disabled());
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry) {
        this(callers, adapter, maxRequestBytes, maxRequestBytes, secretCipher, telemetry);
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry) {
        this(callers, adapter, maxRequestBytes, maxUploadBytes, secretCipher, telemetry, new LlmChatGuardrails());
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails) {
        this(callers, adapter, maxRequestBytes, maxUploadBytes, secretCipher, telemetry, guardrails, null, null);
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails,
            LlmJdbcChatCache sharedCache) {
        this(callers, adapter, maxRequestBytes, maxUploadBytes, secretCipher, telemetry, guardrails, sharedCache, null);
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails,
            ApacheRemoteMediaClient remoteMedia) {
        this(callers, adapter, maxRequestBytes, maxUploadBytes, secretCipher, telemetry, guardrails, null, remoteMedia);
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails,
            LlmJdbcChatCache sharedCache,
            ApacheRemoteMediaClient remoteMedia) {
        this(
                callers,
                adapter,
                maxRequestBytes,
                maxUploadBytes,
                secretCipher,
                telemetry,
                guardrails,
                sharedCache,
                remoteMedia,
                SecurityAuditService.disabled());
    }

    public OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails,
            LlmJdbcChatCache sharedCache,
            ApacheRemoteMediaClient remoteMedia,
            SecurityAuditService securityAudit) {
        this(
                callers,
                adapter,
                maxRequestBytes,
                maxUploadBytes,
                secretCipher,
                telemetry,
                guardrails,
                new LlmExactChatCache(
                        sharedCache,
                        LlmExactChatCache.exactExtendedText(
                                RuntimeSettings.getenv(LlmExactChatCache.EXTENDED_TEXT_SETTING))),
                remoteMedia,
                securityAudit,
                LlmCacheHeaders.configured(RuntimeSettings.getenv(LlmCacheHeaders.SETTING)),
                LlmExactChatCache.exactTextBlocks(RuntimeSettings.getenv(LlmExactChatCache.TEXT_BLOCKS_SETTING)),
                LlmExactChatCache.exactJsonObject(RuntimeSettings.getenv(LlmExactChatCache.JSON_OBJECT_SETTING)));
    }

    OpenAiApi(
            LlmCallerAccess callers,
            OpenAiChatAdapter adapter,
            int maxRequestBytes,
            int maxUploadBytes,
            SecretCipher secretCipher,
            TelemetryTracer telemetry,
            LlmChatGuardrails guardrails,
            LlmExactChatCache chatCache,
            ApacheRemoteMediaClient remoteMedia,
            SecurityAuditService securityAudit,
            LlmCacheHeaders cacheHeaders,
            boolean exactTextBlocks,
            boolean exactJsonObject) {
        this.cacheHeaders = cacheHeaders;
        this.exactTextBlocks = exactTextBlocks;
        this.exactJsonObject = exactJsonObject;
        this.securityAudit = java.util.Objects.requireNonNull(securityAudit);
        this.chatCache = chatCache;
        this.remoteMedia = remoteMedia;
        this.callers = callers;
        this.guardrails = guardrails;
        this.headroom = adapter.headroom(callers.targetPolicy());
        this.semanticProbe = new LlmSemanticProbe(callers, adapter, telemetry);
        this.semanticRouting = new LlmSemanticRouting(semanticProbe);
        this.ensemble = LlmChatEnsemble.withResponseLimit(adapter.maxResponseBytes());
        this.adapter = adapter;
        this.maxRequestBytes = maxRequestBytes;
        this.maxUploadBytes = maxUploadBytes;
        this.telemetry = telemetry;
        this.affinity = secretCipher == null ? null : LlmResponsesAffinity.fromSystem(secretCipher);
    }

    public void register(Router router) {
        register(router, null);
    }

    public void register(Router router, LlmFileStore fileStore) {
        register(router, fileStore, null);
    }

    public void register(Router router, LlmFileStore fileStore, LlmJobStore jobStore) {
        register(router, fileStore, jobStore, null);
    }

    public void register(Router router, LlmFileStore fileStore, LlmJobStore jobStore, UpstreamTargetPolicy targets) {
        register(router, fileStore, jobStore, targets, jobStore);
    }

    public void register(
            Router router,
            LlmFileStore fileStore,
            LlmJobStore jobStore,
            UpstreamTargetPolicy targets,
            LlmJobStore videoStore) {
        LlmUrlRewrites.configure(router, RuntimeSettings.getenv(LlmUrlRewrites.SETTING));
        var nativeOperation = adapter.passthrough(callers, maxUploadBytes, telemetry, guardrails);
        var passthrough = correlated(guarded(request -> nativeOperation.invoke(
                request, new LlmUsageStore.Key(LlmRequestExplanation.current().requestId(), 1))));
        router.get("/v1/passthrough/{alias}", passthrough);
        router.post("/v1/passthrough/{alias}", passthrough);
        router.put("/v1/passthrough/{alias}", passthrough);
        router.patch("/v1/passthrough/{alias}", passthrough);
        router.delete("/v1/passthrough/{alias}", passthrough);
        router.fallback(correlated(guarded(request -> nativeOperation.invokeMounted(
                request, new LlmUsageStore.Key(LlmRequestExplanation.current().requestId(), 1)))));
        router.get("/v1/realtime", guarded(request -> {
            throw new Failure(
                    426,
                    "invalid_request_error",
                    "websocket_required",
                    null,
                    "Realtime requires an HTTP/1.1 WebSocket upgrade.");
        }));
        if (videoStore != null && targets != null)
            registerVideo(router, adapter.videoJobs(callers, videoStore, maxUploadBytes, targets, telemetry));
        if (fileStore != null && jobStore != null) {
            for (var capability : java.util.List.of(LlmRegistry.Capability.BATCH, LlmRegistry.Capability.FINE_TUNING)) {
                var jobs = adapter.jobs(callers, fileStore, jobStore, capability);
                String path = "/v1/" + jobs.path();
                router.post(path, correlated(guarded(request -> jobs.create(request, guardrails))));
                router.get(path, correlated(guarded(jobs::list)));
                router.get(path + "/{id}", correlated(guarded(jobs::get)));
                router.post(path + "/{id}/cancel", correlated(guarded(jobs::cancel)));
                if (capability == LlmRegistry.Capability.FINE_TUNING)
                    router.get(path + "/{id}/events", correlated(guarded(jobs::events)));
            }
        }
        if (fileStore != null) {
            var files = adapter.files(callers, fileStore, maxUploadBytes);
            router.post("/v1/files", correlated(guarded(files::upload)));
            router.get("/v1/files", correlated(guarded(files::list)));
            router.get("/v1/files/{id}", correlated(guarded(files::get)));
            router.get("/v1/files/{id}/content", correlated(guarded(files::content)));
            router.delete("/v1/files/{id}", correlated(guarded(files::delete)));
        }
        router.get("/v1/models", correlated(guarded(this::models)));
        var generateContent = guarded(request -> {
            var parsed = GeminiGenerateContent.parse(request, maxRequestBytes);
            return invoke(parsed.caller(), LlmRegistry.Capability.GEMINI_GENERATE, null, false, parsed, null);
        });
        var gemini = correlated(request -> GeminiGenerateContent.failureResponse(generateContent.handle(request)));
        router.post("/v1beta/models/{action}", gemini);
        router.post("/v1beta1/projects/{project}/locations/{location}/publishers/google/models/{action}", gemini);
        router.post("/v1/models/{action}", gemini);
        if (adapter.usageStore() != null)
            router.get("/v1/request-explanations", correlated(guarded(this::ownExplanation)));
        router.post("/v1/chat/completions", correlated(guarded(this::chat)));
        router.post("/v1/completions", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.COMPLETIONS))));
        router.post("/v1/embeddings", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.EMBEDDINGS))));
        router.post("/v1/audio/speech", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.SPEECH))));
        router.post(
                "/v1/audio/transcriptions",
                correlated(guarded(r -> invoke(r, LlmRegistry.Capability.AUDIO_TRANSCRIPTION))));
        router.post(
                "/v1/audio/translations",
                correlated(guarded(r -> invoke(r, LlmRegistry.Capability.AUDIO_TRANSLATION))));
        router.post(
                "/v1/images/generations", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.IMAGE_GENERATION))));
        router.post("/v1/images/edits", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.IMAGE_EDITING))));
        router.post("/v1/decisions", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.DECISIONS))));
        router.post("/v1/systemone", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.DECISIONS, null, true))));
        router.post("/v1/rerank", correlated(guarded(r -> invoke(r, LlmRegistry.Capability.RERANK))));
        router.post(
                "/v1/responses",
                correlated(guarded(r -> invoke(r, LlmRegistry.Capability.RESPONSES, null, false, null, fileStore))));
        router.post(
                "/v1/messages", correlated(anthropicRoute(r -> anthropic(r, AnthropicAction.GENERATE)), "request-id"));
        router.post(
                "/v1/messages/count_tokens",
                correlated(anthropicRoute(r -> anthropic(r, AnthropicAction.COUNT)), "request-id"));
    }

    void registerVideo(Router router, OpenAiVideoJobs video) {
        router.post(
                "/v1/videos",
                correlated(guarded(request -> video.create(
                        request,
                        new LlmUsageStore.Key(LlmRequestExplanation.current().requestId(), 1),
                        guardrails))));
        router.get("/v1/videos/{id}", correlated(guarded(video::get)));
        router.get("/v1/videos/{id}/content", correlated(guarded(video::content)));
    }

    private GatewayHandler correlated(GatewayHandler handler) {
        return correlated(handler, "x-request-id");
    }

    private GatewayHandler correlated(GatewayHandler handler, String protocolHeader) {
        return request -> {
            String requestId = UUID.randomUUID().toString();
            var trace = new LlmRequestExplanation(requestId, adapter.usageStore());
            GatewayResponse response = trace.call(() -> handler.handle(request));
            if (response == null) return null;
            trace.save(response);
            var headers = new HashMap<>(response.headers());
            headers.keySet()
                    .removeIf(
                            name -> name.equalsIgnoreCase(REQUEST_ID_HEADER) || name.equalsIgnoreCase(protocolHeader));
            headers.put(REQUEST_ID_HEADER, requestId);
            headers.put(protocolHeader, requestId);
            return response.withHeaders(headers);
        };
    }

    private GatewayHandler anthropicRoute(GatewayHandler handler) {
        var guarded = guarded(handler);
        return request -> {
            var response = guarded.handle(request);
            return response.status() < 400 ? response : AnthropicMessages.error(response);
        };
    }

    private GatewayResponse models(GatewayRequest request) throws Exception {
        var result = OpenAiChatJson.JSON.createObjectNode().put("object", "list");
        var data = result.putArray("data");
        for (var alias : callers.discover(request)) {
            data.addObject()
                    .put("id", alias.name())
                    .put("object", "model")
                    .put("created", 0)
                    .put("owned_by", "clever");
        }
        return json(200, result);
    }

    private GatewayResponse ownExplanation(GatewayRequest request) throws Exception {
        var caller = callers.verify(callerCredential(request));
        String scope = LlmCallerAccess.team(caller.current());
        String id = LlmManagementApi.requestId(request);
        if (id == null) throw Failure.invalid("request_id", "Expected exactly one valid request_id.");
        String identity = LlmRequestExplanation.identityKey(caller);
        return LlmManagementApi.explainCaller(adapter.usageStore(), scope, id, identity);
    }

    private GatewayResponse chat(GatewayRequest request) throws Exception {
        return invoke(request, LlmRegistry.Capability.CHAT);
    }

    private GatewayResponse invoke(GatewayRequest request, LlmRegistry.Capability capability) throws Exception {
        return invoke(request, capability, null, false);
    }

    private GatewayResponse anthropic(GatewayRequest request, AnthropicAction action) throws Exception {
        var normalized = callerCredential(request);
        if (normalized != request && request.body().length > maxRequestBytes) throw Failure.tooLarge();
        return invoke(normalized, LlmRegistry.Capability.CHAT, action, false);
    }

    private static GatewayRequest callerCredential(GatewayRequest request) throws AuthenticationException {
        var keys = request.headerValues("x-api-key");
        if (keys.isEmpty()) return request;
        if (keys.size() != 1
                || !request.headerValues("authorization").isEmpty()
                || keys.getFirst().isEmpty()
                || !keys.getFirst().chars().allMatch(c -> c >= 33 && c <= 126))
            throw new AuthenticationException("Expected one caller credential");
        var headers = new HashMap<>(request.headers());
        headers.remove("x-api-key");
        headers.put("authorization", List.of("Bearer " + keys.getFirst()));
        return request.withHeaders(headers);
    }

    private GatewayResponse invoke(
            GatewayRequest request, LlmRegistry.Capability capability, AnthropicAction anthropic, boolean systemOne)
            throws Exception {
        return invoke(request, capability, anthropic, systemOne, null, null);
    }

    private static List<LlmRegistry.Route> responseTargets(
            List<LlmRegistry.Route> routes,
            OpenAiResponses.Request responses,
            boolean stateful,
            OpenAiResponsesFiles responseFiles,
            LlmCallerAccess.Caller caller,
            LlmRequestExplanation trace)
            throws Exception {
        if (responses.bridgeTools() != null) {
            routes = trace.filter(
                    routes,
                    route -> responsesBridge(route, responses)
                            || ((route.capability() == LlmRegistry.Capability.RESPONSES
                                            || route.capability() == LlmRegistry.Capability.RESPONSES_AUTO)
                                    && nativeLiteTarget(route.adapter(), route.baseUrl(), responses)),
                    "protocol_incompatible");
            if (routes.isEmpty())
                throw Failure.invalid(
                        "tools", "Client-executed Responses tools require a compatible native or Chat bridge alias.");
        }
        OpenAiResponses.configure(responses, stateful);
        if (responses.media().audio()
                || responses.media().pdf()
                || responses.media().remoteParts() > 0) {
            routes = trace.filter(
                    routes,
                    route -> responses
                            .media()
                            .supports(
                                    route.adapter(),
                                    route.providerModel(),
                                    route.baseUrl(),
                                    responsesBridge(route, responses)),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid("input", "No configured target supports these Responses media inputs.");
            }
        }
        if (responseFiles != null) {
            routes = trace.filter(
                    routes,
                    route -> responseFiles.supports(route.providerId(), route.providerVersion()),
                    "protocol_incompatible");
            if (routes.isEmpty()) throw OpenAiFiles.notFound();
        }

        return routes;
    }

    private static List<LlmRegistry.Route> chatTargets(
            List<LlmRegistry.Route> routes,
            ObjectNode body,
            LlmRegistry.ChatPolicy chatPolicy,
            LlmChatGuardrails.Scope guardScope,
            LlmCallerAccess.Caller caller,
            LlmRequestExplanation trace,
            boolean audioInput,
            boolean audioOutput)
            throws Exception {
        if (body.path("stream_options").has("continuous_usage_stats")
                && (GoogleGemini.requiresChatPolicy(chatPolicy)
                        || guardScope.active()
                        || routes.stream()
                                .anyMatch(route -> !"openai".equals(route.adapter())
                                        || route.capability() != LlmRegistry.Capability.CHAT))) {
            caller.current();
            throw Failure.invalid(
                    "stream_options", "Continuous usage requires only OpenAI Chat targets and no Chat policy actions.");
        }
        if (body.path("n").asInt(1) > 1) {
            if (GoogleGemini.requiresChatPolicy(chatPolicy) || guardScope.active())
                throw Failure.invalid("n", "Multiple choices require a model without Chat policy actions.");
            routes = trace.filter(
                    routes,
                    route -> "openai".equals(route.adapter()) && route.capability() == LlmRegistry.Capability.CHAT,
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid("n", "No OpenAI-compatible Chat target supports multiple choices.");
            }
        }
        // Legacy functions/function_call are honored only by an OpenAI-wire upstream, the Anthropic adapter, the
        // Vertex Claude or Vertex Gemini 2.x adapter, or Bedrock Converse, which translate them into native tools; any
        // other translated provider would silently drop them, so fail closed before dispatch rather than forward a
        // request that cannot be honored. Request eligibility for Bedrock is confirmed by supportsNativeRequest below.
        boolean legacyChat = (body.has("functions") || body.has("function_call"));
        if (legacyChat) {
            routes = trace.filter(
                    routes,
                    route -> LlmRegistry.openAiChatWire(route.adapter())
                            || "anthropic".equals(route.adapter())
                            || ("vertex".equals(route.adapter())
                                    && VertexLlm.supportsLegacyFunctions(route.providerModel()))
                            || ("bedrock".equals(route.adapter()) && route.capability() == LlmRegistry.Capability.CHAT),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid(
                        "functions",
                        "Legacy function calling requires an OpenAI, Anthropic, Vertex Claude, Vertex Gemini 2.x or Bedrock Chat target.");
            }
        }
        if (audioOutput) {
            routes = trace.filter(
                    routes,
                    route -> route.capability() == LlmRegistry.Capability.CHAT_AUDIO_OUTPUT
                            && LlmRegistry.openAiChatWire(route.adapter()),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid("modalities", "The model alias does not support Chat audio output.");
            }
        }
        if (audioInput) {
            routes = trace.filter(
                    routes,
                    route -> route.capability() == LlmRegistry.Capability.CHAT_AUDIO_INPUT
                            && LlmRegistry.openAiChatWire(route.adapter()),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid("messages", "The model alias does not support chat audio input.");
            }
        }

        return routes;
    }

    // Both handlers are bound inside the same deadline, accounting and dispatchAccount fences
    // as the multi-protocol path. Keep checks on the actual dispatched target inside the callback.
    private HeadroomSend directChatSend(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmRegistry.ChatPolicy policy,
            boolean directChat,
            RequestAbortSignal abort,
            long deadline) {
        return (body, key) -> (credentialId, model, wire, base, secret) -> {
            if (directChat) caller.requireCurrentPolicy();
            long attemptDeadline = LlmTargetTimeouts.currentDeadline(deadline);
            if (!directChat) requireCurrentChatPolicy(caller, route, policy);
            if (!"openai".equals(wire) || model.capability() != LlmRegistry.Capability.CHAT)
                throw new LlmCallerAccess.Denied();
            return adapter.complete(body, model, base, secret, abort, key, credentialId, attemptDeadline, false);
        };
    }

    private HeadroomSend nativeMessagesSend(AnthropicMessages.Request input, RequestAbortSignal abort, long deadline) {
        return (body, key) -> (credentialId, model, wire, base, secret) -> {
            if (!"anthropic".equals(wire) || model.capability() != LlmRegistry.Capability.CHAT)
                throw new LlmCallerAccess.Denied();
            var messages = body == input.body() ? input : headroomMessages(body, input.options());
            return adapter.messages(
                    messages,
                    model,
                    base,
                    secret,
                    abort,
                    key,
                    credentialId,
                    LlmTargetTimeouts.currentDeadline(deadline));
        };
    }

    private GatewayResponse runEnsemble(
            LlmCallerAccess.Caller caller,
            String requestId,
            LlmRegistry.ChatPolicy chatPolicy,
            ObjectNode body,
            List<LlmRegistry.Route> routes,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope)
            throws Exception {
        var response = ensemble.run(
                chatPolicy.ensemble(),
                body,
                routes,
                deadline,
                abort,
                (route, payload, ordinal, attemptDeadline, attemptAbort) -> {
                    if (ordinal > chatPolicy.ensemble().panelProviderIds().size()) {
                        guardrails.inspectInput(
                                chatPolicy.guardrails(),
                                chatPolicy.externalGuardrails(),
                                chatPolicy.inspectorCredential(),
                                payload,
                                attemptDeadline,
                                attemptAbort,
                                guardRevision,
                                guardScope);
                    }
                    return dispatchEnsemble(
                            caller,
                            route,
                            chatPolicy,
                            payload,
                            new LlmUsageStore.Key(requestId, ordinal),
                            attemptDeadline,
                            attemptAbort);
                },
                (panelResponse, panelDeadline, panelAbort) -> inspectEnsembleOutput(
                        chatPolicy, panelResponse, panelDeadline, panelAbort, guardRevision, guardScope));
        // A streamed judge installs output inspection before handing its producer to the transport.
        return response.streaming()
                ? response
                : inspectEnsembleOutput(chatPolicy, response, deadline, abort, guardRevision, guardScope);
    }

    private List<LlmRegistry.Route> orderTargets(
            List<LlmRegistry.Route> routes,
            GatewayRequest request,
            ObjectNode body,
            LlmCallerAccess.Caller caller,
            LlmRequestExplanation trace,
            LlmRoutingSignal.Kind kind,
            boolean costRanked,
            boolean tokenPriced,
            boolean customHash,
            LlmRoutingOptions routingOptions,
            Map<String, LlmRoutingSignal> signals,
            OpenAiResponsesFiles responseFiles)
            throws Exception {
        var strategy = routes.getFirst().strategy();
        try {
            long estimatedInput = costRanked ? (request.body().length + 3L) / 4 : 0;
            long estimatedOutput =
                    costRanked && kind != LlmRoutingSignal.Kind.EMBEDDINGS && kind != LlmRoutingSignal.Kind.RERANK
                            ? outputTokens(body)
                            : 0;
            if (tokenPriced
                    && routes.size() > 1
                    && responseFiles == null
                    && (strategy == LlmRegistry.RoutingStrategy.ROUND_ROBIN
                            || strategy == LlmRegistry.RoutingStrategy.CONSISTENT_HASH)
                    && callers.hasTargetBudgets(caller)) {
                routes = withinBudget(caller, routes, trace);
            }
            var eligible = routes;
            routes = targetSelection.order(
                    eligible,
                    customHash ? routes.getFirst().teamId() : caller.credentialId(),
                    customHash
                            ? List.of(routingOptions.hashKey(request, caller.credentialId(), caller.address()))
                            : request.headerValues(LlmTargetSelection.SESSION_HEADER),
                    signals,
                    estimatedInput,
                    estimatedOutput);
            if (costRanked)
                for (var route : eligible) {
                    if (!routes.contains(route)) trace.skip(route, "target_price_unavailable");
                }

            return routes;
        } catch (Failure invalidSelection) {
            caller.current();
            throw invalidSelection;
        }
    }

    private LlmProviderAccountStore.Plan providerPlan(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            OpenAiResponsesFiles responseFiles,
            LlmResponsesAffinity.Binding binding)
            throws Exception {
        try {
            var currentPlan = callers.providerAccounts(caller, route);
            // Files are uploaded with the provider's primary credential.
            return responseFiles == null || !currentPlan.pooled()
                    ? currentPlan
                    : new LlmProviderAccountStore.Plan(
                            true,
                            currentPlan.choices().stream()
                                    .filter(LlmProviderAccountStore.Selection::primary)
                                    .toList());
        } catch (LlmProviderAccountStore.Unavailable stale) {
            if (binding != null) throw LlmResponsesAffinity.notFound();
            throw new LlmRegistry.Conflict();
        }
    }

    private GatewayResponse semanticCacheHit(
            LlmSemanticProbe.Attempt semanticAttempt,
            LlmJdbcChatCache sharedSemantic,
            List<LlmRegistry.Route> cacheRoutes,
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route chatRoute,
            LlmRegistry.ChatPolicy chatPolicy,
            ObjectNode body,
            List<String> requestedTags,
            VertexLlm.Publisher publisher,
            LlmExactChatCache.Key cacheKey,
            LlmCacheControl cacheControl,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope)
            throws Exception {
        var embedding = semanticAttempt.result();
        var local = sharedSemantic == null
                ? chatCache.readSimilar(embedding, chatPolicy.semanticCache().threshold())
                : null;
        var sharedMatch = semanticAttempt.sharedMatch();
        var shared = sharedMatch == null ? null : chatCache.readShared(sharedMatch);
        var candidate = local != null ? local.hit().response() : shared == null ? null : shared.response();
        if (candidate != null) {
            var hit = serveChatCache(
                    caller,
                    chatRoute,
                    chatPolicy,
                    body,
                    requestedTags,
                    publisher,
                    cacheKey,
                    candidate,
                    local != null ? local.similarity() : sharedMatch.similarity(),
                    deadline,
                    abort,
                    guardRevision,
                    guardScope);
            if (hit != null && semanticProbe.current(caller, cacheRoutes, chatPolicy, body, semanticAttempt, abort)) {
                if (cacheControl.write()) {
                    if (local != null) chatCache.promote(local.key(), cacheKey, local.hit());
                    else {
                        requireCacheDelivery(adapter, abort, deadline);
                        chatCache.promoteShared(sharedMatch, cacheKey, shared);
                        // Even a failed promotion can wait for JDBC. Check the caller and route
                        // again before publishing a reply or observing a successful hit.
                        requireCacheDelivery(adapter, abort, deadline);
                        recheckChatCache(caller, chatRoute, chatPolicy, body, requestedTags, publisher, cacheKey);
                        requireCacheDelivery(adapter, abort, deadline);
                    }
                }

                return hit;
            }
        }
        return null;
    }

    private GatewayResponse invoke(
            GatewayRequest request,
            LlmRegistry.Capability capability,
            AnthropicAction anthropic,
            boolean systemOne,
            GeminiGenerateContent.Request gemini,
            LlmFileStore fileStore)
            throws Exception {
        long deadline = adapter.deadline();
        var caller = callers.verify(request);
        var trace = LlmRequestExplanation.current();
        trace.caller(caller);
        var audioOperation =
                switch (capability) {
                    case AUDIO_TRANSCRIPTION -> OpenAiAudioUpload.Operation.TRANSCRIPTION;
                    case AUDIO_TRANSLATION -> OpenAiAudioUpload.Operation.TRANSLATION;
                    default -> null;
                };
        boolean imageEditing = capability == LlmRegistry.Capability.IMAGE_EDITING;
        if (audioOperation == null && !imageEditing) {
            if (request.body().length > maxRequestBytes) throw Failure.tooLarge();
            var types = request.headerValues("content-type");
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst()))
                throw new Failure(
                        415, "invalid_request_error", "unsupported_media_type", null, "Expected application/json.");
        }
        var audio = audioOperation == null ? null : OpenAiAudioUpload.request(request, audioOperation, maxUploadBytes);
        var imageEdit = imageEditing ? OpenAiImageEdit.request(request, maxUploadBytes) : null;
        var nativeInput = anthropic == null ? null : anthropicBody(request, anthropic);
        var embeddings =
                capability == LlmRegistry.Capability.EMBEDDINGS ? OpenAiEmbeddings.request(request.body()) : null;
        var speech = capability == LlmRegistry.Capability.SPEECH ? OpenAiSpeech.request(request.body()) : null;
        var image = capability == LlmRegistry.Capability.IMAGE_GENERATION
                ? OpenAiImageGeneration.request(request.body())
                : null;
        var decisions = capability == LlmRegistry.Capability.DECISIONS
                ? OpenAiDecisions.request(request.body(), systemOne)
                : null;
        var rerank = capability == LlmRegistry.Capability.RERANK ? OpenAiRerank.request(request.body()) : null;
        var responses = capability == LlmRegistry.Capability.RESPONSES
                ? OpenAiResponses.readRequest(
                        request.body(), (url, kind) -> remoteMedia != null && remoteMedia.allows(url, kind))
                : null;
        var completions =
                capability == LlmRegistry.Capability.COMPLETIONS ? OpenAiTextCompletions.request(request.body()) : null;
        ObjectNode initial =
                switch (capability) {
                    case GEMINI_GENERATE -> gemini.routingBody();
                    case CHAT, CHAT_AUDIO_INPUT, CHAT_AUDIO_OUTPUT ->
                        nativeInput == null ? adapter.chatRequest(request.body(), capability) : nativeInput.body();
                    case EMBEDDINGS -> embeddings.body();
                    case DECISIONS -> decisions.body();
                    case RERANK -> rerank.body();
                    case SPEECH -> speech.body();
                    case IMAGE_GENERATION -> image.body();
                    case AUDIO_TRANSCRIPTION, AUDIO_TRANSLATION, IMAGE_EDITING -> null;
                    case RESPONSES, RESPONSES_BRIDGE, RESPONSES_AUTO, RESPONSES_STATE -> responses.body();
                    case COMPLETIONS -> completions.body();
                    case FILES, BATCH, FINE_TUNING, VIDEO, REALTIME, FUN_ASR, PASSTHROUGH, SEMANTIC_CLASSIFIER ->
                        throw new IllegalStateException("Capability uses a dedicated route");
                };
        String alias =
                switch (capability) {
                    case AUDIO_TRANSCRIPTION, AUDIO_TRANSLATION -> audio.alias();
                    case IMAGE_EDITING -> imageEdit.alias();
                    default -> initial.get("model").textValue();
                };
        boolean plainChat = nativeInput == null && capability == LlmRegistry.Capability.CHAT;
        boolean localChat = plainChat && caller.snapshot() != null && caller.localTokenOwner() != null;
        var initialChat =
                localChat && request.headerValues(LlmRoutingTags.HEADER).isEmpty()
                        ? callers.initialChat(caller, alias)
                        : null;
        var grants = initialChat == null ? callers.candidates(caller, alias) : initialChat.routes();
        var routes = grants;
        long healthObserved = System.nanoTime();
        trace.alias(routes.getFirst().alias());
        var aliasCapability = routes.getFirst().capability();
        if (aliasCapability != capability && (aliasCapability.dedicatedEndpoint() || capability.dedicatedEndpoint())) {
            trace.skipRemaining(routes, 0, "protocol_incompatible");
            caller.current();
            throw new LlmCallerAccess.Denied();
        }
        var publisher = gemini == null ? null : gemini.publisher();
        if (publisher != null) {
            routes = trace.filter(routes, publisher::accepts, "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw new LlmCallerAccess.Denied();
            }
        }
        if (decisions != null && !SystemOne.supports(decisions)) {
            routes = trace.filter(routes, route -> "openai".equals(route.adapter()), "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid(null, "The request requires an OpenAI Decisions target.");
            }
        }
        if (rerank != null && rerank.nativeOption() != null) {
            routes = trace.filter(routes, route -> rerank.supportedBy(route.adapter()), "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid(rerank.nativeOption(), "No configured target supports this rerank option.");
            }
        }
        if (responses != null && initial.hasNonNull("previous_response_id")) callers.recheck(caller, routes.getFirst());
        var responseFiles =
                responses == null ? null : OpenAiResponsesFiles.bind(fileStore, callers, caller, responses.media());
        LlmCallerStore.Recheck responseFileFence = responseFiles == null ? null : responseFiles::recheck;
        boolean stateful =
                responses != null && routes.getFirst().capability() == LlmRegistry.Capability.RESPONSES_STATE;
        if (responses != null) routes = responseTargets(routes, responses, stateful, responseFiles, caller, trace);
        boolean stored = stateful && initial.path("store").booleanValue();
        String previousId = stateful ? initial.path("previous_response_id").stringValue(null) : null;
        if ((stored || previousId != null) && (affinity == null || !affinity.available()))
            throw new Failure(
                    503,
                    "server_error",
                    "responses_state_unavailable",
                    null,
                    "Stored Responses are temporarily unavailable.");
        var binding = previousId == null ? null : affinity.open(previousId, routes.getFirst(), caller.credentialId());
        List<String> requestedTags = requestRoutingTags(request);
        if (binding != null) {
            routes = trace.filter(routes, binding::matches, "session_target_mismatch");
            if (routes.isEmpty()) throw LlmResponsesAffinity.notFound();
        } else {
            routes = trace.filter(
                    routes, routes.getFirst().routingTags().selection(requestedTags), "routing_tag_mismatch");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid(null, "No available routing target matches the request tags.");
            }
        }
        if (responses != null && aliasCapability == LlmRegistry.Capability.RESPONSES_AUTO) {
            routes = trace.filter(
                    routes,
                    route -> route.responsesSurface()
                                    .supports(route.capability(), route.adapter(), route.providerModel())
                            && (route.responsesSurface() != LlmResponsesSurface.NATIVE
                                    || responses.bridgeTools() == null
                                    || nativeLiteTarget(route.adapter(), route.baseUrl(), responses)),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid(
                        responses.bridgeTools() == null ? "model" : "tools",
                        "No configured Responses surface supports this request.");
            }
        }
        var generationRoute = routes.getFirst();
        boolean headroomSurface = plainChat
                || gemini != null
                || anthropic == AnthropicAction.GENERATE
                || responses != null && !responses.media().any();
        LlmRegistry.ChatPolicy generationPolicy;
        if (initialChat != null
                && initialChat.policy() != null
                && generationRoute == initialChat.routes().getFirst()) {
            // The single untagged route and policy came from one immutable lookup followed by live authentication.
            caller.requireCurrentPolicy();
            generationPolicy = initialChat.policy();
        } else {
            generationPolicy =
                    headroomSurface ? callers.chatPolicy(caller, generationRoute) : LlmRegistry.ChatPolicy.DISABLED;
        }
        var surface = protocolSurface(capability, anthropic, gemini, responses, completions, rerank);
        var protocolScope = surface == null
                ? LlmChatGuardrails.Scope.EMPTY
                : guardrails.modelScope(surface, caller, generationRoute, semanticProbe);
        var protocolGuard = surface == null
                ? null
                : new LlmProtocolGuardrails(
                        guardrails, protocolScope, surface, deadline, request.requestAborted(), () -> {
                            callers.recheck(caller, generationRoute);
                            if (protocolScope.definitions().stream().anyMatch(rule -> rule.external() != null))
                                requireReviewRoutes(grants, callers.candidates(caller, alias));
                        });
        var geminiBridge = gemini == null ? null : geminiBridge(gemini, routes, generationPolicy);
        if (gemini != null) {
            boolean nativeAvailable = !GoogleGemini.requiresChatPolicy(generationPolicy);
            routes = trace.filter(
                    routes,
                    route -> GoogleGemini.ADAPTER.equals(route.adapter()) ? nativeAvailable : geminiBridge != null,
                    "protocol_incompatible");
            if (routes.isEmpty())
                throw Failure.invalid("model", "No Gemini target can enforce the model's configured Chat policy.");
        }
        ObjectNode body = geminiBridge == null ? initial : geminiBridge;
        if (responses != null && body.has("reasoning")) {
            routes = trace.filter(
                    routes,
                    route -> !responsesBridge(route, responses)
                            || route.effortMapping().allowsResponsesBridge(route.adapter(), responses),
                    "protocol_incompatible");
            if (routes.isEmpty())
                throw Failure.invalid("reasoning", "No configured bridge target maps this Responses effort.");
        }
        ObjectNode bridgeBody = null;
        if (responses != null && routes.stream().anyMatch(route -> responsesBridge(route, responses))) {
            try {
                bridgeBody = OpenAiResponsesChatBridge.request(OpenAiResponsesMedia.bridgeProbe(responses), true);
            } catch (Failure incompatible) {
                routes = trace.filter(routes, route -> !responsesBridge(route, responses), "protocol_incompatible");
                if (routes.isEmpty()) throw incompatible;
            }
        }
        var responsesChat = bridgeBody;
        boolean chat = plainChat || geminiBridge != null;
        var chatRoute = chat ? routes.getFirst() : null;
        var chatPolicy = chat ? generationPolicy : LlmRegistry.ChatPolicy.DISABLED;
        var semanticSession = plainChat
                ? LlmSemanticSessions.session(
                        request, chatPolicy, chatRoute, caller.credentialId(), caller.cacheIdentity())
                : null;
        var guardScope = (plainChat
                        ? guardrails.scope(caller, chatRoute, semanticProbe)
                        : LlmChatGuardrails.Scope.EMPTY)
                .withModel(chatPolicy.externalGuardrails(), alias);
        boolean audioInput = plainChat && OpenAiChatContent.hasAudio(body.path("messages"));
        boolean audioOutput = plainChat && body.has("audio");
        if (plainChat)
            routes = chatTargets(routes, body, chatPolicy, guardScope, caller, trace, audioInput, audioOutput);
        boolean openAiAvailable = anthropic == AnthropicAction.GENERATE
                && !nativeInput.options().enabled()
                && routes.stream().anyMatch(route -> LlmRegistry.openAiChatWire(route.adapter()));
        var translated = openAiAvailable ? OpenAiAnthropicBridge.request(nativeInput) : null;
        if (anthropic != null)
            routes = trace.filter(
                    routes,
                    route -> "anthropic".equals(route.adapter())
                            || ("vertex".equals(route.adapter())
                                    && VertexLlm.supportsAnthropic(nativeInput, route.providerModel()))
                            || ("bedrock".equals(route.adapter())
                                    && BedrockLlm.supportsAnthropic(nativeInput, route.providerModel()))
                            || (translated != null && LlmRegistry.openAiChatWire(route.adapter())),
                    "protocol_incompatible");
        if (plainChat
                && OpenAiChatLogprobs.requested(body)
                && (OpenAiChatLogprobs.incompatible(chatPolicy) || guardScope.enforcesOutput())) {
            caller.current();
            throw Failure.invalid("logprobs", "The model's Chat policy does not support token log probabilities.");
        }
        String openAiParameter = chat ? openAiChatParameter(body) : null;
        if (openAiParameter != null) {
            routes = trace.filter(
                    routes,
                    route -> LlmRegistry.openAiChatWire(route.adapter())
                            || LlmStructuredOutput.translated(route.adapter(), route.providerModel(), body)
                            || gemini != null && GoogleGemini.ADAPTER.equals(route.adapter()),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                String option =
                        switch (openAiParameter) {
                            case "response_format" -> "structured output";
                            case "logprobs" -> "token log probabilities";
                            default -> "reasoning controls";
                        };
                throw Failure.invalid(openAiParameter, "The model alias has no target for " + option + ".");
            }
        }
        if (routes.isEmpty()) throw new LlmCallerAccess.Denied();
        if (chat || embeddings != null || responsesChat != null) {
            var targetBody = responsesChat == null ? body : responsesChat;
            routes = trace.filter(
                    routes,
                    route -> (responses != null && !responsesBridge(route, responses))
                            || supportsNativeRequest(route, targetBody, embeddings),
                    "protocol_incompatible");
            if (routes.isEmpty()) {
                caller.current();
                throw Failure.invalid("model", "No configured provider supports this request.");
            }
        }
        if (chatPolicy.ensemble() != null)
            LlmChatEnsemble.validateRequest(
                    body, plainChat && chatPolicy.ensemble().streamJudge());
        if (chatPolicy.guardrails() != null || chatPolicy.externalGuardrails() != null || guardScope.active())
            callers.recheck(caller, chatRoute);
        var abort = request.requestAborted();
        if (protocolGuard != null) {
            if (audio != null) protocolGuard.audioInput(audio);
            else if (imageEdit != null) protocolGuard.input(imageEdit.output().body());
            else protocolGuard.input(gemini == null ? initial : gemini.nativeBody());
        }
        LlmExternalChatInspector.BeforeDispatch guardRevision = () -> recheckChatPolicy(caller, chatRoute, chatPolicy);
        var rerankPolicy =
                rerank == null ? LlmRegistry.ChatPolicy.DISABLED : callers.chatPolicy(caller, generationRoute);
        if (rerankPolicy.guardrails() != null || rerankPolicy.externalGuardrails() != null) {
            recheckChatPolicy(caller, generationRoute, rerankPolicy);
            var view = OpenAiRerank.guardrailInput(rerank);
            guardrails.inspectInput(
                    rerankPolicy.guardrails(),
                    rerankPolicy.externalGuardrails(),
                    rerankPolicy.inspectorCredential(),
                    view,
                    deadline,
                    abort,
                    () -> recheckChatPolicy(caller, generationRoute, rerankPolicy),
                    LlmChatGuardrails.Scope.EMPTY.withModel(rerankPolicy.externalGuardrails(), alias));
            OpenAiRerank.applyGuardrailInput(rerank, view);
        }
        boolean inputMatched = guardrails.inspectInput(
                chatPolicy.guardrails(),
                chatPolicy.externalGuardrails(),
                chatPolicy.inspectorCredential(),
                body,
                deadline,
                abort,
                guardRevision,
                guardScope);
        var cacheBackend = chatCache.resolve(chatPolicy.cacheBackend());
        var sharedCache = chatCache.shared();
        var routingOptions = routes.getFirst().routingOptions();
        boolean customHash = routes.getFirst().strategy() == LlmRegistry.RoutingStrategy.CONSISTENT_HASH
                && !routingOptions.hashOn().isEmpty();
        var cacheKey = chatPolicy.cacheTtlSeconds() > 0
                        && !customHash
                        && (cacheBackend == LlmRegistry.CacheBackend.MEMORY || sharedCache != null)
                        && !audioOutput
                        && chatPolicy.semanticRouting() == null
                        && chatPolicy.ensemble() == null
                        && (chatPolicy.headroom() == null
                                || plainChat
                                        && chatPolicy.headroom().config().cacheRetrieval()
                                        && LlmHeadroomTurn.eligible(body, LlmHeadroomTranscript.Wire.CHAT))
                        && !inputMatched
                        // A native response is inspected after projection. Only cache Chat replies
                        // when no independently bound protocol must inspect that projection.
                        && (protocolGuard == null || !protocolGuard.active())
                        && request.headerValues(LlmTargetSelection.SESSION_HEADER)
                                .isEmpty()
                ? chatCache.requestKey(
                        body, caller.cacheIdentity(), routes, chatPolicy, exactTextBlocks, exactJsonObject)
                : null;
        var cacheRoutes = routes;
        routes = trace.filterHealthy(routes);
        if (routes.isEmpty() && chatPolicy.semanticRouting() == null) {
            trace.strategy(cacheRoutes.getFirst().strategy().wireName());
            caller.current();
            return blockedTargets(cacheRoutes, healthObserved);
        }
        String requestId = LlmRequestExplanation.current().requestId();
        if (chatPolicy.ensemble() != null) {
            trace.strategy("ensemble");
            var inspected = runEnsemble(
                    caller, requestId, chatPolicy, body, routes, deadline, abort, guardRevision, guardScope);
            return protocolOutput(protocolGuard, anthropic, projectGemini(gemini, inspected));
        }
        var routingDecision = chatPolicy.semanticRouting() == null
                ? null
                : semanticRouting.select(
                        chatPolicy.semanticRouting(),
                        body,
                        routes,
                        caller,
                        requestId,
                        abort,
                        deadline,
                        guardRevision::run,
                        semanticSession);
        if (routingDecision != null) {
            trace.strategy("semantic");
            for (var route : routes) {
                if (!routingDecision.route().equals(route)) trace.skip(route, "semantic_other_target");
            }
            routes = List.of(routingDecision.route());
        }
        var cacheControl = LlmCacheControl.parse(request.headerValues("cache-control"));
        var cached = cacheControl.read() && !abort.isAborted() && deadline - System.nanoTime() > 0
                ? chatCache.get(cacheKey, cacheBackend)
                : null;
        if (cached != null) {
            var hit = serveChatCache(
                    caller,
                    chatRoute,
                    chatPolicy,
                    body,
                    requestedTags,
                    publisher,
                    cacheKey,
                    cached,
                    null,
                    deadline,
                    abort,
                    guardRevision,
                    guardScope);
            if (hit != null) {
                var response = protocolOutput(protocolGuard, anthropic, projectGemini(gemini, hit));
                LlmUsageObjectEvents.cacheHit(adapter.usageStore(), hit, response, false, abort);
                return response;
            }
        }
        var sharedSemantic = cacheBackend == LlmRegistry.CacheBackend.SHARED ? sharedCache : null;
        var semanticAttempt = (cacheBackend == LlmRegistry.CacheBackend.MEMORY || sharedSemantic != null)
                        && cached == null
                        && cacheKey != null
                        && !cacheKey.jsonObject()
                        && (cacheControl.read() || cacheControl.write())
                ? semanticProbe.lookup(
                        caller,
                        cacheRoutes,
                        chatPolicy,
                        body,
                        requestId,
                        abort,
                        deadline,
                        guardRevision::run,
                        sharedSemantic,
                        cacheControl.read())
                : null;
        var embedding = semanticAttempt == null ? null : semanticAttempt.result();
        if (embedding != null && cacheControl.read()) {
            var hit = semanticCacheHit(
                    semanticAttempt,
                    sharedSemantic,
                    cacheRoutes,
                    caller,
                    chatRoute,
                    chatPolicy,
                    body,
                    requestedTags,
                    publisher,
                    cacheKey,
                    cacheControl,
                    deadline,
                    abort,
                    guardRevision,
                    guardScope);
            if (hit != null) {
                var response = protocolOutput(protocolGuard, anthropic, projectGemini(gemini, hit));
                LlmUsageObjectEvents.cacheHit(adapter.usageStore(), hit, response, true, abort);
                return response;
            }
        }
        var kind = observationKind(capability, anthropic);
        boolean streaming = speech != null
                || audio != null && audio.stream()
                || body != null && body.path("stream").asBoolean(false);
        var strategy = routes.getFirst().strategy();
        boolean tokenPriced =
                switch (kind) {
                    case COUNT, SPEECH, IMAGE_GENERATION, IMAGE_EDITING, TRANSCRIPTION, TRANSLATION -> false;
                    default -> true;
                };
        if (binding != null) trace.strategy("stateful_binding");
        else if (routingDecision == null) {
            var active = strategy;
            if (strategy == LlmRegistry.RoutingStrategy.LEAST_COST && !tokenPriced)
                active = LlmRegistry.RoutingStrategy.FAILOVER;
            if (strategy == LlmRegistry.RoutingStrategy.CONSISTENT_HASH
                    && !customHash
                    && request.headerValues(LlmTargetSelection.SESSION_HEADER).isEmpty())
                active = LlmRegistry.RoutingStrategy.ROUND_ROBIN;
            trace.strategy(active.wireName());
        }
        boolean costRanked = routingDecision == null
                && binding == null
                && strategy == LlmRegistry.RoutingStrategy.LEAST_COST
                && tokenPriced;
        Map<String, LlmRoutingSignal> signals = routingDecision == null
                        && binding == null
                        && strategy.usesSignals()
                        && (costRanked || strategy != LlmRegistry.RoutingStrategy.LEAST_COST && routes.size() > 1)
                ? callers.routingSignals(caller, routes, kind, streaming)
                : Map.of();
        if (routingDecision == null
                && binding == null
                && (tokenPriced || strategy != LlmRegistry.RoutingStrategy.LEAST_COST)) {
            routes = orderTargets(
                    routes,
                    request,
                    body,
                    caller,
                    trace,
                    kind,
                    costRanked,
                    tokenPriced,
                    customHash,
                    routingOptions,
                    signals,
                    responseFiles);
        }
        var policy = routes.getFirst().retryPolicy();
        int embeddingOrdinal =
                semanticAttempt != null || routingDecision != null && routingDecision.lookupOffered() ? 1 : 0;
        var requestQuota = LlmRequestQuota.forRequest(
                caller.snapshot() == null ? null : caller.snapshot().quotas(),
                routes.getFirst().teamId(),
                requestId);
        int attempt = 1;
        int repeats = 0;
        int index = 0;
        int fallbacksTried = 0;
        int primaryIndex = 0;
        int accountRefreshes = 0;
        String retryAccountId = null;
        boolean accountFallback = false;
        Exception retryFailure = null;
        LlmTargetBudgetDenials targetDenials = null;
        while (index < routes.size()) {
            var route = routes.get(index);
            boolean last = index + 1 == routes.size();
            var key = new LlmUsageStore.Key(requestId, attempt + embeddingOrdinal);
            var titan = BedrockTitanBatch.select(route, embeddings);
            if (titan != null && !titan.fits(attempt)) {
                trace.skip(route, "fallback_limit");
                if (last) {
                    if (retryFailure != null) throw retryFailure;
                    throw upstreamUnavailable();
                }
                index++;
                repeats = 0;
                retryAccountId = null;
                accountFallback = false;
                accountRefreshes = 0;
                continue;
            }
            adapter.remaining(deadline);
            if (request.requestAborted().isAborted()) throw new IOException("Request aborted");
            var accountPlan = providerPlan(caller, route, responseFiles, binding);
            var account = selectAccount(accountPlan, binding, retryAccountId);
            if (account == null
                    && (retryAccountId != null
                            || !accountPlan.choices().isEmpty()
                            || binding != null && !binding.matchesAccount(null, route.providerVersion(), true))) {
                if (binding != null) throw LlmResponsesAffinity.notFound();
                trace.skip(route, "provider_account_unavailable");
                if (retryFailure != null && (last || fallbacksTried >= policy.maxFallbacks())) throw retryFailure;
                if (last) {
                    caller.current();
                    throw upstreamUnavailable();
                }
                if (attempt == 1 && index == primaryIndex) primaryIndex++;
                index++;
                repeats = 0;
                retryAccountId = null;
                accountFallback = false;
                accountRefreshes = 0;
                continue;
            }
            var headroomWire = nativeInput != null
                    ? LlmHeadroomTranscript.Wire.MESSAGES
                    : responses != null ? LlmHeadroomTranscript.Wire.RESPONSES : LlmHeadroomTranscript.Wire.CHAT;
            var headroomPolicy = !headroomSurface
                            || protocolGuard != null && protocolGuard.active()
                            || audioInput
                            || audioOutput
                            || responses != null
                                    && responses.bridgeTools() != null
                                    && !responsesBridge(route, responses)
                            // Chat guardrails cannot inspect native Messages tool results.
                            || !chat
                                    && (generationPolicy.guardrails() != null
                                            || generationPolicy.externalGuardrails() != null)
                    ? null
                    : generationPolicy.headroom();
            boolean canRedrive =
                    switch (headroomWire) {
                        case CHAT -> LlmRegistry.openAiChatWire(route.adapter());
                        case MESSAGES ->
                            "anthropic".equals(route.adapter())
                                    && !nativeInput.options().enabled();
                        // Never persist internal retrieval calls or rewrite provider-owned conversation history.
                        case RESPONSES ->
                            !stateful
                                    && (!responsesBridge(route, responses)
                                            || headroomPolicy != null
                                                    && headroomPolicy
                                                            .config()
                                                            .permitsResponsesBridge(
                                                                    route.adapter(), responses.bridgeTools() != null));
                    };
            LlmExternalChatInspector.BeforeDispatch headroomRevision = () -> {
                try {
                    callers.dispatchAccount(caller, route, account, (id, model, wire, base, secret) -> {
                        if (binding != null) affinity.current(binding);
                        requireCurrentChatPolicy(caller, route, generationPolicy);
                        return null;
                    });
                } catch (LlmProviderAccountStore.Unavailable stale) {
                    throw new LlmRegistry.Conflict();
                }
            };
            var prepared = headroom.prepare(
                    body,
                    route.providerModel(),
                    headroomWire,
                    headroomPolicy,
                    canRedrive,
                    // Native Gemini can interpret these strings as structured function responses.
                    capability == LlmRegistry.Capability.GEMINI_GENERATE,
                    deadline,
                    abort,
                    headroomRevision);
            boolean compressionMatched = prepared.body() != body
                    && inspectHeadroomInput(chatPolicy, prepared.body(), deadline, abort, guardRevision, guardScope);
            var remaining = adapter.remaining(deadline);
            LlmHealthAttempt health = null;
            if (route.health() != null) {
                var store = callers.healthStore();
                var permit = store.acquire(route.health().target(), remaining.toMillis() + 1000);
                if (permit == null) {
                    trace.skip(route, "target_health_unavailable");
                    if (retryFailure != null && (last || fallbacksTried >= policy.maxFallbacks())) {
                        trace.skipRemaining(routes, index + 1, "fallback_limit");
                        throw retryFailure;
                    }
                    if (last) {
                        caller.current();
                        throw upstreamUnavailable();
                    }
                    if (attempt == 1 && index == primaryIndex) primaryIndex++;
                    index++;
                    repeats = 0;
                    retryAccountId = null;
                    accountFallback = false;
                    accountRefreshes = 0;
                    continue;
                }
                health = new LlmHealthAttempt(store, permit, request.requestAborted(), accountPlan.pooled());
            }
            boolean directChat = localChat
                    && account == null
                    && headroomPolicy == null
                    && route == generationRoute
                    && route.capability() == LlmRegistry.Capability.CHAT
                    && route.effortMapping().isEmpty()
                    && attempt == 1;
            HeadroomSend send;
            if (plainChat
                    && !audioInput
                    && !audioOutput
                    && "openai".equals(route.adapter())
                    && route.capability() == LlmRegistry.Capability.CHAT
                    && route.effortMapping().isEmpty()
                    && headroomPolicy == null) {
                send = directChatSend(caller, route, generationPolicy, directChat, abort, deadline);
            } else if (anthropic == AnthropicAction.GENERATE
                    && "anthropic".equals(route.adapter())
                    && route.capability() == LlmRegistry.Capability.CHAT
                    && route.effortMapping().isEmpty()
                    && headroomPolicy == null) {
                send = nativeMessagesSend(nativeInput, abort, deadline);
            } else
                send = (preparedBody, dispatchKey) -> (credentialId, model, wire, base, secret) -> {
                    // With no account, snapshot dispatch has just reauthenticated after endpoint validation.
                    // This exact route's policy is immutable. Check publication before doing any other work.
                    if (directChat) caller.requireCurrentPolicy();
                    var effort = route.effortMapping();
                    var outboundBody = plainChat && LlmRegistry.openAiChatWire(wire) && !audioInput && !audioOutput
                            ? effort.chat(preparedBody)
                            : preparedBody;
                    long attemptDeadline = LlmTargetTimeouts.currentDeadline(deadline);
                    if (!directChat && (chat || gemini != null || headroomPolicy != null))
                        requireCurrentChatPolicy(caller, route, generationPolicy);
                    boolean bridge = responsesBridge(
                            model.capability(), wire, base.toString(), route.responsesSurface(), responses);
                    if (responses != null
                            && responses.bridgeTools() != null
                            && !bridge
                            && !nativeLiteTarget(wire, base.toString(), responses)) throw new LlmRegistry.Conflict();
                    boolean autoResponses =
                            responses != null && model.capability() == LlmRegistry.Capability.RESPONSES_AUTO;
                    boolean verifiedStateful =
                            responses != null && model.capability() == LlmRegistry.Capability.RESPONSES_STATE;
                    boolean audioIn = plainChat && model.capability() == LlmRegistry.Capability.CHAT_AUDIO_INPUT;
                    boolean audioOut = plainChat && model.capability() == LlmRegistry.Capability.CHAT_AUDIO_OUTPUT;
                    if (verifiedStateful != stateful
                            || !(bridge
                                    || autoResponses
                                    || stateful
                                    || audioIn
                                    || audioOut
                                    || model.capability() == capability)
                            || !LlmRegistry.supports(wire, model.capability())
                            || responseFiles != null
                                    && !responseFiles.supports(model.providerId(), route.providerVersion())
                            || responses != null
                                    && !responses.media().supports(wire, model.providerModel(), base.toString(), bridge)
                            || audioInput && !audioIn
                            || audioOutput && !audioOut) throw new LlmCallerAccess.Denied();
                    if (binding != null) affinity.current(binding);
                    if (publisher != null && !publisher.accepts(wire, model.providerModel(), base))
                        throw new LlmCallerAccess.Denied();
                    if (gemini != null && GoogleGemini.ADAPTER.equals(wire)) {
                        return adapter.invokeGoogleGemini(
                                gemini,
                                model,
                                base,
                                secret,
                                abort,
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                nativeRecheck(caller, route, model, wire, base, secret, generationPolicy, true));
                    }
                    if (openAiParameter != null
                            && !LlmRegistry.openAiChatWire(wire)
                            && !LlmStructuredOutput.translated(wire, model.providerModel(), outboundBody))
                        throw new LlmCallerAccess.Denied();
                    if (speech != null || audio != null || imageEdit != null || image != null) {
                        var provider = new OpenAiChatAdapter.MediaProvider(
                                base,
                                wire,
                                secret,
                                nativeRecheck(caller, route, model, wire, base, secret, chatPolicy, false));
                        if (speech != null)
                            return adapter.speech(
                                    speech, model, provider, abort, dispatchKey, credentialId, attemptDeadline);
                        if (audio != null)
                            return adapter.uploadAudio(
                                    audio, model, provider, abort, dispatchKey, credentialId, attemptDeadline);
                        if (imageEdit != null)
                            return adapter.editImage(
                                    imageEdit, model, provider, abort, dispatchKey, credentialId, attemptDeadline);
                        return adapter.generateImage(
                                image, model, provider, abort, dispatchKey, credentialId, attemptDeadline);
                    }
                    LlmCallerStore.Recheck currentProvider = () -> callers.dispatchAccount(
                            caller,
                            route,
                            account,
                            (freshCredential, freshModel, freshWire, freshBase, freshSecret) -> {
                                if (rerank != null) requireCurrentChatPolicy(caller, route, rerankPolicy);
                                else if (chat || headroomPolicy != null)
                                    requireCurrentChatPolicy(caller, route, generationPolicy);
                                if (!wire.equals(freshWire)
                                        || !secret.equals(freshSecret)
                                        || !base.equals(freshBase)
                                        || !model.equals(freshModel)) throw new LlmCallerAccess.Denied();
                                return null;
                            });
                    if (decisions != null && !"openai".equals(wire))
                        return adapter.invokeSystemOne(
                                decisions,
                                model,
                                wire,
                                base,
                                secret,
                                abort,
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                currentProvider);
                    if (AzureCohere.ADAPTER.equals(wire)) {
                        return adapter.invokeAzureCohere(
                                rerank,
                                embeddings,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                rerank == null
                                        ? nativeRecheck(caller, route, model, wire, base, secret, chatPolicy, chat)
                                        : currentProvider);
                    }
                    if (rerank != null)
                        return adapter.rerank(
                                rerank,
                                model,
                                base,
                                wire,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                currentProvider);
                    if (responses != null && responses.media().remoteParts() > 0) {
                        var ids = responseIds(stored, binding, route, account, credentialId);
                        var verifyCurrentProvider = (LlmCallerStore.Recheck) () -> {
                            currentProvider.run();
                            if (binding != null) affinity.current(binding);
                            if (responseFileFence != null) responseFileFence.run();
                        };
                        var mediaInput = effort.responses(responses);
                        return adapter.respondWithRemoteMedia(
                                responseFiles == null ? mediaInput : responseFiles.project(mediaInput),
                                remoteMedia,
                                model,
                                wire,
                                base,
                                secret,
                                abort,
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                bridge,
                                effort.allowsResponsesBridge(wire, responses),
                                ids,
                                verifyCurrentProvider);
                    }
                    var nativeProvider = adapter.nativeProvider(wire);
                    if (bridge) {
                        var outboundResponses = effort.responses(
                                outboundBody == body
                                        ? responses
                                        : headroomResponses(outboundBody, responses, stateful));
                        boolean acceptsEffort = effort.allowsResponsesBridge(wire, responses);
                        if (nativeProvider != null || AzureOpenAi.ADAPTER.equals(wire)) {
                            var bridgeChat = outboundResponses == responses
                                    ? responsesChat
                                    : OpenAiResponsesChatBridge.request(outboundResponses, acceptsEffort);
                            if (nativeProvider != null)
                                return adapter.invokeNative(
                                        nativeProvider,
                                        bridgeChat,
                                        null,
                                        model,
                                        base,
                                        secret,
                                        request.requestAborted(),
                                        dispatchKey,
                                        credentialId,
                                        attemptDeadline,
                                        currentProvider,
                                        outboundResponses);
                            return adapter.invokeAzure(
                                    bridgeChat,
                                    null,
                                    model,
                                    base,
                                    secret,
                                    request.requestAborted(),
                                    dispatchKey,
                                    credentialId,
                                    attemptDeadline,
                                    false,
                                    currentProvider,
                                    outboundResponses);
                        }
                        return adapter.respondFromChat(
                                responseFiles == null ? outboundResponses : responseFiles.project(outboundResponses),
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                "anthropic".equals(wire),
                                acceptsEffort,
                                responseFileFence == null && responses.media().pdf()
                                        ? currentProvider
                                        : responseFileFence);
                    }
                    var outboundMessages = nativeInput == null
                            ? null
                            : effort.messages(
                                    outboundBody == body
                                            ? nativeInput
                                            : headroomMessages(outboundBody, nativeInput.options()),
                                    model.providerModel());
                    if (outboundMessages != null && ("vertex".equals(wire) || "bedrock".equals(wire))) {
                        return adapter.messagesOnCloud(
                                outboundMessages,
                                anthropic == AnthropicAction.COUNT,
                                "bedrock".equals(wire),
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                currentProvider,
                                callers.targetPolicy());
                    }
                    if (nativeProvider != null) {
                        var item = titan == null ? embeddings : titan.item(dispatchKey.attempt() - key.attempt());
                        return adapter.invokeNative(
                                nativeProvider,
                                outboundBody,
                                item,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                nativeRecheck(caller, route, model, wire, base, secret, chatPolicy, chat));
                    }
                    var outboundTranslation = translated == null || outboundBody == body
                            ? translated
                            : OpenAiAnthropicBridge.request(outboundMessages);
                    if (responses == null && AzureOpenAi.ADAPTER.equals(wire)) {
                        var azureBody = outboundTranslation == null ? outboundBody : outboundTranslation;
                        return adapter.invokeAzure(
                                azureBody,
                                embeddings,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                outboundTranslation != null,
                                currentProvider);
                    }
                    if (nativeInput != null) {
                        if ("openai".equals(wire) && outboundTranslation != null)
                            return adapter.messagesFromChat(
                                    outboundTranslation,
                                    model,
                                    base,
                                    secret,
                                    request.requestAborted(),
                                    dispatchKey,
                                    credentialId,
                                    attemptDeadline);
                        if (!"anthropic".equals(wire)) throw new LlmCallerAccess.Denied();
                        if (anthropic == AnthropicAction.COUNT)
                            return adapter.countTokens(
                                    outboundMessages,
                                    model,
                                    base,
                                    secret,
                                    request.requestAborted(),
                                    dispatchKey,
                                    credentialId,
                                    attemptDeadline);
                        return adapter.messages(
                                outboundMessages,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline);
                    }
                    if (embeddings != null && GoogleGemini.ADAPTER.equals(wire))
                        return adapter.embedGoogle(
                                embeddings,
                                model,
                                base,
                                secret,
                                abort,
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                nativeRecheck(caller, route, model, wire, base, secret, generationPolicy, false));
                    if (embeddings != null)
                        return adapter.embed(
                                embeddings,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline);
                    if (decisions != null)
                        return adapter.decide(
                                decisions,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline);
                    var outboundResponses = responses == null
                            ? null
                            : effort.responses(
                                    outboundBody == body
                                            ? responses
                                            : headroomResponses(outboundBody, responses, stateful));
                    if (responses != null) {
                        var ids = responseIds(stored, binding, route, account, credentialId);
                        var nativeResponses =
                                responseFiles == null ? outboundResponses : responseFiles.project(outboundResponses);
                        if (nativeResponses.bridgeTools() != null)
                            nativeResponses = nativeResponses.bridgeTools().nativeRequest(nativeResponses);
                        return adapter.respond(
                                nativeResponses,
                                model,
                                new OpenAiChatAdapter.MediaProvider(base, wire, secret, currentProvider),
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline,
                                ids,
                                responseFileFence);
                    }
                    if (completions != null)
                        return adapter.completeText(
                                completions,
                                model,
                                base,
                                secret,
                                request.requestAborted(),
                                dispatchKey,
                                credentialId,
                                attemptDeadline);
                    return adapter.complete(
                            outboundBody,
                            model,
                            base,
                            secret,
                            request.requestAborted(),
                            dispatchKey,
                            credentialId,
                            attemptDeadline,
                            "anthropic".equals(wire));
                };
            var rankedPrice = costRanked ? signals.get(route.providerId()).price() : null;
            boolean fallback = index > primaryIndex || accountFallback;
            var estimates = prepared.turn() != null && headroomPolicy.config().estimateMissingUsage()
                    ? new LlmHeadroomEstimates()
                    : null;
            HeadroomDispatch dispatch = (payload, dispatchKey, healthAttempt) -> {
                try {
                    long lease = adapter.remaining(deadline).toMillis() + 1_000;
                    var observation = callers.routingAttempt(caller, route, kind, lease, fallback, rankedPrice);
                    var budget = route.timeouts().budget(deadline, streaming);
                    var requestDispatch = send.bind(payload, dispatchKey);
                    return LlmRateLimitHeaders.capture(
                            plainChat && caller.localTokenOwner() != null,
                            () -> budget.call(() -> route.instructionPolicy()
                                    .call(() -> LlmUsageAttempt.withRoute(
                                            observation,
                                            telemetry,
                                            route.adapter(),
                                            account == null ? null : account.id(),
                                            estimates,
                                            requestQuota == null
                                                    ? null
                                                    : requestQuota.forDispatch(
                                                            key, dispatchKey, prepared.turn() != null),
                                            () -> healthAttempt == null
                                                    ? callers.dispatchAccount(caller, route, account, requestDispatch)
                                                    : healthAttempt.execute(() -> callers.dispatchAccount(
                                                            caller, route, account, requestDispatch))))));
                } catch (IOException | Failure failure) {
                    trace.attemptFailure(dispatchKey.attempt(), failure);
                    if (account != null && failure instanceof Failure throttle && throttle.upstreamStatus == 429) {
                        callers.accountLimited(caller, route, account, throttle, accountPlan.pooled());
                    }
                    throw failure;
                }
            };
            GatewayResponse response;
            long providerStarted = System.nanoTime();
            try {
                response = dispatch.run(prepared.body(), key, health);
            } catch (LlmProviderAccountStore.Unavailable | OpenAiChatAdapter.AccountUnavailableAfterAdmission e) {
                if (binding != null) throw LlmResponsesAffinity.notFound();
                boolean admitted = e instanceof OpenAiChatAdapter.AccountUnavailableAfterAdmission;
                if (accountRefreshes++ == 0 && (!admitted || attempt < LlmRetryPolicy.MAX_INFERENCE_ATTEMPTS)) {
                    if (admitted) attempt++;
                    continue;
                }
                trace.skip(route, "provider_account_unavailable");
                throw upstreamUnavailable();
            } catch (LlmQuotaStore.Exceeded e) {
                trace.skip(route, e.targetOnly() ? "target_quota_exceeded" : "request_quota_exceeded");
                if (!e.targetOnly() || last || fallbacksTried >= policy.maxFallbacks()) {
                    trace.skipRemaining(
                            routes, index + 1, e.targetOnly() ? "fallback_limit" : "request_quota_exceeded");
                    throw e;
                }
                // No admission row or provider attempt was committed.
                index++;
                repeats = 0;
                retryAccountId = null;
                accountFallback = false;
                accountRefreshes = 0;
                continue;
            } catch (LlmSpendStore.Exceeded e) {
                trace.skip(route, "budget_exceeded");
                var reported = e;
                // Allocated only once a target budget refuses a candidate.
                if (e.targetOnly()) {
                    if (targetDenials == null) targetDenials = new LlmTargetBudgetDenials();
                    // Every candidate refused by its own target budget keeps the first configured refusal.
                    reported = targetDenials.report(route.priority(), e, last, binding != null, attempt, routes.size());
                }
                if (!e.targetOnly()
                        || binding != null
                        || last
                        || retryFailure != null && fallbacksTried >= policy.maxFallbacks()) {
                    trace.skipRemaining(routes, index + 1, "budget_exceeded");
                    throw reported;
                }
                // Admission refused before dispatch. The first eligible target is still the primary.
                if (attempt == 1 && index == primaryIndex) primaryIndex++;
                index++;
                repeats = 0;
                retryAccountId = null;
                accountFallback = false;
                accountRefreshes = 0;
                continue;
            } catch (IOException | Failure e) {
                if (binding != null || (stored && !refundableRejection(e)) || !policy.permits(e)) {
                    trace.skipRemaining(routes, index + 1, "retry_not_permitted");
                    throw e;
                }
                if (attempt >= LlmRetryPolicy.MAX_INFERENCE_ATTEMPTS) {
                    trace.skipRemaining(routes, index + 1, "fallback_limit");
                    throw e;
                }
                if (index > primaryIndex && repeats == 0 && !accountFallback) fallbacksTried++;
                boolean pooledThrottle =
                        account != null && accountPlan.pooled() && e instanceof Failure f && f.upstreamStatus == 429;
                var alternateAccount = pooledThrottle && account.primary() && fallbacksTried < policy.maxFallbacks()
                        ? selectSecondary(accountPlan)
                        : null;
                if (alternateAccount != null) {
                    if (!policy.pauseWithoutProviderHint(adapter.remaining(deadline), request.requestAborted())) {
                        trace.skipRemaining(routes, index + 1, "retry_window_exhausted");
                        throw e;
                    }
                    retryFailure = e;
                    attempt++;
                    fallbacksTried++;
                    repeats = 0;
                    retryAccountId = alternateAccount.id();
                    accountFallback = true;
                    continue;
                }
                boolean sameTarget = !pooledThrottle
                        && repeats < route.routingOptions().retries(route)
                        && (titan == null || titan.fits(attempt + 1));
                if (!sameTarget && (last || fallbacksTried >= policy.maxFallbacks())) {
                    trace.skipRemaining(routes, index + 1, "fallback_limit");
                    throw e;
                }
                boolean retry = pooledThrottle
                        ? policy.pauseWithoutProviderHint(adapter.remaining(deadline), request.requestAborted())
                        : policy.pause(
                                e, sameTarget ? repeats + 1 : 0, adapter.remaining(deadline), request.requestAborted());
                if (!retry) {
                    trace.skipRemaining(routes, index + 1, "retry_window_exhausted");
                    throw e;
                }
                retryFailure = e;
                attempt++;
                if (sameTarget) {
                    repeats++;
                    if (account != null) retryAccountId = account.id();
                } else {
                    index++;
                    repeats = 0;
                    retryAccountId = null;
                    accountFallback = false;
                    accountRefreshes = 0;
                }
                continue;
            }
            if (titan != null) {
                // Leave the retry loop after the first success. Each subsequent input retains the
                // same target but obtains a new health permit, caller check, admission and ledger key.
                response = titan.complete(response, adapter.maxResponseBytes(), item -> {
                    var partKey = new LlmUsageStore.Key(key.requestId(), key.attempt() + item);
                    var permit = continuationHealth(route, accountPlan.pooled(), deadline, abort);
                    try {
                        return dispatch.run(prepared.body(), partKey, permit);
                    } catch (LlmProviderAccountStore.Unavailable
                            | OpenAiChatAdapter.AccountUnavailableAfterAdmission stale) {
                        throw new LlmRegistry.Conflict();
                    }
                });
            }
            LlmChatGuardrails.Output retrieved = null;
            if (prepared.turn() != null) {
                retrieved = continueHeadroom(
                        estimates,
                        prepared,
                        response,
                        providerStarted,
                        route,
                        key,
                        accountPlan.pooled(),
                        chatPolicy,
                        headroomPolicy,
                        headroomRevision,
                        guardRevision,
                        guardScope,
                        dispatch,
                        deadline,
                        abort);
                response = LlmHeadroomEstimates.mark(estimates, retrieved.response());
            }
            trace.skipRemaining(routes, index + 1, "fallback_not_required");
            try {
                if (!chat || gemini != null && GoogleGemini.ADAPTER.equals(route.adapter()))
                    return protocolOutput(protocolGuard, anthropic, response);
                requireCurrentChatPolicy(caller, route, chatPolicy);
                if (retrieved != null && cacheKey == null)
                    return LlmSemanticRouting.Decision.delivered(
                            routingDecision,
                            protocolOutput(protocolGuard, anthropic, projectGemini(gemini, response)),
                            abort);
                var inspected = retrieved != null
                        ? new LlmChatGuardrails.Output(response, retrieved.reusable() && !compressionMatched)
                        : guardrails.inspectOutput(
                                chatPolicy.guardrails(),
                                chatPolicy.externalGuardrails(),
                                chatPolicy.inspectorCredential(),
                                response,
                                "response_format".equals(openAiParameter),
                                deadline,
                                abort,
                                guardRevision,
                                guardScope);
                if (!response.streaming() && (chatPolicy.externalGuardrails() != null || guardScope.active()))
                    guardRevision.run();
                // A compression skip or fail-open reply must not seed the retrieval cache.
                boolean cachedReply = cacheControl.write()
                        && (chatPolicy.headroom() == null || retrieved != null && deadline - System.nanoTime() > 0)
                        && inspected.reusable()
                        && !abort.isAborted()
                        && (cacheBackend == LlmRegistry.CacheBackend.MEMORY || deadline - System.nanoTime() > 0)
                        && chatCache.put(
                                cacheKey, inspected.response(), chatPolicy.cacheTtlSeconds(), cacheBackend, embedding);
                var result = inspected.response();
                if (cacheKey != null)
                    result = cacheHeaders.fresh(
                            result, cacheControl, cachedReply && cacheBackend == LlmRegistry.CacheBackend.SHARED);
                return LlmSemanticRouting.Decision.delivered(
                        routingDecision,
                        protocolOutput(protocolGuard, anthropic, projectGemini(gemini, result)),
                        abort);
            } catch (Exception e) {
                response.abortStream();
                throw e;
            }
        }
        throw new LlmCallerAccess.Denied();
    }

    private ObjectNode geminiBridge(
            GeminiGenerateContent.Request gemini,
            java.util.List<LlmRegistry.Route> routes,
            LlmRegistry.ChatPolicy policy) {
        if (routes.stream().allMatch(route -> GoogleGemini.ADAPTER.equals(route.adapter()))) return null;
        try {
            return OpenAiChatJson.request(gemini.bridge(maxRequestBytes));
        } catch (Failure unsupported) {
            if (GoogleGemini.requiresChatPolicy(policy)
                    || routes.stream().noneMatch(route -> GoogleGemini.ADAPTER.equals(route.adapter())))
                throw unsupported;
            return null;
        }
    }

    private static LlmGuardrailBindings.Surface protocolSurface(
            LlmRegistry.Capability capability,
            AnthropicAction anthropic,
            GeminiGenerateContent.Request gemini,
            OpenAiResponses.Request responses,
            OpenAiTextCompletions.Request completions,
            OpenAiRerank.Request rerank) {
        if (anthropic != null) return LlmGuardrailBindings.Surface.MESSAGES;
        if (gemini != null) return LlmGuardrailBindings.Surface.GEMINI;
        if (responses != null) return LlmGuardrailBindings.Surface.RESPONSES;
        if (completions != null) return LlmGuardrailBindings.Surface.COMPLETIONS;
        if (rerank != null) return LlmGuardrailBindings.Surface.RERANK;
        return switch (capability) {
            case EMBEDDINGS -> LlmGuardrailBindings.Surface.EMBEDDINGS;
            case SPEECH -> LlmGuardrailBindings.Surface.SPEECH;
            case IMAGE_GENERATION -> LlmGuardrailBindings.Surface.IMAGE_GENERATION;
            case IMAGE_EDITING -> LlmGuardrailBindings.Surface.IMAGE_EDITING;
            case AUDIO_TRANSCRIPTION -> LlmGuardrailBindings.Surface.AUDIO_TRANSCRIPTION;
            case AUDIO_TRANSLATION -> LlmGuardrailBindings.Surface.AUDIO_TRANSLATION;
            default -> null;
        };
    }

    private static GatewayResponse protocolOutput(
            LlmProtocolGuardrails guard, AnthropicAction anthropic, GatewayResponse response) throws Exception {
        return guard == null || anthropic == AnthropicAction.COUNT ? response : guard.output(response);
    }

    private GatewayResponse projectGemini(GeminiGenerateContent.Request gemini, GatewayResponse response) {
        return gemini == null ? response : GeminiGenerateContent.response(response, adapter.maxResponseBytes());
    }

    private LlmChatGuardrails.Output continueHeadroom(
            LlmHeadroomEstimates estimates,
            LlmHeadroom.Prepared prepared,
            GatewayResponse response,
            long started,
            LlmRegistry.Route route,
            LlmUsageStore.Key first,
            boolean pooled,
            LlmRegistry.ChatPolicy chatPolicy,
            LlmHeadroom.Policy policy,
            LlmExternalChatInspector.BeforeDispatch authorize,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope,
            HeadroomDispatch dispatch,
            long deadline,
            RequestAbortSignal abort)
            throws Exception {
        var turn = prepared.turn();
        var payload = prepared.body();
        var totals = policy.config().aggregateUsage() ? new LlmHeadroomUsage(turn.wire()) : null;
        boolean reusable = policy.config().cacheRetrieval();
        for (int round = 0; ; round++) {
            long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (response.streaming()) {
                response.abortStream();
                throw LlmHeadroom.error();
            }
            var inspected = guardrails.inspectOutput(
                    chatPolicy.guardrails(),
                    chatPolicy.externalGuardrails(),
                    chatPolicy.inspectorCredential(),
                    response,
                    false,
                    deadline,
                    abort,
                    guardRevision,
                    guardScope);
            reusable &= inspected.reusable();
            var decoded = OpenAiChatJson.requestObject(inspected.response().body());
            if (decoded == null) throw LlmHeadroom.error();
            var receipt = headroom.relay(
                    turn,
                    LlmHeadroomEstimates.forRelay(estimates, decoded),
                    round,
                    elapsed,
                    policy,
                    deadline,
                    abort,
                    authorize);
            var continuation = turn.next(payload, decoded, receipt, round);
            if (continuation == null) {
                authorize.run();
                turn.cleanVisibleResponse(decoded);
                boolean combined = totals != null && round > 0;
                if (combined) totals.apply(decoded);
                if (!combined && turn.wire() != LlmHeadroomTranscript.Wire.RESPONSES)
                    return new LlmChatGuardrails.Output(inspected.response(), false);
                var visible = json(response.status(), decoded);
                if (visible.body().length > adapter.maxResponseBytes()) throw LlmHeadroom.error();
                return new LlmChatGuardrails.Output(
                        visible.withHeaders(inspected.response().headers()),
                        reusable
                                && combined
                                && decoded.hasNonNull("usage")
                                && (estimates == null || !estimates.estimated()));
            }

            if (totals != null) totals.add(decoded.path("usage"));
            reusable &= !inspectHeadroomInput(chatPolicy, continuation, deadline, abort, guardRevision, guardScope);
            if (turn.wire() == LlmHeadroomTranscript.Wire.CHAT) {
                try {
                    OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(continuation));
                } catch (Failure invalid) {
                    throw LlmHeadroom.error();
                }
            }
            var health = continuationHealth(route, pooled, deadline, abort);
            var key = new LlmUsageStore.Key(first.requestId(), first.attempt() + round + 1);
            started = System.nanoTime();
            try {
                response = dispatch.run(continuation, key, health);
            } catch (LlmProviderAccountStore.Unavailable stale) {
                throw new LlmRegistry.Conflict();
            }
            payload = continuation;
        }
    }

    private LlmHealthAttempt continuationHealth(
            LlmRegistry.Route route, boolean pooled, long deadline, RequestAbortSignal abort) throws Exception {
        if (abort.isAborted()) throw new IOException("Request aborted");
        long lease = adapter.remaining(deadline).toMillis() + 1_000;
        if (route.health() == null) return null;
        var store = callers.healthStore();
        var permit = store.acquire(route.health().target(), lease);
        if (permit == null) throw upstreamUnavailable();
        return new LlmHealthAttempt(store, permit, abort, pooled);
    }

    private boolean inspectHeadroomInput(
            LlmRegistry.ChatPolicy chatPolicy,
            ObjectNode body,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope) {
        if (OpenAiChatJson.JSON.writeValueAsBytes(body).length > maxRequestBytes) throw LlmHeadroom.error();
        return guardrails.inspectInput(
                chatPolicy.guardrails(),
                chatPolicy.externalGuardrails(),
                chatPolicy.inspectorCredential(),
                body,
                deadline,
                abort,
                guardRevision,
                guardScope);
    }

    private static AnthropicMessages.Request headroomMessages(ObjectNode body, AnthropicRequestOptions options) {
        try {
            return AnthropicMessages.parseRequest(OpenAiChatJson.JSON.writeValueAsBytes(body), false, options);
        } catch (Failure invalid) {
            throw LlmHeadroom.error();
        }
    }

    private static OpenAiResponses.Request headroomResponses(
            ObjectNode body, OpenAiResponses.Request original, boolean stateful) {
        try {
            var compressed = OpenAiResponses.readRequest(OpenAiChatJson.JSON.writeValueAsBytes(body));
            OpenAiResponses.configure(compressed, stateful);
            return new OpenAiResponses.Request(
                    compressed.body(),
                    compressed.stream(),
                    compressed.tools(),
                    original.bridgeTools(),
                    compressed.media(),
                    original.originalEffort());
        } catch (Failure invalid) {
            throw LlmHeadroom.error();
        }
    }

    @FunctionalInterface
    private interface HeadroomSend {
        LlmCallerAccess.Dispatch<GatewayResponse> bind(ObjectNode body, LlmUsageStore.Key key);
    }

    @FunctionalInterface
    private interface HeadroomDispatch {
        GatewayResponse run(ObjectNode body, LlmUsageStore.Key key, LlmHealthAttempt health) throws Exception;
    }

    private OpenAiResponses.NativeIds responseIds(
            boolean stored,
            LlmResponsesAffinity.Binding binding,
            LlmRegistry.Route route,
            LlmProviderAccountStore.Selection account,
            String credentialId) {
        return !stored && binding == null
                ? OpenAiResponses.NativeIds.UNCHANGED
                : new OpenAiResponses.NativeIds(
                        binding == null ? null : binding.upstreamId(),
                        stored
                                ? id -> affinity.issue(
                                        route,
                                        credentialId,
                                        id,
                                        account == null ? null : account.id(),
                                        account == null ? 0 : account.version())
                                : java.util.function.UnaryOperator.identity());
    }

    private static boolean responsesBridge(LlmRegistry.Route route, OpenAiResponses.Request responses) {
        return responsesBridge(
                route.capability(), route.adapter(), route.baseUrl(), route.responsesSurface(), responses);
    }

    static boolean responsesBridge(
            LlmRegistry.Capability capability,
            String adapter,
            String base,
            LlmResponsesSurface surface,
            OpenAiResponses.Request responses) {
        if (responses == null) return false;
        if (capability == LlmRegistry.Capability.RESPONSES_BRIDGE) return true;
        if (capability != LlmRegistry.Capability.RESPONSES_AUTO) return false;
        return switch (surface) {
            case NATIVE -> false;
            case BRIDGE -> true;
            case AUTO ->
                !LlmResponsesSurface.nativeAdapter(adapter)
                        || responses.bridgeTools() != null && !nativeLiteTarget(adapter, base, responses)
                        || responses.media().audio();
        };
    }

    static boolean nativeLiteTarget(String adapter, String base, OpenAiResponses.Request responses) {
        if (!"openai".equals(adapter)
                || base == null
                || responses.bridgeTools() == null
                || !responses.bridgeTools().canUseNative()) return false;
        try {
            var uri = java.net.URI.create(base);
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "api.openai.com".equalsIgnoreCase(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && ("/v1".equals(uri.getRawPath()) || "/v1/".equals(uri.getRawPath()))
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private boolean supportsNativeRequest(
            LlmRegistry.Route route, ObjectNode body, OpenAiEmbeddings.Request embeddings) {
        if (embeddings != null) {
            if (AzureCohere.ADAPTER.equals(route.adapter())) return AzureCohere.supports(embeddings);
            if (embeddings.body().has("embedding_types")) return false;
            if (GoogleGemini.ADAPTER.equals(route.adapter()))
                return embeddings.textInput() && embeddings.inputType() == null;
            if (embeddings.inputType() != null
                    && !("bedrock".equals(route.adapter()) && BedrockLlm.cohereEmbeddingModel(route.providerModel())))
                return false;
        }
        var provider = adapter.nativeProvider(route.adapter());
        var batch = BedrockTitanBatch.select(route, embeddings);
        if (batch != null) return batch.supported(provider, route.providerModel());
        return provider == null
                || LlmRegistry.supportsModel(route.adapter(), route.capability(), route.providerModel())
                        && provider.supportsRequest(body, embeddings, route.providerModel());
    }

    private LlmCallerStore.Recheck nativeRecheck(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmRegistry.Model model,
            String wire,
            java.net.URI endpoint,
            String secret,
            LlmRegistry.ChatPolicy policy,
            boolean chat) {
        return () ->
                callers.dispatch(caller, route, (freshCredential, freshModel, freshWire, freshBase, freshSecret) -> {
                    if (chat) requireCurrentChatPolicy(caller, route, policy);
                    if (!wire.equals(freshWire)
                            || !secret.equals(freshSecret)
                            || !endpoint.equals(freshBase)
                            || !model.equals(freshModel)) throw new LlmCallerAccess.Denied();
                    return null;
                });
    }

    private GatewayResponse dispatchEnsemble(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            LlmUsageStore.Key key,
            long deadline,
            RequestAbortSignal abort)
            throws Exception {
        if (abort.isAborted()) throw new IOException("Request aborted");
        long leaseMillis = adapter.remaining(deadline).toMillis() + 1_000;
        var observation = callers.routingAttempt(caller, route, LlmRoutingSignal.Kind.CHAT, leaseMillis, false, null);
        LlmHealthAttempt health = null;
        if (route.health() != null) {
            var store = callers.healthStore();
            var permit = store.acquire(route.health().target(), leaseMillis);
            if (permit == null) throw upstreamUnavailable();
            health = new LlmHealthAttempt(store, permit, abort);
        }
        var budget = route.timeouts().budget(deadline, body.path("stream").asBoolean(false));
        long attemptDeadline = budget.attemptDeadline();
        LlmCallerAccess.Dispatch<GatewayResponse> send = (credential, model, wire, endpoint, secret) -> {
            var outbound =
                    LlmRegistry.openAiChatWire(wire) ? route.effortMapping().chat(body) : body;
            requireCurrentChatPolicy(caller, route, policy);
            if (abort.isAborted() || Thread.currentThread().isInterrupted()) throw new IOException("Request aborted");
            adapter.remaining(attemptDeadline);
            if ((model.capability() != LlmRegistry.Capability.CHAT
                            && model.capability() != LlmRegistry.Capability.CHAT_AUDIO_INPUT
                            && model.capability() != LlmRegistry.Capability.CHAT_AUDIO_OUTPUT)
                    || !LlmRegistry.supports(wire, model.capability())) throw new LlmCallerAccess.Denied();
            var nativeProvider = adapter.nativeProvider(wire);
            if (nativeProvider != null) {
                return adapter.invokeNative(
                        nativeProvider,
                        outbound,
                        null,
                        model,
                        endpoint,
                        secret,
                        abort,
                        key,
                        credential,
                        attemptDeadline,
                        nativeRecheck(caller, route, model, wire, endpoint, secret, policy, true));
            }
            if (AzureOpenAi.ADAPTER.equals(wire)) {
                return adapter.invokeAzure(
                        outbound,
                        null,
                        model,
                        endpoint,
                        secret,
                        abort,
                        key,
                        credential,
                        attemptDeadline,
                        false,
                        () -> callers.dispatch(
                                caller, route, (freshCredential, freshModel, freshWire, freshBase, freshSecret) -> {
                                    requireCurrentChatPolicy(caller, route, policy);
                                    if (abort.isAborted()
                                            || Thread.currentThread().isInterrupted())
                                        throw new IOException("Request aborted");
                                    adapter.remaining(attemptDeadline);
                                    if (!model.equals(freshModel)
                                            || !wire.equals(freshWire)
                                            || !endpoint.equals(freshBase)
                                            || !secret.equals(freshSecret)) throw new LlmCallerAccess.Denied();
                                    return null;
                                }));
            }
            return adapter.complete(
                    outbound,
                    model,
                    endpoint,
                    secret,
                    abort,
                    key,
                    credential,
                    attemptDeadline,
                    "anthropic".equals(wire));
        };
        var healthAttempt = health;
        return budget.call(() -> LlmUsageAttempt.withEnsembleRoute(
                observation,
                telemetry,
                route.adapter(),
                () -> healthAttempt == null
                        ? callers.dispatch(caller, route, send)
                        : healthAttempt.execute(() -> callers.dispatch(caller, route, send))));
    }

    private GatewayResponse inspectEnsembleOutput(
            LlmRegistry.ChatPolicy policy,
            GatewayResponse response,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope)
            throws Exception {
        guardRevision.run();
        if (abort.isAborted()) throw new IOException("Request aborted");
        var inspected = guardrails.inspectOutput(
                policy.guardrails(),
                policy.externalGuardrails(),
                policy.inspectorCredential(),
                response,
                false,
                deadline,
                abort,
                guardRevision,
                guardScope);
        if (policy.externalGuardrails() != null || guardScope.active()) guardRevision.run();
        if (abort.isAborted()) throw new IOException("Request aborted");
        return inspected.response();
    }

    private GatewayResponse serveChatCache(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            List<String> requestedTags,
            VertexLlm.Publisher publisher,
            LlmExactChatCache.Key requestKey,
            GatewayResponse cached,
            Double similarity,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch guardRevision,
            LlmChatGuardrails.Scope guardScope)
            throws Exception {
        recheckChatCache(caller, route, policy, body, requestedTags, publisher, requestKey);
        if (abort.isAborted()) throw new IOException("Request aborted");
        var inspected = guardrails.inspectOutput(
                policy.guardrails(),
                policy.externalGuardrails(),
                policy.inspectorCredential(),
                cached,
                requestKey.jsonObject(),
                deadline,
                abort,
                guardRevision,
                guardScope);
        if (!inspected.reusable()) return null;
        // Inspection can wait on an external service, so the route and policy are validated again afterwards.
        if (policy.externalGuardrails() != null || guardScope.active())
            recheckChatCache(caller, route, policy, body, requestedTags, publisher, requestKey);
        if (abort.isAborted()) throw new IOException("Request aborted");
        return cacheHeaders.hit(inspected.response(), similarity);
    }

    static void requireCacheDelivery(OpenAiChatAdapter adapter, RequestAbortSignal abort, long deadline)
            throws IOException {
        if (abort.isAborted()) throw new IOException("Request aborted");
        adapter.remaining(deadline);
    }

    /** Confirms that a cached reply may still be served for this caller, route and request. */
    private void recheckChatCache(
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmRegistry.ChatPolicy policy,
            ObjectNode body,
            List<String> requestedTags,
            VertexLlm.Publisher publisher,
            LlmExactChatCache.Key requestKey)
            throws Exception {
        callers.recheck(caller, route);
        var current = callers.candidates(caller, route.alias());
        var eligible = current.stream()
                .filter(candidate -> publisher == null || publisher.accepts(candidate))
                .filter(current.getFirst().routingTags().selection(requestedTags))
                // A cache hit implies a positive TTL and native Google cannot enforce the Chat policy at lookup,
                // so such a target is excluded from the reusable reply's route list.
                .filter(candidate -> !(candidate.capability() == LlmRegistry.Capability.GEMINI_GENERATE
                        && GoogleGemini.ADAPTER.equals(candidate.adapter())))
                // The lookup key only includes targets that can serve this request, so the recheck must match it.
                .filter(candidate -> supportsNativeRequest(candidate, body, null))
                .toList();
        var currentKey =
                chatCache.requestKey(body, caller.cacheIdentity(), eligible, policy, exactTextBlocks, exactJsonObject);
        if (!requestKey.equals(currentKey)) throw new LlmCallerAccess.Denied();
        requireCurrentChatPolicy(caller, route, policy);
    }

    private static List<String> requestRoutingTags(GatewayRequest request) {
        try {
            return LlmRoutingTags.headers(request.headerValues(LlmRoutingTags.HEADER));
        } catch (IllegalArgumentException invalid) {
            throw Failure.invalid(null, invalid.getMessage());
        }
    }

    // A protocol review can span failover. Check the complete authorized set from before
    // protocol selection, including fallback credentials, independent of transient health.
    static void requireReviewRoutes(List<LlmRegistry.Route> expected, List<LlmRegistry.Route> current) {
        if (expected.size() != current.size()) throw new LlmCallerAccess.Denied();
        for (int i = 0; i < expected.size(); i++) {
            if (!reviewRegistration(expected.get(i)).equals(reviewRegistration(current.get(i))))
                throw new LlmCallerAccess.Denied();
        }
    }

    private static LlmRegistry.Route reviewRegistration(LlmRegistry.Route route) {
        var health = route.health();
        return health == null
                ? route
                : route.withHealth(new LlmHealthStore.Candidate(health.target(), LlmHealthStore.Phase.HEALTHY));
    }

    private void recheckChatPolicy(
            LlmCallerAccess.Caller caller, LlmRegistry.Route route, LlmRegistry.ChatPolicy policy) throws Exception {
        callers.recheck(caller, route);
        var current = callers.candidates(caller, route.alias()).getFirst();
        if (!route.modelId().equals(current.modelId()) || route.modelVersion() != current.modelVersion())
            throw new LlmCallerAccess.Denied();
        requireCurrentChatPolicy(caller, route, policy);
    }

    private void requireCurrentChatPolicy(
            LlmCallerAccess.Caller caller, LlmRegistry.Route route, LlmRegistry.ChatPolicy policy)
            throws SQLException, AuthenticationException {
        var current = callers.chatPolicy(caller, route);
        if (current.version() != policy.version() || current.cacheBackend() != policy.cacheBackend()) {
            throw new Failure(
                    409,
                    "invalid_request_error",
                    "chat_policy_changed",
                    "model",
                    "The model's Chat policy changed. Submit a new request.");
        }
    }

    private static LlmRoutingSignal.Kind observationKind(LlmRegistry.Capability capability, AnthropicAction action) {
        if (action == AnthropicAction.COUNT) return LlmRoutingSignal.Kind.COUNT;
        if (action == AnthropicAction.GENERATE) return LlmRoutingSignal.Kind.MESSAGES;
        return switch (capability) {
            case CHAT, GEMINI_GENERATE, CHAT_AUDIO_INPUT, CHAT_AUDIO_OUTPUT -> LlmRoutingSignal.Kind.CHAT;
            case EMBEDDINGS -> LlmRoutingSignal.Kind.EMBEDDINGS;
            case COMPLETIONS -> LlmRoutingSignal.Kind.COMPLETIONS;
            case FILES, BATCH, FINE_TUNING, VIDEO, REALTIME, FUN_ASR, PASSTHROUGH ->
                throw new IllegalStateException("Capability uses a dedicated route");
            case DECISIONS, SEMANTIC_CLASSIFIER -> LlmRoutingSignal.Kind.DECISIONS;
            case RERANK -> LlmRoutingSignal.Kind.RERANK;
            case SPEECH -> LlmRoutingSignal.Kind.SPEECH;
            case IMAGE_GENERATION -> LlmRoutingSignal.Kind.IMAGE_GENERATION;
            case IMAGE_EDITING -> LlmRoutingSignal.Kind.IMAGE_EDITING;
            case AUDIO_TRANSCRIPTION -> LlmRoutingSignal.Kind.TRANSCRIPTION;
            case AUDIO_TRANSLATION -> LlmRoutingSignal.Kind.TRANSLATION;
            case RESPONSES, RESPONSES_BRIDGE, RESPONSES_AUTO, RESPONSES_STATE -> LlmRoutingSignal.Kind.RESPONSES;
        };
    }

    private static long outputTokens(ObjectNode body) {
        for (var field : List.of("max_completion_tokens", "max_tokens", "max_output_tokens")) {
            var value = body.get(field);
            if (value != null && value.isIntegralNumber() && value.canConvertToInt()) return value.intValue();
        }
        return 256;
    }

    /** No model dispatch. Never reuse provider headers or invent a wait for an unknown phase. */
    private static GatewayResponse blockedTargets(List<LlmRegistry.Route> routes, long started) {
        var failure = upstreamUnavailable();
        var response = error(failure.status, failure.type, failure.code, failure.param, failure.getMessage());
        long earliest = Long.MAX_VALUE;
        for (var route : routes) earliest = Math.min(earliest, route.health().retryAfterMillis());
        // A policy check may have taken longer than the originally observed cooldown.
        long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (earliest <= elapsed) return response;
        var headers = new java.util.HashMap<>(response.headers());
        headers.put("retry-after", Long.toString(Math.ceilDiv(earliest - elapsed, 1_000L)));
        return response.withHeaders(headers);
    }

    private static Failure upstreamUnavailable() {
        return new Failure(
                503,
                "server_error",
                "upstream_unavailable",
                null,
                "All eligible model targets are cooling down or recovering.");
    }

    private static String openAiChatParameter(ObjectNode body) {
        var format = body.path("response_format").path("type");
        if (OpenAiChatJson.textEquals(format, "json_object") || OpenAiChatJson.textEquals(format, "json_schema"))
            return "response_format";
        if (body.has("reasoning_effort")) return "reasoning_effort";
        if (OpenAiChatLogprobs.requested(body)) return "logprobs";
        for (var message : body.path("messages")) {
            if (message.has("reasoning_content")) return "messages";
        }
        return null;
    }

    private List<LlmRegistry.Route> withinBudget(
            LlmCallerAccess.Caller caller, List<LlmRegistry.Route> routes, LlmRequestExplanation trace)
            throws Exception {
        long now = System.currentTimeMillis();
        var blocked = new java.util.HashSet<String>();
        for (var route : routes) {
            var plan = callers.providerAccounts(caller, route);
            var account = selectAccount(plan, null, null);
            if (account == null && !plan.choices().isEmpty()) continue;
            if (callers.budgetExcluded(caller, route, account, now)) blocked.add(route.providerId());
        }
        // Let authoritative admission decide an all-denied result, including any newly released holds.
        if (blocked.isEmpty() || blocked.size() == routes.size()) return routes;
        return trace.filter(routes, route -> !blocked.contains(route.providerId()), "budget_exceeded");
    }

    private static LlmProviderAccountStore.Selection selectAccount(
            LlmProviderAccountStore.Plan plan, LlmResponsesAffinity.Binding binding, String requestedAccount) {
        for (var choice : plan.choices()) {
            if (plan.pooled() && choice.cooldownRemainingMillis() > 0) continue;
            if (requestedAccount != null && !requestedAccount.equals(choice.id())) continue;
            if (binding != null && !binding.matchesAccount(choice.id(), choice.version(), choice.primary())) continue;
            return choice;
        }
        return null;
    }

    private static LlmProviderAccountStore.Selection selectSecondary(LlmProviderAccountStore.Plan plan) {
        return plan.choices().stream()
                .filter(choice -> !choice.primary() && choice.cooldownRemainingMillis() <= 0)
                .findFirst()
                .orElse(null);
    }

    private static AnthropicMessages.Request anthropicBody(GatewayRequest request, AnthropicAction action) {
        return AnthropicMessages.parseRequest(
                request.body(), action == AnthropicAction.COUNT, AnthropicRequestOptions.read(request));
    }

    // These failures can lead to another admission, so the current lease must settle synchronously.
    static boolean safeToRetry(Throwable e) {
        return LlmRetryPolicy.preDispatchFailure(e)
                || e instanceof LlmTargetTimeouts.Expired
                || (e instanceof Failure failure && LlmRetryPolicy.providerRejection(failure.upstreamStatus));
    }

    static boolean refundableRejection(Throwable e) {
        return LlmRetryPolicy.preDispatchFailure(e) || e instanceof Failure failure && failure.upstreamStatus == 429;
    }

    static GatewayResponse spendLimitHeaders(GatewayResponse response, LlmSpendStore.Exceeded budget) {
        var headers = new java.util.HashMap<>(response.headers());
        headers.put("retry-after", Long.toString(budget.retryAfter()));
        if (budget.resetsAtMs() > 0) {
            headers.put("x-clever-budget-period", budget.period().wireName());
            headers.put("x-clever-budget-resets-at-ms", Long.toString(budget.resetsAtMs()));
        }
        return response.withHeaders(headers).withNoStore();
    }

    private GatewayHandler guarded(GatewayHandler handler) {
        return request -> {
            try {
                return handler.handle(request);
            } catch (AuthenticationException e) {
                recordSecurity(Outcome.CREDENTIAL_REJECTED);
                return error(
                        401, "authentication_error", "invalid_api_key", null, "A valid Clever API token is required.");
            } catch (LlmCallerAccess.IpRestricted e) {
                recordSecurity(Outcome.ACCESS_DENIED);
                return error(
                        403,
                        "permission_error",
                        "ip_restricted",
                        "model",
                        "The client IP is not allowed for this model.");
            } catch (LlmCallerAccess.Denied e) {
                recordSecurity(Outcome.ACCESS_DENIED);
                return error(403, "permission_error", "model_access_denied", "model", "Model access denied.");
            } catch (LlmRegistry.Conflict e) {
                return error(403, "permission_error", "model_access_denied", "model", "Model access denied.");
            } catch (LlmSpendStore.Exceeded e) {
                recordSecurity(Outcome.BUDGET_EXCEEDED);
                var response = error(429, "rate_limit_error", "budget_exceeded", null, e.getMessage());
                return spendLimitHeaders(response, e);
            } catch (LlmSpendStore.PriceChanged e) {
                return error(503, "server_error", "routing_price_changed", null, e.getMessage())
                        .withNoStore();
            } catch (LlmBillingHealth.Unverified e) {
                return error(503, "server_error", "budget_unverified", null, e.getMessage())
                        .withNoStore();
            } catch (LlmSpendStore.PriceRequired e) {
                return error(503, "server_error", "budget_price_unavailable", null, e.getMessage())
                        .withNoStore();
            } catch (LlmQuotaStore.Exceeded e) {
                recordSecurity(Outcome.QUOTA_EXCEEDED);
                return LlmRateLimitHeaders.rejected(
                        error(429, "rate_limit_error", "quota_exceeded", null, "LLM quota exceeded."), e);
            } catch (Failure e) {
                var response = error(e.status, e.type, e.code, e.param, e.getMessage());
                if (e.upstreamStatus == 429) LlmRequestExplanation.failure(LlmRequestExplanation.throttleReason(e));
                else if (e.upstreamStatus == 503 || e.upstreamStatus == 529)
                    LlmRequestExplanation.failure("upstream_overloaded");
                return response;
            } catch (HttpTimeoutException e) {
                return error(504, "server_error", "upstream_timeout", null, "The model provider timed out.");
            } catch (IOException | IllegalArgumentException e) {
                return error(502, "server_error", "upstream_error", null, "The model provider request failed.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return error(503, "server_error", "request_interrupted", null, "The request was interrupted.");
            } catch (AuthenticationStoreUnavailableException
                    | icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException
                    | SQLException e) {
                return error(
                        503,
                        "server_error",
                        "service_unavailable",
                        null,
                        "Model authorization is temporarily unavailable.");
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error("OpenAiApi.handle", e);
                return error(500, "server_error", "internal_error", null, "The request could not be completed.");
            }
        };
    }

    private void recordSecurity(Outcome outcome) {
        var trace = LlmRequestExplanation.currentOrNull();
        String correlation = trace == null ? null : trace.requestId();
        String subject = trace == null ? null : trace.auditSubject();
        securityAudit.record(Operation.LLM, outcome, subject, correlation);
    }

    static GatewayResponse json(int status, JsonNode value) {
        return new GatewayResponse(status, JSON_HEADERS, OpenAiChatJson.JSON.writeValueAsBytes(value));
    }

    private static GatewayResponse error(int status, String type, String code, String param, String message) {
        LlmRequestExplanation.failure(code);
        ObjectNode body = OpenAiChatJson.JSON.createObjectNode();
        ObjectNode detail = body.putObject("error")
                .put("message", message)
                .put("type", type)
                .put("code", code);
        if (param == null) detail.putNull("param");
        else detail.put("param", param);
        var response = json(status, body);
        if (status != 401) return response;
        return response.withHeaders(Map.of(
                "content-type",
                "application/json; charset=utf-8",
                "cache-control",
                "no-store",
                "pragma",
                "no-cache",
                "www-authenticate",
                "Bearer"));
    }

    static final class Failure extends RuntimeException {
        final int status;
        final String type, code, param;
        final int upstreamStatus;
        final long retryAfterMs;
        final boolean quotaExhausted;

        Failure(int status, String type, String code, String param, String message) {
            this(status, type, code, param, message, 0, 0, false);
        }

        private Failure(
                int status,
                String type,
                String code,
                String param,
                String message,
                int upstreamStatus,
                long retryAfterMs,
                boolean quotaExhausted) {
            super(message);
            this.status = status;
            this.type = type;
            this.code = code;
            this.param = param;
            this.upstreamStatus = upstreamStatus;
            this.retryAfterMs = retryAfterMs;
            this.quotaExhausted = quotaExhausted;
        }

        static Failure rejectedByProvider(int status, long retryAfterMs) {
            return rejectedByProvider(status, retryAfterMs, false);
        }

        static Failure rejectedByProvider(int status, long retryAfterMs, boolean quotaExhausted) {
            if (status == 429)
                return new Failure(
                        429,
                        "rate_limit_error",
                        "upstream_rate_limit",
                        null,
                        "The model provider rate limit was reached.",
                        status,
                        retryAfterMs,
                        quotaExhausted);
            return new Failure(
                    502,
                    "server_error",
                    "upstream_error",
                    null,
                    "The model provider returned an invalid response.",
                    status,
                    retryAfterMs,
                    false);
        }

        static Failure invalid(String param, String message) {
            return new Failure(400, "invalid_request_error", "invalid_request", param, message);
        }

        static Failure tooLarge() {
            return new Failure(
                    413, "invalid_request_error", "request_too_large", null, "The LLM request exceeds the size limit.");
        }

        static Failure provider() {
            return new Failure(
                    502, "server_error", "upstream_error", null, "The model provider returned an invalid response.");
        }
    }
}
