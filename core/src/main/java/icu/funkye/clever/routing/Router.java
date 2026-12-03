package icu.funkye.clever.routing;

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
import java.util.function.Supplier;

public final class Router {
    private static final ScopedValue<McpHttpSelection> MCP_HTTP_SELECTION = ScopedValue.newInstance();

    public enum McpMessageKind {
        EXTENSION,
        CANCELLATION,
        LOCAL_READ,
        OTHER
    }

    public record McpHttpSelection(McpHttpSnapshot snapshot, McpMessageKind classification) {}

    /** A selected domain and generation, checked against that same domain throughout dispatch. */
    public record McpHttpSnapshot(
            Object generation, Supplier<?> current, PluginRuntimeStore.Snapshot enabledRejectedHooks) {
        public McpHttpSnapshot(Object generation, Supplier<?> current) {
            this(generation, current, null);
        }

        public McpHttpSnapshot {
            Objects.requireNonNull(generation);
            Objects.requireNonNull(current);
        }

        void requireCurrent() {
            if (current.get() != generation) throw new SnapshotUnavailableException();
        }
    }

    private static final List<String> REQUEST_INTEGRITY_HEADERS = List.of(
            "host",
            "origin",
            "authorization",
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
    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;
    private final PluginPipeline httpPlugins;
    private final java.util.function.Predicate<GatewayRequest> internalRequest;
    private final Supplier<PluginRuntimeStore.Snapshot> a2aPluginSnapshot;
    private BiFunction<GatewayRequest, Boolean, McpHttpSelection> mcpHttpSnapshot;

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

    public GatewayResponse withMcpHttpSnapshot(
            GatewayRequest request, GatewayResponse rejected, Callable<GatewayResponse> action) throws Exception {
        if (mcpHttpSnapshot == null) return action.call();
        McpHttpSelection selection;
        try {
            selection = mcpHttpSnapshot.apply(request, rejected != null);
        } catch (SnapshotUnavailableException unavailable) {
            return rejected != null ? rejected : mcpSnapshotUnavailable();
        }
        if (selection == null) return action.call();
        McpHttpSnapshot selected = selection.snapshot();
        try {
            return ScopedValue.where(MCP_HTTP_SELECTION, selection).call(() -> {
                if (selected != null) selected.requireCurrent();
                GatewayResponse response = action.call();
                if (selected != null) selected.requireCurrent();
                return response;
            });
        } catch (SnapshotUnavailableException unavailable) {
            return rejected != null ? rejected : mcpSnapshotUnavailable();
        }
    }

    public static boolean hasSelectedMcpHttpSnapshot() {
        return MCP_HTTP_SELECTION.isBound() && MCP_HTTP_SELECTION.get().snapshot() != null;
    }

    public static McpMessageKind mcpMessageKind() {
        return MCP_HTTP_SELECTION.isBound() ? MCP_HTTP_SELECTION.get().classification() : null;
    }

    public static boolean isMcpHttpEndpoint(GatewayRequest request) {
        if (!"POST".equals(request.method())) return false;
        String path = RequestPathSemantics.normalizeForRouting(request.path());
        if ("/mcp".equals(path)) return true;
        if (!path.startsWith(SERVER_MCP_PREFIX) || !path.endsWith(SERVER_MCP_SUFFIX)) return false;
        String server = path.substring(SERVER_MCP_PREFIX.length(), path.length() - SERVER_MCP_SUFFIX.length());
        return !server.isBlank() && server.indexOf('/') < 0;
    }

    public static void requireMcpHttpSnapshot(Object generation) {
        if (!hasSelectedMcpHttpSnapshot()) return;
        var selected = MCP_HTTP_SELECTION.get().snapshot();
        selected.requireCurrent();
        if (selected.generation() != generation) throw new SnapshotUnavailableException();
    }

    public static GatewayResponse mcpSnapshotUnavailable() {
        return GatewayResponse.json(503, "{\"detail\":\"Data-plane snapshot unavailable\"}");
    }

    public GatewayRequest beforeHttp(GatewayRequest request) {
        if (hasSelectedMcpHttpSnapshot()) {
            MCP_HTTP_SELECTION.get().snapshot().requireCurrent();
            return request;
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
        try {
            if (hasSelectedMcpHttpSnapshot()) {
                var selected = MCP_HTTP_SELECTION.get().snapshot();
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
            if (hasSelectedMcpHttpSnapshot()) throw unavailable;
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
        if (fallback == null) return null;
        String normalized = RequestPathSemantics.normalizeForRouting(request.path());
        for (Route route : routes) {
            if (route.pattern.match(normalized) != null) return null;
        }
        return fallback.handle(request);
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
        String normalized = RequestPathSemantics.normalizeForRouting(path);
        if ("/mcp".equals(normalized)) return true;
        if (!normalized.startsWith(SERVER_MCP_PREFIX) || !normalized.endsWith(SERVER_MCP_SUFFIX)) return false;
        String id = normalized.substring(SERVER_MCP_PREFIX.length(), normalized.length() - SERVER_MCP_SUFFIX.length());
        return !id.isBlank() && id.indexOf('/') < 0;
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
