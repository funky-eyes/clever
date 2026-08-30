from pathlib import Path

ROOT = Path('.')

def read(path):
    return (ROOT / path).read_text()

def write(path, content):
    p = ROOT / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)

def replace(path, old, new):
    text = read(path)
    if old not in text:
        raise SystemExit(f'missing replacement anchor in {path}: {old[:120]!r}')
    write(path, text.replace(old, new, 1))

# Transport-neutral request/response copying helpers used by both HTTP/1+2 and HTTP/3 dispatchers.
replace('core/src/main/java/icu/funkye/clever/routing/GatewayRequest.java',
'''    public GatewayRequest withPrincipal(Principal value) {
        return new GatewayRequest(method, path, query, headers, body, remoteAddress, pathParams, value);
    }
''',
'''    public GatewayRequest withPrincipal(Principal value) {
        return new GatewayRequest(method, path, query, headers, body, remoteAddress, pathParams, value);
    }

    public GatewayRequest withHeaders(Map<String, List<String>> value) {
        return new GatewayRequest(method, path, query, value, body, remoteAddress, pathParams, principal);
    }
''')

replace('core/src/main/java/icu/funkye/clever/routing/GatewayResponse.java',
'''    public boolean streaming() { return stream != null; }
    public GatewayBodyStream stream() { return stream; }
    public void abortStream() { if (streamAbort != null) streamAbort.run(); }
''',
'''    public boolean streaming() { return stream != null; }
    public GatewayBodyStream stream() { return stream; }
    public void abortStream() { if (streamAbort != null) streamAbort.run(); }

    public GatewayResponse withHeaders(Map<String, String> value) {
        return new GatewayResponse(status, value, body, stream, streamAbort);
    }
''')

write('core/src/main/java/icu/funkye/clever/plugins/HttpPreRequestContext.java', '''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.ObjectNode;

public record HttpPreRequestContext(
        String path, String method, ObjectNode headers, String clientHost, int clientPort) {
    public HttpPreRequestContext {
        if (path == null) path = "/";
        if (method == null) method = "";
        headers = headers == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : headers.deepCopy();
        clientHost = clientHost == null ? "" : clientHost;
    }

    @Override public ObjectNode headers() { return headers.deepCopy(); }
}
''')

write('core/src/main/java/icu/funkye/clever/plugins/HttpPostRequestContext.java', '''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.node.ObjectNode;

public record HttpPostRequestContext(
        String path, String method, ObjectNode headers, String clientHost, int clientPort,
        ObjectNode responseHeaders, int statusCode) {
    public HttpPostRequestContext {
        if (path == null) path = "/";
        if (method == null) method = "";
        headers = headers == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : headers.deepCopy();
        responseHeaders = responseHeaders == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : responseHeaders.deepCopy();
        clientHost = clientHost == null ? "" : clientHost;
    }

    @Override public ObjectNode headers() { return headers.deepCopy(); }
    @Override public ObjectNode responseHeaders() { return responseHeaders.deepCopy(); }
}
''')

replace('core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java',
'''    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }
}''',
'''    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }

    default PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
        return PluginDecision.allow(context.headers());
    }

    default PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
        return PluginDecision.allow(context.responseHeaders());
    }
}''')

# Add fail-open HTTP stages to PluginPipeline. HTTP hooks are middleware observations/transforms, never policy blockers.
replace('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java',
'''import icu.funkye.clever.auth.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
''',
'''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
''')

anchor = '''    private static String requiredText(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.trim();
    }

    public AgentInvocationInput beforeAgent'''
