package icu.funkye.clever.routing;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

public final class Router {
    private static final RequestBinding<McpHttpSelection> MCP_HTTP_SELECTION = new RequestBinding<>();

    public enum McpMessageKind {
        EXTENSION,
        CANCELLATION,
        LOCAL_READ,
        LOCAL_LEGACY,
        /** Retained for callers compiled against the earlier local-fetch selector. */
        LOCAL_AUTH_REJECTED,
        LLM,
        DIRECT_TOOL_CALL,
        DIRECT_LEGACY,
        SNAPSHOT_AUTH_REJECTED,
        OTHER
    }

    public record McpHttpSelection(
            McpHttpSnapshot snapshot,
            McpMessageKind classification,
            java.util.concurrent.atomic.AtomicBoolean actionStarted,
            java.util.concurrent.atomic.AtomicReference<String> mcpRequestId,
            AuthService.VerifiedLocalToken verified) {
        public McpHttpSelection(McpHttpSnapshot snapshot, McpMessageKind classification) {
            this(snapshot, classification, new java.util.concurrent.atomic.AtomicBoolean());
        }

        public McpHttpSelection(
                McpHttpSnapshot snapshot,
                McpMessageKind classification,
                java.util.concurrent.atomic.AtomicBoolean actionStarted,
                java.util.concurrent.atomic.AtomicReference<String> mcpRequestId) {
            this(snapshot, classification, actionStarted, mcpRequestId, null);
        }

        public static McpHttpSelection forTool(
                McpHttpSnapshot snapshot, McpMessageKind classification, AuthService.VerifiedLocalToken verified) {
            return new McpHttpSelection(
                    snapshot,
                    classification,
                    new java.util.concurrent.atomic.AtomicBoolean(),
                    new java.util.concurrent.atomic.AtomicReference<>(),
                    verified);
        }

        /** Preserve the previously published constructor for callers tracking handler start. */
        public McpHttpSelection(
                McpHttpSnapshot snapshot,
                McpMessageKind classification,
                java.util.concurrent.atomic.AtomicBoolean actionStarted) {
            this(snapshot, classification, actionStarted, new java.util.concurrent.atomic.AtomicReference<String>());
        }
    }

    /**
     * The identity an authenticated handler verified for the current request, recorded at most once. Instances are
     * created by the LLM configuration only, so requests that never authenticate a caller allocate nothing. The
     * holder is private and final, so nothing outside this class can reach it to replace or clear it.
     */
    public static final class CallerBinding {
        private final java.util.concurrent.atomic.AtomicReference<Object> identity =
                new java.util.concurrent.atomic.AtomicReference<>();

        /** Records {@code identity}; the first recording counts and any later call is ignored. */
        public void bind(Object identity) {
            this.identity.compareAndSet(null, Objects.requireNonNull(identity));
        }

        private Object identity() {
            return identity.get();
        }
    }

    /** A selected domain and generation, checked against that same domain throughout dispatch. */
    public record McpHttpSnapshot(
            Object generation,
            Supplier<?> current,
            PluginRuntimeStore.Snapshot enabledRejectedHooks,
            CallerBinding callerBinding,
            java.util.function.Predicate<Object> carriesIdentity) {
        public McpHttpSnapshot(Object generation, Supplier<?> current) {
            this(generation, current, null, null, null);
        }

        public McpHttpSnapshot(
                Object generation, Supplier<?> current, PluginRuntimeStore.Snapshot enabledRejectedHooks) {
            this(generation, current, enabledRejectedHooks, null, null);
        }

        public McpHttpSnapshot {
            Objects.requireNonNull(generation);
            Objects.requireNonNull(current);
        }

        /**
         * The generation must be current. When the handler has recorded an authenticated caller for this request,
         * a changed generation is accepted only if the newest publication still carries that caller's identity;
         * otherwise the generation alone decides, as it does for every other request.
         */
        public void requireCurrent() {
            if (current.get() == generation) return;
            CallerBinding binding = callerBinding;
            if (binding == null || carriesIdentity == null || !carriesIdentity.test(binding.identity()))
                throw new SnapshotUnavailableException();
        }

        /**
         * Records the identity of the subject the handler just authenticated. Called only by the authenticated LLM
         * path with a value it derived itself, never from request input. Does nothing when this request carries no
         * binding, which is the case for every non-LLM request.
         */
        public void bindCaller(Object identity) {
            if (callerBinding != null) callerBinding.bind(identity);
        }
    }

