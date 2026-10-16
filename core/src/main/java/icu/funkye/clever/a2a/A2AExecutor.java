package icu.funkye.clever.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Security-bounded JSON-RPC transport for registered A2A agents. */
public final class A2AExecutor {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> BLOCKED_PASSTHROUGH = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie", "host", "connection",
            "content-length", "transfer-encoding", "te", "trailer", "upgrade", "keep-alive");

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final UpstreamTargetPolicy targets;
    private final PlatformRuntimeMetrics metrics;
    private final TelemetryTracer tracer;

    public A2AExecutor(CleverConfig config) {
        this(config, PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }

    public A2AExecutor(CleverConfig config, PlatformRuntimeMetrics metrics) {
        this(config, metrics, TelemetryTracer.disabled());
    }

    public A2AExecutor(CleverConfig config, PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this(HttpClient.newBuilder().connectTimeout(config.upstreamConnectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER).build(),
                config.upstreamRequestTimeout(), config.upstreamMaxResponseBytes(),
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks()),
                metrics, tracer);
    }

    A2AExecutor(HttpClient client, Duration requestTimeout, int maxResponseBytes, UpstreamTargetPolicy targets) {
        this(client, requestTimeout, maxResponseBytes, targets, PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }

    A2AExecutor(HttpClient client, Duration requestTimeout, int maxResponseBytes, UpstreamTargetPolicy targets,
                PlatformRuntimeMetrics metrics) {
        this(client, requestTimeout, maxResponseBytes, targets, metrics, TelemetryTracer.disabled());
    }

    A2AExecutor(HttpClient client, Duration requestTimeout, int maxResponseBytes, UpstreamTargetPolicy targets,
                PlatformRuntimeMetrics metrics, TelemetryTracer tracer) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.targets = targets;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.tracer = java.util.Objects.requireNonNull(tracer, "tracer");
    }

    public GatewayResponse invokeEnvelope(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming) throws Exception {
        if (!(requestBody instanceof ObjectNode body)) throw new IllegalArgumentException("JSON object body required");
        JsonNode parameters = body.get("parameters");
        if (parameters == null || parameters.isNull()) parameters = JSON.createObjectNode();
        String method = text(body, "method");
        if (method == null) method = isV1(agent.protocolVersion()) ? "SendMessage" : "message/send";
        ObjectNode jsonrpc = JSON.createObjectNode();
        jsonrpc.put("jsonrpc", "2.0");
        jsonrpc.put("method", normalizeMethod(method, agent.protocolVersion()));
        jsonrpc.set("params", parameters.deepCopy());
        jsonrpc.put("id", UUID.randomUUID().toString());
        return invokeJsonRpc(agent, jsonrpc, incoming);
    }

    public GatewayResponse invokeJsonRpc(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming) throws Exception {
        return invokeJsonRpc(agent, requestBody, incoming, null);
    }

    public GatewayResponse invokeJsonRpc(A2AAgentRecord agent, JsonNode requestBody, GatewayRequest incoming,
                                         Map<String, List<String>> pluginHeaderOverride) throws Exception {
        if (!agent.enabled()) return GatewayResponse.json(409, error("A2A agent is disabled"));
        if (!"jsonrpc".equalsIgnoreCase(agent.agentType()) && !"generic".equalsIgnoreCase(agent.agentType())) {
            throw new IllegalArgumentException("Only jsonrpc A2A agents are supported by Clever in this release");
        }
        if (!(requestBody instanceof ObjectNode body)) throw new IllegalArgumentException("JSON object body required");
        validateJsonRpc(body);
        URI endpoint = targets.validate(agent.endpointUrl());

        long configured = agent.timeoutMs() == null ? requestTimeout.toMillis() : agent.timeoutMs();
        if (configured <= 0) throw new IllegalArgumentException("A2A timeout_ms must be positive");
        Duration timeout = Duration.ofMillis(Math.min(configured, requestTimeout.toMillis()));
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("content-type", "application/json")
                .header("accept", "application/json")
                .header("A2A-Version", normalizedVersion(agent.protocolVersion()))
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        applyPassthroughHeaders(builder, agent, incoming, pluginHeaderOverride, tracer.enabled());
        applyConfiguredAuth(builder, agent);

        long started = metrics.startTimer();
        String metricMethod = PlatformRuntimeMetrics.normalizeA2AMethod(body.path("method").asText(null));
        TelemetryTracer.SpanScope span = tracer.startClientSpan("A2A " + metricMethod,
                Map.of("rpc.system", "a2a", "rpc.method", metricMethod, "http.request.method", "POST"));
        try {
            if (span.traceparent() != null) builder.setHeader("traceparent", span.traceparent());
            if (span.tracestate() != null) builder.setHeader("tracestate", span.tracestate());
            HttpResponse<InputStream> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] bytes;
            try (InputStream input = response.body()) { bytes = readBounded(input, maxResponseBytes); }
            String contentType = response.headers().firstValue("content-type").orElse("application/json; charset=utf-8");
            metrics.observeA2A(metricMethod, response.statusCode(),
                    response.statusCode() >= 200 && response.statusCode() < 300 ? "success" : "upstream_error", started);
            span.setHttpStatus(response.statusCode(), true);
            return GatewayResponse.of(response.statusCode(), contentType, bytes);
        } catch (Exception | Error failure) {
            span.markError();
            metrics.observeA2A(metricMethod, 0, "upstream_error", started);
            throw failure;
        } finally {
            span.close();
        }
    }

    private static void validateJsonRpc(ObjectNode body) {
        if (!"2.0".equals(body.path("jsonrpc").asText(null))) throw new IllegalArgumentException("jsonrpc must equal '2.0'");
        String method = body.path("method").asText(null);
        if (method == null || method.isBlank()) throw new IllegalArgumentException("JSON-RPC method is required");
        JsonNode params = body.get("params");
        if (params != null && !params.isObject() && !params.isArray() && !params.isNull()) {
            throw new IllegalArgumentException("JSON-RPC params must be an object or array");
        }
    }

    public static Map<String, List<String>> safePluginHeaders(A2AAgentRecord agent, GatewayRequest incoming) {
        LinkedHashMap<String, List<String>> safe = new LinkedHashMap<>();
        for (String configured : agent.passthroughHeaders()) {
            if (configured == null || configured.isBlank()) continue;
            String name = configured.trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (BLOCKED_PASSTHROUGH.contains(lower) || "x-vault-tokens".equals(lower)) continue;
            List<String> values = incoming.headerValues(name).stream().filter(v -> v != null && !v.isBlank()).toList();
            if (!values.isEmpty()) safe.put(name, values);
        }
        return Map.copyOf(safe);
    }

    private static void applyPassthroughHeaders(HttpRequest.Builder builder, A2AAgentRecord agent,
                                                GatewayRequest incoming, Map<String, List<String>> pluginHeaderOverride,
                                                boolean tracingEnabled) {
        Map<String, List<String>> source = pluginHeaderOverride == null ? safePluginHeaders(agent, incoming) : pluginHeaderOverride;
        for (String configured : agent.passthroughHeaders()) {
            if (configured == null || configured.isBlank()) continue;
            String lower = configured.trim().toLowerCase(Locale.ROOT);
            if (BLOCKED_PASSTHROUGH.contains(lower) || "x-vault-tokens".equals(lower)) continue;
            if (tracingEnabled && ("traceparent".equals(lower) || "tracestate".equals(lower))) continue;
            List<String> values = source.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(configured))
                    .map(Map.Entry::getValue).findFirst().orElse(List.of());
            for (String value : values) if (value != null && !value.isBlank()) builder.header(configured, value);
        }
    }

    private static void applyConfiguredAuth(HttpRequest.Builder builder, A2AAgentRecord agent) {
        String type = agent.authType() == null ? "" : agent.authType().trim().toLowerCase(Locale.ROOT);
        JsonNode config = agent.authConfig();
        if (type.isBlank() || "none".equals(type)) return;
        if (config == null || config.isNull()) throw new IllegalStateException("A2A auth_type is configured without auth_config");
        switch (type) {
            case "bearer" -> {
                String token = firstText(config, "token", "value", "auth_value");
                if (token == null) throw new IllegalStateException("A2A bearer auth requires token");
                builder.header("Authorization", "Bearer " + token);
            }
            case "basic" -> {
                String username = firstText(config, "username", "user");
                String password = firstText(config, "password", "pass");
                if (username == null || password == null) throw new IllegalStateException("A2A basic auth requires username/password");
                String encoded = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
                builder.header("Authorization", "Basic " + encoded);
            }
            case "api_key", "apikey" -> {
                String name = firstText(config, "header", "name", "header_name");
                String value = firstText(config, "value", "api_key", "key");
                if (name == null || value == null) throw new IllegalStateException("A2A api_key auth requires header/name and value");
                String lower = name.toLowerCase(Locale.ROOT);
                if (BLOCKED_PASSTHROUGH.contains(lower) && !"authorization".equals(lower)) {
                    throw new IllegalArgumentException("A2A api_key header is not allowed: " + name);
                }
                builder.header(name, value);
            }
            default -> throw new IllegalArgumentException("Unsupported A2A auth_type: " + agent.authType());
        }
    }

    /** Use the same A2A JSON-RPC method dialect for direct and MCP Tool invocation. */
    public static String normalizeMethod(String method, String protocolVersion) {
        String candidate = method == null ? "" : method.trim();
        if (!isV1(protocolVersion)) return switch (candidate) {
            case "SendMessage" -> "message/send";
            case "GetTask" -> "tasks/get";
            case "ListTasks" -> "tasks/list";
            case "CancelTask" -> "tasks/cancel";
            case "SubscribeToTask" -> "tasks/resubscribe";
            case "GetExtendedAgentCard" -> "agent/getAuthenticatedExtendedCard";
            default -> candidate;
        };
        return switch (candidate) {
            case "message/send" -> "SendMessage";
            case "tasks/get" -> "GetTask";
            case "tasks/list" -> "ListTasks";
            case "tasks/cancel" -> "CancelTask";
            case "tasks/resubscribe" -> "SubscribeToTask";
            case "agent/getAuthenticatedExtendedCard", "agent/getExtendedCard" -> "GetExtendedAgentCard";
            default -> candidate;
        };
    }

    private static boolean isV1(String version) {
        if (version == null || version.isBlank()) return true;
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        try { return Integer.parseInt(v.split("\\.")[0]) >= 1; } catch (Exception e) { return v.startsWith("1"); }
    }

    private static String normalizedVersion(String version) {
        if (version == null || version.isBlank()) return "1.0";
        String value = version.trim();
        if (value.startsWith("v") || value.startsWith("V")) value = value.substring(1);
        String[] parts = value.split("\\.");
        return parts.length == 1 && parts[0].matches("\\d+") ? parts[0] + ".0"
                : parts.length >= 2 ? parts[0] + "." + parts[1] : value;
    }

    private static String firstText(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }

    private static String text(ObjectNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() || !value.isValueNode() || value.asText().isBlank() ? null : value.asText();
    }

    private static byte[] readBounded(InputStream stream, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024));
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        while (true) {
            int read = stream.read(buffer);
            if (read < 0) break;
            total += read;
            if (total > maxBytes) throw new IllegalStateException("A2A response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String error(String detail) {
        return JSON.createObjectNode().put("detail", detail).toString();
    }
}