insert = '''    private static final Set<String> HTTP_REQUEST_PROTECTED = Set.of(
            "host", "content-length", "transfer-encoding", "authorization", "proxy-authorization", "cookie", "x-api-key");
    private static final Set<String> HTTP_RESPONSE_PROTECTED = Set.of(
            "content-length", "transfer-encoding", "connection", "set-cookie", "www-authenticate", "proxy-authenticate");

    /** ContextForge-compatible global pre-request hook: bounded but always fail-open. */
    public GatewayRequest beforeHttp(GatewayRequest request) {
        Objects.requireNonNull(request, "request");
        if (executor == null) return request;
        Map<String, List<String>> original = request.headers();
        ObjectNode current = headerNode(original, false);
        long stageDeadline = deadlineAfter(stageTimeout);
        try {
            for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.HTTP_PRE_REQUEST)) {
                ClientAddress client = clientAddress(request);
                HttpPreRequestContext context = new HttpPreRequestContext(
                        request.path(), request.method(), current, client.host(), client.port());
                PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onHttpPreRequest(context));
                if (decision == null || !decision.allowed()) continue;
                if (decision.value() == null || !decision.value().isObject()) {
                    throw new IllegalArgumentException("http pre-request plugin returned non-object headers");
                }
                Map<String, List<String>> candidate = requestHeaders(decision.value());
                current = headerNode(protectRequestHeaders(original, candidate), false);
            }
            return request.withHeaders(protectRequestHeaders(original, requestHeaders(current)));
        } catch (Exception failure) {
            LOG.warn("HTTP pre-request plugin stage failed; preserving original request headers");
            return request;
        }
    }

    /** ContextForge-compatible global post-request hook: response status/body are immutable and failures are fail-open. */
    public GatewayResponse afterHttp(GatewayRequest request, GatewayResponse response) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(response, "response");
        if (executor == null) return response;
        Map<String, String> original = response.headers();
        ObjectNode current = responseHeaderNode(original, false);
        long stageDeadline = deadlineAfter(stageTimeout);
        try {
            for (PluginRegistry.RuntimePlugin runtime : registry.runtimePlugins(PluginHook.HTTP_POST_REQUEST)) {
                ClientAddress client = clientAddress(request);
                HttpPostRequestContext context = new HttpPostRequestContext(
                        request.path(), request.method(), headerNode(request.headers(), false), client.host(), client.port(),
                        current, response.status());
                PluginDecision decision = invoke(runtime, stageDeadline, () -> runtime.plugin().onHttpPostRequest(context));
                if (decision == null || !decision.allowed()) continue;
                if (decision.value() == null || !decision.value().isObject()) {
                    throw new IllegalArgumentException("http post-request plugin returned non-object response headers");
                }
                Map<String, String> candidate = responseHeaders(decision.value());
                current = responseHeaderNode(protectResponseHeaders(original, candidate), false);
            }
            return response.withHeaders(protectResponseHeaders(original, responseHeaders(current)));
        } catch (Exception failure) {
            LOG.warn("HTTP post-request plugin stage failed; preserving original response headers");
            return response;
        }
    }

    static ObjectNode safeExternalRequestHeaders(ObjectNode headers) {
        ObjectNode safe = JsonNodeFactory.instance.objectNode();
        headers.fields().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!protectedRequestHeader(name)) safe.set(name, entry.getValue().deepCopy());
        });
        return safe;
    }

    static ObjectNode safeExternalResponseHeaders(ObjectNode headers) {
        ObjectNode safe = JsonNodeFactory.instance.objectNode();
        headers.fields().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!protectedResponseHeader(name)) safe.set(name, entry.getValue().deepCopy());
        });
        return safe;
    }

    private static Map<String, List<String>> protectRequestHeaders(
            Map<String, List<String>> original, Map<String, List<String>> candidate) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        candidate.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!protectedRequestHeader(lower)) out.put(lower, List.copyOf(values));
        });
        original.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (protectedRequestHeader(lower)) out.put(lower, List.copyOf(values));
        });
        return Map.copyOf(out);
    }

    private static Map<String, String> protectResponseHeaders(
            Map<String, String> original, Map<String, String> candidate) {
        Map<String, String> out = new LinkedHashMap<>();
        candidate.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!protectedResponseHeader(lower)) out.put(lower, value);
        });
        original.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (protectedResponseHeader(lower)) out.put(lower, value);
        });
        return Map.copyOf(out);
    }

    private static boolean protectedRequestHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return HTTP_REQUEST_PROTECTED.contains(lower) || lower.startsWith("x-vault-");
    }

    private static boolean protectedResponseHeader(String name) {
        return HTTP_RESPONSE_PROTECTED.contains(name.toLowerCase(Locale.ROOT));
    }

    private static ObjectNode headerNode(Map<String, List<String>> headers, boolean safeExternal) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        headers.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (safeExternal && protectedRequestHeader(lower)) return;
            if (values.size() <= 1) out.put(lower, values.isEmpty() ? "" : values.getFirst());
            else {
                ArrayNode array = out.putArray(lower);
                values.forEach(array::add);
            }
        });
        return out;
    }

    private static ObjectNode responseHeaderNode(Map<String, String> headers, boolean safeExternal) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        headers.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (!safeExternal || !protectedResponseHeader(lower)) out.put(lower, value);
        });
        return out;
    }

    private static Map<String, List<String>> requestHeaders(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("HTTP headers must be an object");
        Map<String, List<String>> out = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            JsonNode value = entry.getValue();
            if (value.isTextual()) out.put(name, List.of(value.asText()));
            else if (value.isArray()) {
                List<String> values = new ArrayList<>();
                value.forEach(item -> { if (!item.isTextual()) throw new IllegalArgumentException("HTTP header array values must be text"); else values.add(item.asText()); });
                out.put(name, List.copyOf(values));
            } else throw new IllegalArgumentException("HTTP header values must be text or text arrays");
        });
        return Map.copyOf(out);
    }

    private static Map<String, String> responseHeaders(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("HTTP response headers must be an object");
        Map<String, String> out = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) throw new IllegalArgumentException("HTTP response header values must be text");
            out.put(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue().asText());
        });
        return Map.copyOf(out);
    }

    private static ClientAddress clientAddress(GatewayRequest request) {
        if (request.remoteAddress() instanceof InetSocketAddress inet) {
            String host = inet.getAddress() == null ? inet.getHostString() : inet.getAddress().getHostAddress();
            return new ClientAddress(host, inet.getPort());
        }
        return new ClientAddress(request.remoteAddress() == null ? "" : request.remoteAddress().toString(), -1);
    }

    private record ClientAddress(String host, int port) {}

    private static String requiredText(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(label + " must not be blank");
        return value.trim();
    }

    public AgentInvocationInput beforeAgent'''