    private static final List<String> REQUEST_INTEGRITY_HEADERS = List.of(
            "host",
            "origin",
            "authorization",
            "x-api-key",
            "x-goog-api-key",
            "sec-websocket-protocol",
            "clever-workload-authorization",
            "mcp-session-id",
            "mcp-protocol-version",
            "mcp-method",
            "mcp-name",
            "x-context-forge-gateway-id");
    private static final List<String> MCP_REPRESENTATION_HEADERS = List.of("content-type", "accept");
    private static final List<String> A2A_JSON_HEADERS = List.of("content-type");
    private static final String MCP_PARAM_PREFIX = "mcp-param-";
    private static final String SERVER_MCP_PREFIX = "/servers/";
    private static final String SERVER_MCP_SUFFIX = "/mcp";
    private static final String A2A_PREFIX = "/a2a/";

    private final List<Route> routes = new CopyOnWriteArrayList<>();
    private GatewayHandler fallback;
    private Function<GatewayRequest, String> llmUrlRewrites;
    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;
    private final PluginPipeline httpPlugins;
    private final java.util.function.Predicate<GatewayRequest> internalRequest;
    private final Supplier<PluginRuntimeStore.Snapshot> a2aPluginSnapshot;
    private BiFunction<GatewayRequest, Boolean, McpHttpSelection> mcpHttpSnapshot;
    private Runnable mcpSnapshotCredentialRejected = () -> {};
    private BiFunction<GatewayRequest, Boolean, McpHttpSelection> llmHttpSnapshot;