if anchor not in read('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java'):
    raise SystemExit('PluginPipeline HTTP insertion anchor missing')
write('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java', read('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java').replace(anchor, insert, 1))

# External MCP plugin support. Only sanitized HTTP metadata crosses the process boundary.
replace('core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java',
'''            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH,
            PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE);''',
'''            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH,
            PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE,
            PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);''')
replace('core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java',
'''            throw new IllegalArgumentException("external MCP plugins currently support tool, prompt, resource, and agent pre/post hooks only");''',
'''            throw new IllegalArgumentException("external MCP plugins currently support tool, prompt, resource, agent, and HTTP pre/post hooks only");''')
replace('core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java',
'''    @Override public PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("agent_id", context.agentId());
        ArrayNode messages = payload.putArray("messages");
        if (context.success() && context.response() != null) {
            ObjectNode message = messages.addObject();
            message.put("role", "assistant");
            message.set("content", context.response().deepCopy());
        }
        payload.putNull("tool_calls");
        JsonNode unchanged = context.response() == null ? JSON.createObjectNode() : context.response();
        return invoke(PluginHook.AGENT_POST_INVOKE, payload, "agent_id", context.agentId(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), unchanged);
    }
''',
'''    @Override public PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("agent_id", context.agentId());
        ArrayNode messages = payload.putArray("messages");
        if (context.success() && context.response() != null) {
            ObjectNode message = messages.addObject();
            message.put("role", "assistant");
            message.set("content", context.response().deepCopy());
        }
        payload.putNull("tool_calls");
        JsonNode unchanged = context.response() == null ? JSON.createObjectNode() : context.response();
        return invoke(PluginHook.AGENT_POST_INVOKE, payload, "agent_id", context.agentId(), false,
                contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), unchanged);
    }

    @Override public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("path", context.path());
        payload.put("method", context.method());
        ObjectNode safeHeaders = PluginPipeline.safeExternalRequestHeaders(context.headers());
        payload.set("headers", safeHeaders);
        payload.put("client_host", context.clientHost());
        payload.put("client_port", context.clientPort());
        return invoke(PluginHook.HTTP_PRE_REQUEST, payload, null, null, false,
                contextNode(null, "anonymous", Set.of(), Set.of(), "", "http"), safeHeaders);
    }

    @Override public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("path", context.path());
        payload.put("method", context.method());
        payload.set("headers", PluginPipeline.safeExternalRequestHeaders(context.headers()));
        payload.put("client_host", context.clientHost());
        payload.put("client_port", context.clientPort());
        ObjectNode safeResponseHeaders = PluginPipeline.safeExternalResponseHeaders(context.responseHeaders());
        payload.set("response_headers", safeResponseHeaders);
        payload.put("status_code", context.statusCode());
        return invoke(PluginHook.HTTP_POST_REQUEST, payload, null, null, false,
                contextNode(null, "anonymous", Set.of(), Set.of(), "", "http"), safeResponseHeaders);
    }
''')
replace('core/src/main/java/icu/funkye/clever/plugins/ExternalMcpPlugin.java',
'''            String returnedIdentity = ExternalPluginCodec.payloadText(result, identityField);
            if (!identityMutable && returnedIdentity != null && !returnedIdentity.equals(expectedIdentity)) {''',
'''            String returnedIdentity = identityField == null ? null : ExternalPluginCodec.payloadText(result, identityField);
            if (identityField != null && !identityMutable && returnedIdentity != null && !returnedIdentity.equals(expectedIdentity)) {''')

replace('core/src/main/java/icu/funkye/clever/plugins/ExternalPluginCodec.java',
'''            case AGENT_PRE_INVOKE -> agentPre(modified);
            case AGENT_POST_INVOKE -> PluginDecision.allow(unchanged);
            default -> throw new IllegalArgumentException("unsupported external plugin hook result: " + hook.wireName());''',
'''            case AGENT_PRE_INVOKE -> agentPre(modified);
            case AGENT_POST_INVOKE -> PluginDecision.allow(unchanged);
            case HTTP_PRE_REQUEST -> objectField(modified, "headers", hook.wireName());
            case HTTP_POST_REQUEST -> objectField(modified, "response_headers", hook.wireName());
            default -> throw new IllegalArgumentException("unsupported external plugin hook result: " + hook.wireName());''')

# Router owns global HTTP middleware so every transport shares identical ordering.
replace('core/src/main/java/icu/funkye/clever/routing/Router.java',
'''import icu.funkye.clever.observability.TelemetryTracer;
''',
'''import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.PluginPipeline;
''')
replace('core/src/main/java/icu/funkye/clever/routing/Router.java',
'''    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;

    public Router() {
        this(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }

    public Router(PlatformRuntimeMetrics metrics) {
        this(metrics, TelemetryTracer.disabled());
    }

    public Router(PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tracer = Objects.requireNonNull(tracer, "tracer");
    }
''',
'''    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;
    private final PluginPipeline httpPlugins;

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
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tracer = Objects.requireNonNull(tracer, "tracer");
        this.httpPlugins = Objects.requireNonNull(httpPlugins, "httpPlugins");
    }

    public GatewayRequest beforeHttp(GatewayRequest request) { return httpPlugins.beforeHttp(request); }
    public GatewayResponse afterHttp(GatewayRequest request, GatewayResponse response) {
        return httpPlugins.afterHttp(request, response);
    }
''')

replace('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        Router router = new Router(platformMetrics, telemetry);''',
'''        Router router = new Router(platformMetrics, telemetry, pluginPipeline);''')

# Run pre hook -> transport security -> route -> handler -> post hook on virtual threads, never on Netty event loops.
old_http = '''        GatewayRequest request = NettyRequestAdapter.copy(nettyRequest, ctx.channel().remoteAddress());
        GatewayResponse rejected = securityGuard.validate(request);
        if (rejected != null) {
            write(ctx, rejected, HttpUtil.isKeepAlive(nettyRequest));
            return;
        }
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) {
            write(ctx, GatewayResponse.text(404, "not found"), HttpUtil.isKeepAlive(nettyRequest));
            return;
        }
        boolean keepAlive = HttpUtil.isKeepAlive(nettyRequest);
        businessExecutor.submit(() -> route.handler().handle(request.withPathParams(route.pathParams())))
                .whenComplete((response, error) -> executeOnEventLoop(ctx, () -> {
                    if (error != null) {
                        write(ctx, GatewayResponse.text(500, "internal server error"), keepAlive);
                    } else {
                        write(ctx, response, keepAlive);
                    }
                }));'''