    public Router() {
        this(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), PluginPipeline.disabled());
    }

    public Router(PlatformRuntimeMetrics metrics) {
        this(metrics, TelemetryTracer.disabled(), PluginPipeline.disabled());
    }

    public Router(PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this(metrics, tracer, PluginPipeline.disabled());
    }

    public Router(PlatformRuntimeMetrics metrics, TelemetryTracer tracer, PluginPipeline httpPlugins) {
        this(metrics, tracer, httpPlugins, request -> false);
    }

    public Router(
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PluginPipeline httpPlugins,
            java.util.function.Predicate<GatewayRequest> internalRequest) {
        this(metrics, tracer, httpPlugins, internalRequest, null);
    }

    /** A non-null supplier opts direct A2A HTTP hooks into snapshot-based runtime overrides. */
    public Router(
            PlatformRuntimeMetrics metrics,
            TelemetryTracer tracer,
            PluginPipeline httpPlugins,
            java.util.function.Predicate<GatewayRequest> internalRequest,
            Supplier<PluginRuntimeStore.Snapshot> a2aPluginSnapshot) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.httpPlugins = Objects.requireNonNull(httpPlugins, "httpPlugins");
        this.internalRequest = Objects.requireNonNull(internalRequest, "internalRequest");
        this.a2aPluginSnapshot = a2aPluginSnapshot;
    }

    /** Identifies traffic that skips HTTP plugin hooks after wire security validation. */
    public boolean isInternalRequest(GatewayRequest request) {
        return "/health".equals(RequestPathSemantics.normalizeForRouting(request.path()))
                || internalRequest.test(request);
    }

    /** Install before the server starts. Null selections retain the existing HTTP plugin path. */
    public void configureMcpHttpSnapshot(BiFunction<GatewayRequest, Boolean, McpHttpSelection> selector) {
        if (mcpHttpSnapshot != null) throw new IllegalStateException("MCP HTTP snapshot already configured");
        mcpHttpSnapshot = Objects.requireNonNull(selector);
    }

    /** Install once before listening. Only the LLM adapter interprets operator rules. */
    public void configureLlmUrlRewrites(Function<GatewayRequest, String> selector) {
        if (llmUrlRewrites != null) throw new IllegalStateException("LLM URL rewrites already configured");
        llmUrlRewrites = Objects.requireNonNull(selector);
    }

    /** Return the original request for no match or a protected source, null for an invalid matched target. */
    public GatewayRequest rewriteLlmRequest(GatewayRequest request) {
        if (llmUrlRewrites == null) return request;
        String target = llmUrlRewrites.apply(request);
        if (request.path().equals(target) || registeredPath(request.path())) return request;
        if (target == null) return null;
        var effective = request.withRoutedPath(target);
        if (isLlmHttpEndpoint(effective)) {
            return lookup(request.method(), target) == null ? null : effective;
        }
        return fallback != null && !registeredPath(target) ? effective : null;
    }

    /** Install before the server starts; LLM selection uses its own composite snapshot. */
    public void configureLlmHttpSnapshot(BiFunction<GatewayRequest, Boolean, McpHttpSelection> selector) {
        if (llmHttpSnapshot != null) throw new IllegalStateException("LLM HTTP snapshot already configured");
        llmHttpSnapshot = Objects.requireNonNull(selector);
    }

    /** Install before the server starts. Receives only selector rejections that terminate dispatch. */
    public void mcpSnapshotCredentialRejected(Runnable observer) {
        mcpSnapshotCredentialRejected = Objects.requireNonNull(observer);
    }

    /** Authentication failed on the selected, current MCP snapshot; never retry it through JDBC. */
    public static final class McpHttpAuthenticationRejected extends RuntimeException {}

    public GatewayResponse withMcpHttpSnapshot(
            GatewayRequest request, GatewayResponse rejected, Callable<GatewayResponse> action) throws Exception {
        var selector = isLlmHttpCandidate(request) ? llmHttpSnapshot : mcpHttpSnapshot;
        if (selector == null) return action.call();
        McpHttpSelection selection;
        try {
            selection = selector.apply(request, rejected != null);
        } catch (McpHttpAuthenticationRejected invalid) {
            if (rejected != null) return rejected;
            mcpSnapshotCredentialRejected.run();
            return mcpAuthenticationRejected();
        } catch (SnapshotUnavailableException unavailable) {
            return rejected != null ? rejected : mcpSnapshotUnavailable();
        }
        if (selection == null) return action.call();
        McpHttpSnapshot selected = selection.snapshot();
        try {
            return MCP_HTTP_SELECTION.call(selection, () -> {
                if (selected != null) selected.requireCurrent();
                GatewayResponse response = action.call();
                try {
                    if (selected != null) selected.requireCurrent();
                } catch (SnapshotUnavailableException stale) {
                    if (selection.classification() == McpMessageKind.LLM && response != null) response.abortStream();
                    throw stale;
                }
                return response;
            });
        } catch (SnapshotUnavailableException unavailable) {
            if (rejected != null) return rejected;
            if (selection.classification() == McpMessageKind.LLM
                    && selection.actionStarted().get()) return llmOutcomeUnknown();
            if (selection.classification() == McpMessageKind.DIRECT_TOOL_CALL
                    && selection.actionStarted().get())
                return mcpToolOutcomeUnknown(selection.mcpRequestId().get());
            return mcpSnapshotUnavailable();
        }
    }

    public static boolean hasSelectedMcpHttpSnapshot() {
        return selectedMcpHttpSnapshot() != null;
    }

    private static McpHttpSnapshot selectedMcpHttpSnapshot() {
        var selection = MCP_HTTP_SELECTION.current();
        return selection == null ? null : selection.snapshot();
    }

    /** Return a stable challenge after a snapshot-authenticated local fetch is rejected. */
    public static GatewayResponse mcpAuthenticationRejected() {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-mcp\""),
                "{\"detail\":\"Unauthorized\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Only share signature verification within the selected generation. AuthService rechecks the exact
     * credential, issuer instance, lifetime and current authorization on each authentication. */
    public static AuthService.VerifiedLocalToken verifiedMcpCredential(Object generation) {
        var selection = MCP_HTTP_SELECTION.current();
        if (selection == null
                || selection.snapshot() == null
                || selection.snapshot().generation() != generation) return null;
        return selection.verified();
    }

    public static McpMessageKind mcpMessageKind() {
        var selection = MCP_HTTP_SELECTION.current();
        return selection == null ? null : selection.classification();
    }

    /** Once handling begins, a later policy change may have followed a side effect. */
    public static void markLlmHandlerStarted() {
        var selection = MCP_HTTP_SELECTION.current();
        if (selection != null && selection.classification() == McpMessageKind.LLM)
            selection.actionStarted().set(true);
    }

    /** Called only after the MCP parser has validated the complete request and its required ID. */
    public static void markDirectToolCallStarted(tools.jackson.databind.JsonNode id) {
        var selection = MCP_HTTP_SELECTION.current();
        if (selection != null && selection.classification() == McpMessageKind.DIRECT_TOOL_CALL && id != null) {
            selection.mcpRequestId().set(id.toString());
            selection.actionStarted().set(true);
        }
    }

    private static GatewayResponse mcpToolOutcomeUnknown(String id) {
        return GatewayResponse.json(
                        200,
                        "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"error\":{\"code\":-32003,\"message\":\"Authorization changed during Tool execution; do not retry automatically\","
                                + "\"data\":{\"outcome\":\"unknown\",\"retryable\":false}}}")
                .withHeaders(Map.of("content-type", "application/json; charset=utf-8", "x-should-retry", "false"));
    }

    public static GatewayResponse llmOutcomeUnknown() {
        return GatewayResponse.json(
                        409, "{\"error\":{\"code\":\"policy_changed\",\"outcome\":\"unknown\",\"retryable\":false}}")
                .withHeaders(Map.of("content-type", "application/json; charset=utf-8", "x-should-retry", "false"))
                .withNoStore();
    }

    /** Apply the same policy to WebSocket setup; discard a session if the selected generation changes. */
    public <T> T withLlmHttpSnapshot(
            GatewayRequest request,
            Callable<T> action,
            java.util.function.Consumer<T> discard,
            java.util.function.Function<Boolean, T> unavailable)
            throws Exception {
        if (llmHttpSnapshot == null || !isLlmHttpEndpoint(request)) return action.call();
        McpHttpSelection selection = null;
        try {
            selection = llmHttpSnapshot.apply(request, false);
            if (selection == null || selection.snapshot() == null) return action.call();
            var selected = selection.snapshot();
            var bound = selection;
            return MCP_HTTP_SELECTION.call(bound, () -> {
                selected.requireCurrent();
                T result = action.call();
                try {
                    selected.requireCurrent();
                } catch (SnapshotUnavailableException stale) {
                    discard.accept(result);
                    throw stale;
                }
                return result;
            });
        } catch (SnapshotUnavailableException stale) {
            return unavailable.apply(
                    selection != null && selection.actionStarted().get());
        }
    }

    /** The caller captures this lease so pre-dispatch checks work on transport threads too. */
    public static McpHttpSnapshot selectedLlmHttpSnapshot() {
        var selection = MCP_HTTP_SELECTION.current();
        return selection != null && selection.classification() == McpMessageKind.LLM ? selection.snapshot() : null;
    }

    public static boolean isLlmHttpEndpoint(GatewayRequest request) {
        String path = RequestPathSemantics.normalizeForRouting(request.path());
        if (SetHolder.LLM_PATHS.contains(path)) return true;
        return path.startsWith("/v1/models/")
                || path.startsWith("/v1beta/models/")
                || path.startsWith("/v1beta1/projects/") && path.contains("/publishers/google/models/")
                || path.startsWith("/v1/passthrough/")
                || path.startsWith("/v1/files/")
                || path.startsWith("/v1/videos/")
                || path.startsWith("/v1/batches/")
                || path.startsWith("/v1/fine_tuning/jobs/");
    }

    private boolean isLlmHttpCandidate(GatewayRequest request) {
        if (isLlmHttpEndpoint(request)) return true;
        if (llmHttpSnapshot == null || fallback == null || isMcpHttpEndpoint(request)) return false;
        return !registeredPath(request.path());
    }

    private static final class SetHolder {
        private static final java.util.Set<String> LLM_PATHS = java.util.Set.of(
                "/v1/models",
                "/v1/request-explanations",
                "/v1/realtime",
                "/api-ws/v1/inference",
                "/v1/chat/completions",
                "/v1/completions",
                "/v1/embeddings",
                "/v1/audio/speech",
                "/v1/audio/transcriptions",
                "/v1/audio/translations",
                "/v1/images/generations",
                "/v1/images/edits",
                "/v1/decisions",
                "/v1/systemone",
                "/v1/rerank",
                "/v1/responses",
                "/v1/messages",
                "/v1/messages/count_tokens",
                "/v1/files",
                "/v1/videos",
                "/v1/batches",
                "/v1/fine_tuning/jobs");
    }

    public static boolean isMcpHttpEndpoint(GatewayRequest request) {
        if (!"POST".equals(request.method())) return false;
        String path = RequestPathSemantics.normalizeForRouting(request.path());
        return normalizedMcpEndpoint(path);
    }

    /** Use the routing normalizer when recognizing the root MCP endpoint. */
    public static boolean isRootMcpHttpEndpoint(GatewayRequest request) {
        return "/mcp".equals(RequestPathSemantics.normalizeForRouting(request.path()));
    }

    public static void requireMcpHttpSnapshot(Object generation) {
        var selected = selectedMcpHttpSnapshot();
        if (selected == null) return;
        selected.requireCurrent();
        if (selected.generation() != generation) throw new SnapshotUnavailableException();
    }

    public static GatewayResponse mcpSnapshotUnavailable() {
        return GatewayResponse.json(503, "{\"detail\":\"Data-plane snapshot unavailable\"}");
    }

    public GatewayRequest beforeHttp(GatewayRequest request) {
        var selected = selectedMcpHttpSnapshot();
        if (selected != null) {
            selected.requireCurrent();
            if (selected.enabledRejectedHooks() == null) return request;
            var transformed = httpPlugins.beforeHttp(request, selected.enabledRejectedHooks());
            selected.requireCurrent();
            return transformed == request ? request : restoreRequestIntegrityHeaders(request, transformed);
        }
        GatewayRequest transformed;
        try {
            transformed = useA2aPluginSnapshot(request)
                    ? httpPlugins.beforeHttp(request, a2aPluginSnapshot.get())
                    : httpPlugins.beforeHttp(request);
        } catch (SnapshotUnavailableException unavailable) {
            // HTTP hooks are best-effort. The A2A handler still checks its authorization snapshot.
            return request;
        }
        return transformed == request ? request : restoreRequestIntegrityHeaders(request, transformed);
    }

    public GatewayResponse afterHttp(GatewayRequest request, GatewayResponse response) {
        GatewayResponse transformed;
        var selected = selectedMcpHttpSnapshot();
        try {
            if (selected != null) {
                selected.requireCurrent();
                transformed = selected.enabledRejectedHooks() == null
                        ? response
                        : httpPlugins.afterHttp(request, response, selected.enabledRejectedHooks());
            } else {
                transformed = useA2aPluginSnapshot(request)
                        ? httpPlugins.afterHttp(request, response, a2aPluginSnapshot.get())
                        : httpPlugins.afterHttp(request, response);
            }
        } catch (SnapshotUnavailableException unavailable) {
            if (selected != null) {
                if (mcpMessageKind() == McpMessageKind.LLM) response.abortStream();
                throw unavailable;
            }
            transformed = response;
        }
        // A post-response plugin may add ordinary headers, but must never
        // replace or strip a route's explicit no-store confidentiality policy.
        if (hasNoStore(response.headers())
                && (!hasSingleHeader(transformed.headers(), "cache-control", "no-store")
                        || !hasSingleHeader(transformed.headers(), "pragma", "no-cache"))) {
            return transformed.withNoStore();
        }
        return transformed;
    }

    private boolean useA2aPluginSnapshot(GatewayRequest request) {
        return a2aPluginSnapshot != null
                && httpPlugins.hasInstalledPlugins()
                && "POST".equals(request.method())
                && directA2aInvocationPath(RequestPathSemantics.normalizeForRouting(request.path()));
    }

    public void get(String path, GatewayHandler handler) {
        add("GET", path, handler);
    }

    public void post(String path, GatewayHandler handler) {
        add("POST", path, handler);
    }

    public void put(String path, GatewayHandler handler) {
        add("PUT", path, handler);
    }

    public void patch(String path, GatewayHandler handler) {
        add("PATCH", path, handler);
    }

    public void delete(String path, GatewayHandler handler) {
        add("DELETE", path, handler);
    }

    public void options(String path, GatewayHandler handler) {
        add("OPTIONS", path, handler);
    }

    public void getPrefix(String path, GatewayHandler handler) {
        PathPattern pattern = PathPattern.prefix(path);
        routes.add(new Route("GET", pattern, observed("GET", pattern.metricLabel(), handler)));
    }

    public RouteMatch lookup(String method, String path) {
        String normalized = RequestPathSemantics.normalizeForRouting(path);
        for (Route route : routes) {
            if (!route.method.equals(method)) continue;
            Map<String, String> params = route.pattern.match(normalized);
            if (params != null) return new RouteMatch(route.handler, params);
        }
        return null;
    }

    public void fallback(GatewayHandler handler) {
        if (fallback != null) throw new IllegalStateException("An HTTP fallback handler is already registered");
        fallback = Objects.requireNonNull(handler);
    }

    public GatewayResponse handleFallback(GatewayRequest request) throws Exception {
        if (fallback == null || registeredPath(request.path())) return null;
        return fallback.handle(request);
    }

    /** A path registered for any method cannot become a mount or an incoming alias for another method. */
    private boolean registeredPath(String path) {
        String normalized = RequestPathSemantics.normalizeForRouting(path);
        for (Route route : routes) {
            if (route.pattern.match(normalized) != null) return true;
        }
        return false;
    }

    private void add(String method, String path, GatewayHandler handler) {
        PathPattern pattern = PathPattern.exact(path);
        routes.add(new Route(method, pattern, observed(method, pattern.metricLabel(), handler)));
    }

    private GatewayHandler observed(String method, String routeTemplate, GatewayHandler delegate) {
        Objects.requireNonNull(delegate, "handler");
        return request -> {
            long started = metrics.startTimer();
            TelemetryTracer.SpanScope span = tracer.startServerSpan(request, method, routeTemplate);
            try {
                GatewayResponse response = delegate.handle(request);
                int status = response == null ? 500 : response.status();
                span.setHttpStatus(status, false);
                metrics.observeHttp(method, routeTemplate, status, started);
                return response;
            } catch (AuthenticationStoreUnavailableException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/routing/Router.java:126", unavailable);
                span.markError();
                span.setHttpStatus(503, false);
                metrics.observeHttp(method, routeTemplate, 503, started);
                String body = tools.jackson.databind.node.JsonNodeFactory.instance
                        .objectNode()
                        .put("detail", unavailable.getMessage())
                        .toString();
                return GatewayResponse.json(503, body).withNoStore();
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/routing/Router.java:137", failure);
                span.markError();
                span.setHttpStatus(500, false);
                metrics.observeHttp(method, routeTemplate, 500, started);
                throw failure;
            } finally {
                span.close();
            }
        };
    }

    private static GatewayRequest restoreRequestIntegrityHeaders(GatewayRequest original, GatewayRequest transformed) {
        Map<String, List<String>> headers = new LinkedHashMap<>(transformed.headers());
        boolean changed = false;
        for (String header : REQUEST_INTEGRITY_HEADERS) {
            List<String> originalValues = original.headerValues(header);
            List<String> transformedValues = transformed.headerValues(header);
            if (originalValues.equals(transformedValues)) continue;
            changed = true;
            if (originalValues.isEmpty()) headers.remove(header);
            else headers.put(header, originalValues);
        }

        // Content-Type selects the request representation and Accept declares the client's response capabilities.
        // MCP protects both fields, while strict A2A JSON ingress protects its
        // Content-Type. HTTP plugins must not repair an invalid wire value or
        // synthesize a missing one before either protocol's validator runs.
        boolean mcpEndpoint = mcpTransportEndpoint(original.path());
        if (mcpEndpoint || a2aJsonEndpoint(original.method(), original.path())) {
            for (String header : mcpEndpoint ? MCP_REPRESENTATION_HEADERS : A2A_JSON_HEADERS) {
                List<String> originalValues = original.headerValues(header);
                List<String> transformedValues = transformed.headerValues(header);
                if (originalValues.equals(transformedValues)) continue;
                changed = true;
                if (originalValues.isEmpty()) headers.remove(header);
                else headers.put(header, originalValues);
            }
        }

        // Mcp-Param-* is open-ended by schema, so it cannot be protected by a fixed-name set. Existing wire values
        // are immutable across HTTP_PRE_REQUEST and a plugin must not invent new parameter headers; otherwise the
        // transport metadata can disagree with the JSON-RPC arguments that MCP validation/dispatch authorized.
        for (String header : new ArrayList<>(headers.keySet())) {
            if (!header.startsWith(MCP_PARAM_PREFIX)) continue;
            List<String> originalValues = original.headerValues(header);
            List<String> transformedValues = headers.get(header);
            if (originalValues.equals(transformedValues)) continue;
            changed = true;
            if (originalValues.isEmpty()) headers.remove(header);
            else headers.put(header, originalValues);
        }
        for (Map.Entry<String, List<String>> entry : original.headers().entrySet()) {
            if (!entry.getKey().startsWith(MCP_PARAM_PREFIX) || headers.containsKey(entry.getKey())) continue;
            headers.put(entry.getKey(), entry.getValue());
            changed = true;
        }
        return changed ? transformed.withHeaders(headers) : transformed;
    }

    private static boolean a2aJsonEndpoint(String method, String path) {
        if (!"POST".equals(method) && !"PUT".equals(method)) return false;
        String normalized = RequestPathSemantics.normalizeForRouting(path);
        if ("POST".equals(method)) return "/a2a".equals(normalized) || directA2aInvocationPath(normalized);
        return normalized.startsWith(A2A_PREFIX)
                && normalized.length() > A2A_PREFIX.length()
                && normalized.indexOf('/', A2A_PREFIX.length()) < 0;
    }

    private static boolean directA2aInvocationPath(String normalized) {
        if (!normalized.startsWith(A2A_PREFIX)) return false;
        int selectorEnd = normalized.indexOf('/', A2A_PREFIX.length());
        if (selectorEnd <= A2A_PREFIX.length()) return false;
        String action = normalized.substring(selectorEnd + 1);
        return "invoke".equals(action) || "jsonrpc".equals(action);
    }

    private static boolean hasNoStore(Map<String, String> headers) {
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!"cache-control".equalsIgnoreCase(entry.getKey())) continue;
            for (String directive : entry.getValue().split(",")) {
                if ("no-store".equalsIgnoreCase(directive.trim())) return true;
            }
        }
        return false;
    }

    private static boolean hasSingleHeader(Map<String, String> headers, String name, String value) {
        boolean found = false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!name.equalsIgnoreCase(entry.getKey())) continue;
            if (found || !value.equalsIgnoreCase(entry.getValue())) return false;
            found = true;
        }
        return found;
    }

    private static boolean mcpTransportEndpoint(String path) {
        return normalizedMcpEndpoint(RequestPathSemantics.normalizeForRouting(path));
    }

    private static boolean normalizedMcpEndpoint(String normalized) {
        if ("/mcp".equals(normalized)) return true;
        if (!normalized.startsWith(SERVER_MCP_PREFIX) || !normalized.endsWith(SERVER_MCP_SUFFIX)) return false;
        if (normalized.length() < SERVER_MCP_PREFIX.length() + SERVER_MCP_SUFFIX.length()) return false;
        String id = normalized.substring(SERVER_MCP_PREFIX.length(), normalized.length() - SERVER_MCP_SUFFIX.length());
        // Parameterized routing permits empty and whitespace-only legacy IDs.
        return id.indexOf('/') < 0;
    }

    private record Route(String method, PathPattern pattern, GatewayHandler handler) {
        private Route {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(handler, "handler");
        }
    }

    private static final class PathPattern {
        private final String raw;
        private final boolean prefix;
        private final boolean parameterized;
        private final List<String> segments;

        private PathPattern(String raw, boolean prefix) {
            if (raw == null || raw.isBlank() || raw.charAt(0) != '/') {
                throw new IllegalArgumentException("route path must start with '/'");
            }
            this.raw = normalize(raw);
            this.prefix = prefix;
            this.segments = split(this.raw);
            this.parameterized = segments.stream().anyMatch(PathPattern::isParameter);
        }

        static PathPattern exact(String raw) {
            return new PathPattern(raw, false);
        }

        static PathPattern prefix(String raw) {
            return new PathPattern(raw, true);
        }

        String metricLabel() {
            if (!prefix) return raw;
            return "/".equals(raw) ? "/{*path}" : raw + "/{*path}";
        }

        Map<String, String> match(String normalized) {
            if (prefix && !(normalized.equals(raw) || normalized.startsWith(raw + "/"))) return null;
            if (prefix) return Map.of();
            if (!parameterized && normalized.startsWith("/")) return normalized.equals(raw) ? Map.of() : null;

            List<String> requestSegments = split(normalized);
            boolean wildcard = !segments.isEmpty() && isWildcard(segments.getLast());
            if ((!wildcard && requestSegments.size() != segments.size())
                    || (wildcard && requestSegments.size() < segments.size() - 1)) return null;
            Map<String, String> params = new LinkedHashMap<>();
            for (int i = 0; i < segments.size(); i++) {
                String expected = segments.get(i);
                if (isWildcard(expected)) {
                    String name = expected.substring(2, expected.length() - 1);
                    params.put(name, String.join("/", requestSegments.subList(i, requestSegments.size())));
                    break;
                }
                String actual = requestSegments.get(i);
                if (isParameter(expected)) {
                    params.put(expected.substring(1, expected.length() - 1), actual);
                } else if (!expected.equals(actual)) {
                    return null;
                }
            }
            return params;
        }

        private static boolean isWildcard(String segment) {
            return segment.startsWith("{*") && segment.endsWith("}") && segment.length() > 3;
        }

        private static boolean isParameter(String segment) {
            return segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2;
        }

        private static String normalize(String path) {
            return RequestPathSemantics.normalizeForRouting(path);
        }

        private static List<String> split(String path) {
            if ("/".equals(path)) return List.of();
            String[] rawSegments = path.substring(1).split("/", -1);
            List<String> result = new ArrayList<>(rawSegments.length);
            for (String segment : rawSegments) result.add(segment);
            return List.copyOf(result);
        }
    }
}