new_http = '''        GatewayRequest request = NettyRequestAdapter.copy(nettyRequest, ctx.channel().remoteAddress());
        boolean keepAlive = HttpUtil.isKeepAlive(nettyRequest);
        businessExecutor.submit(() -> dispatch(request))
                .whenComplete((response, error) -> executeOnEventLoop(ctx, () ->
                        write(ctx, error == null ? response : GatewayResponse.text(500, "internal server error"), keepAlive)));'''
replace('core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java', old_http, new_http)
replace('core/src/main/java/icu/funkye/clever/server/HttpRequestDispatcher.java',
'''    private void write(ChannelHandlerContext ctx, GatewayResponse response, boolean keepAlive) {''',
'''    private GatewayResponse dispatch(GatewayRequest original) throws Exception {
        GatewayRequest request = router.beforeHttp(original);
        GatewayResponse rejected = securityGuard.validate(request);
        if (rejected != null) return router.afterHttp(request, rejected);
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) return router.afterHttp(request, GatewayResponse.text(404, "not found"));
        GatewayResponse response = route.handler().handle(request.withPathParams(route.pathParams()));
        if (response == null) response = GatewayResponse.text(500, "internal server error");
        return router.afterHttp(request, response);
    }

    private void write(ChannelHandlerContext ctx, GatewayResponse response, boolean keepAlive) {''')

old_h3 = '''        GatewayRequest request = new GatewayRequest(method, decoder.path(), query, headers,
                body.toByteArray(), ctx.channel().remoteAddress());
        GatewayResponse rejected = securityGuard.validate(request);
        if (rejected != null) {
            write(ctx, rejected);
            return;
        }
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) {
            write(ctx, GatewayResponse.text(404, "not found"));
            return;
        }
        businessExecutor.submit(() -> route.handler().handle(request.withPathParams(route.pathParams())))
                .whenComplete((response, error) -> executeOnEventLoop(ctx, () ->
                        write(ctx, error == null ? response : GatewayResponse.text(500, "internal server error"))));'''
new_h3 = '''        GatewayRequest request = new GatewayRequest(method, decoder.path(), query, headers,
                body.toByteArray(), ctx.channel().remoteAddress());
        businessExecutor.submit(() -> dispatch(request))
                .whenComplete((response, error) -> executeOnEventLoop(ctx, () ->
                        write(ctx, error == null ? response : GatewayResponse.text(500, "internal server error"))));'''
replace('core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java', old_h3, new_h3)
replace('core/src/main/java/icu/funkye/clever/server/Http3RequestDispatcher.java',
'''    private void write(ChannelHandlerContext ctx, GatewayResponse response) {''',
'''    private GatewayResponse dispatch(GatewayRequest original) throws Exception {
        GatewayRequest request = router.beforeHttp(original);
        GatewayResponse rejected = securityGuard.validate(request);
        if (rejected != null) return router.afterHttp(request, rejected);
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) return router.afterHttp(request, GatewayResponse.text(404, "not found"));
        GatewayResponse response = route.handler().handle(request.withPathParams(route.pathParams()));
        if (response == null) response = GatewayResponse.text(500, "internal server error");
        return router.afterHttp(request, response);
    }

    private void write(ChannelHandlerContext ctx, GatewayResponse response) {''')

# Focused pipeline tests: transform/removal, protected headers, fail-open, post transform, stage deadline.
write('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineHttpTest.java', '''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginPipelineHttpTest {
    @Test void preTransformsBenignHeadersButProtectedHeadersAreImmutable() {
        CleverPlugin plugin = new CleverPlugin() {
            public String name(){return "http-pre";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_PRE_REQUEST);}
            public PluginDecision onHttpPreRequest(HttpPreRequestContext c){
                ObjectNode h=c.headers();
                h.remove("x-drop");
                h.put("x-added","plugin");
                h.put("authorization","Bearer forged");
                h.put("cookie","forged=1");
                h.put("x-api-key","forged");
                h.put("x-vault-secret","forged");
                return PluginDecision.allow(h);
            }
        };
        try(PluginPipeline p=pipeline(plugin)){
            GatewayRequest in=request(Map.of("authorization",List.of("Bearer client"),"cookie",List.of("sid=client"),
                    "x-api-key",List.of("client-key"),"x-vault-secret",List.of("vault"),
                    "x-drop",List.of("remove"),"x-keep",List.of("client")));
            GatewayRequest out=p.beforeHttp(in);
            assertThat(out.header("x-added")).isEqualTo("plugin");
            assertThat(out.header("x-drop")).isNull();
            assertThat(out.header("authorization")).isEqualTo("Bearer client");
            assertThat(out.header("cookie")).isEqualTo("sid=client");
            assertThat(out.header("x-api-key")).isEqualTo("client-key");
            assertThat(out.header("x-vault-secret")).isEqualTo("vault");
        }
    }

    @Test void preFailureAndDenyAreFailOpenAndDeadlineIsBounded() {
        CleverPlugin broken=new CleverPlugin(){
            public String name(){return "broken";} public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_PRE_REQUEST);}
            public PluginDecision onHttpPreRequest(HttpPreRequestContext c){throw new IllegalStateException("boom");}
        };
        try(PluginPipeline p=pipeline(broken)){
            GatewayRequest in=request(Map.of("x-original",List.of("yes")));
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
        }
        CleverPlugin deny=new CleverPlugin(){
            public String name(){return "deny";} public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_PRE_REQUEST);}
            public PluginDecision onHttpPreRequest(HttpPreRequestContext c){return PluginDecision.deny("ignored");}
        };
        try(PluginPipeline p=pipeline(deny)){
            GatewayRequest in=request(Map.of("x-original",List.of("yes")));
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
        }
        CleverPlugin slow=new CleverPlugin(){
            public String name(){return "slow-http";} public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_PRE_REQUEST);}
            public PluginDecision onHttpPreRequest(HttpPreRequestContext c){try{Thread.sleep(160);}catch(InterruptedException e){Thread.currentThread().interrupt();}return PluginDecision.allow(c.headers());}
        };
        try(PluginPipeline p=new PluginPipeline(new PluginRegistry(true,List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200),Duration.ofMillis(35),2))){
            GatewayRequest in=request(Map.of("x-original",List.of("yes")));
            long started=System.nanoTime();
            assertThat(p.beforeHttp(in).headers()).isEqualTo(in.headers());
            assertThat(Duration.ofNanos(System.nanoTime()-started)).isLessThan(Duration.ofMillis(150));
        }
    }

    @Test void postTransformsBenignResponseHeadersAndFailuresPreserveResponse() {
        CleverPlugin plugin=new CleverPlugin(){
            public String name(){return "http-post";} public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_POST_REQUEST);}
            public PluginDecision onHttpPostRequest(HttpPostRequestContext c){
                ObjectNode h=c.responseHeaders(); h.put("x-post","yes"); h.put("set-cookie","forged=1"); return PluginDecision.allow(h);
            }
        };
        try(PluginPipeline p=pipeline(plugin)){
            GatewayResponse in=new GatewayResponse(201,Map.of("set-cookie","server=1","x-before","ok"),"body".getBytes());
            GatewayResponse out=p.afterHttp(request(Map.of()),in);
            assertThat(out.status()).isEqualTo(201); assertThat(out.body()).isEqualTo("body".getBytes());
            assertThat(out.headers()).containsEntry("x-post","yes").containsEntry("set-cookie","server=1");
        }
        CleverPlugin broken=new CleverPlugin(){
            public String name(){return "post-broken";} public Set<PluginHook> hooks(){return Set.of(PluginHook.HTTP_POST_REQUEST);}
            public PluginDecision onHttpPostRequest(HttpPostRequestContext c){throw new IllegalStateException("boom");}
        };
        try(PluginPipeline p=pipeline(broken)){
            GatewayResponse in=GatewayResponse.text(200,"ok"); assertThat(p.afterHttp(request(Map.of()),in)).isSameAs(in);
        }
    }

    private static GatewayRequest request(Map<String,List<String>> headers){
        return new GatewayRequest("GET","/health",null,headers,new byte[0],new InetSocketAddress("127.0.0.1",12345));
    }
    private static PluginPipeline pipeline(CleverPlugin plugin){
        return new PluginPipeline(new PluginRegistry(true,List.of(plugin)),new PluginExecutionSettings(Duration.ofMillis(250),Duration.ofMillis(500),4));
    }
}
''')

# Extend the existing real external-MCP loopback test with HTTP payload/secret-boundary coverage.
path='core/src/test/java/icu/funkye/clever/upstream/ExternalMcpPluginHttpE2ETest.java'
text=read(path)
marker='''    @Test void invalidSchemeIsRejectedBeforeInvocation() {'''
method='''    @Test void httpHooksUseContextForgeShapesWithoutLeakingOrCreatingProtectedHeaders() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String,JsonNode> seen=new java.util.concurrent.ConcurrentHashMap<>();
        try(TestServer server=new TestServer((e,b)->{
            String hook=e.getRequestHeaders().getFirst("Mcp-Name"); seen.put(hook,b.deepCopy());
            if("http_pre_request".equals(hook)) return complete(b.path("id"),Map.of("continue_processing",true,
                    "modified_payload",Map.of("headers",Map.of("x-safe","plugin","authorization","Bearer forged","cookie","forged=1","x-api-key","forged","x-vault-token","forged"))));
            return complete(b.path("id"),Map.of("continue_processing",true,
                    "modified_payload",Map.of("response_headers",Map.of("x-post","plugin","set-cookie","forged=1"))));
        })){
            ExternalMcpPlugin remote=plugin(server.url(),PluginMode.ENFORCE,Set.of(PluginHook.HTTP_PRE_REQUEST,PluginHook.HTTP_POST_REQUEST));
            try(PluginPipeline pipeline=new PluginPipeline(new PluginRegistry(true,java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(500),Duration.ofMillis(800),2))){
                icu.funkye.clever.routing.GatewayRequest in=new icu.funkye.clever.routing.GatewayRequest("GET","/health",null,
                        Map.of("authorization",java.util.List.of("Bearer client"),"cookie",java.util.List.of("sid=client"),
                                "x-api-key",java.util.List.of("client-key"),"x-vault-token",java.util.List.of("vault"),
                                "x-safe",java.util.List.of("client")),new byte[0],new InetSocketAddress("127.0.0.1",4567));
                var transformed=pipeline.beforeHttp(in);
                assertThat(transformed.header("x-safe")).isEqualTo("plugin");
                assertThat(transformed.header("authorization")).isEqualTo("Bearer client");
                assertThat(transformed.header("cookie")).isEqualTo("sid=client");
                assertThat(transformed.header("x-api-key")).isEqualTo("client-key");
                assertThat(transformed.header("x-vault-token")).isEqualTo("vault");
                var response=pipeline.afterHttp(transformed,new icu.funkye.clever.routing.GatewayResponse(200,
                        Map.of("set-cookie","server=1","x-before","ok"),"ok".getBytes(StandardCharsets.UTF_8)));
                assertThat(response.headers()).containsEntry("x-post","plugin").containsEntry("set-cookie","server=1");
            }
            JsonNode pre=seen.get("http_pre_request").path("params").path("arguments").path("payload");
            assertThat(pre.path("path").asText()).isEqualTo("/health"); assertThat(pre.path("method").asText()).isEqualTo("GET");
            assertThat(pre.path("client_host").asText()).isEqualTo("127.0.0.1"); assertThat(pre.path("client_port").asInt()).isEqualTo(4567);
            assertThat(pre.path("headers").has("authorization")).isFalse(); assertThat(pre.path("headers").has("cookie")).isFalse();
            assertThat(pre.path("headers").has("x-api-key")).isFalse(); assertThat(pre.path("headers").has("x-vault-token")).isFalse();
            JsonNode post=seen.get("http_post_request").path("params").path("arguments").path("payload");
            assertThat(post.path("status_code").asInt()).isEqualTo(200); assertThat(post.path("response_headers").has("set-cookie")).isFalse();
        }
    }

'''
if marker not in text: raise SystemExit('ExternalMcpPluginHttpE2ETest insertion anchor missing')
write(path,text.replace(marker,method+marker,1))

print('implemented global fail-open HTTP pre/post plugin hooks with external secret minimization and transport-neutral ordering')
