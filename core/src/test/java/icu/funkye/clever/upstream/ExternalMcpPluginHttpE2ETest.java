package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExternalMcpPluginHttpE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void realMcpRoundTripUsesCompatiblePayloadAndNeverForwardsCallerCredentials() throws Exception {
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        try (TestServer server = new TestServer((exchange, body) -> {
            requestBody.set(body.deepCopy());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            return complete(
                    body.path("id"),
                    Map.of(
                            "continue_processing",
                            true,
                            "modified_payload",
                            Map.of("name", "weather", "args", Map.of("city", "safe"))));
        })) {
            ExternalMcpPlugin plugin = plugin(server.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE));
            ToolPreInvokeContext context = new ToolPreInvokeContext(
                    "weather",
                    JSON.createObjectNode().put("city", "client"),
                    "alice",
                    "bearer",
                    Set.of("tools.execute"),
                    Set.of("team-a"),
                    "server-1",
                    "model");
            PluginDecision decision = plugin.onToolPreInvoke(context);
            assertThat(decision.value().path("city").asText()).isEqualTo("safe");
            JsonNode sent = requestBody.get();
            assertThat(sent.path("method").asText()).isEqualTo("tools/call");
            assertThat(sent.path("params")
                            .path("arguments")
                            .path("payload")
                            .path("name")
                            .asText())
                    .isEqualTo("weather");
            assertThat(sent.path("params")
                            .path("arguments")
                            .path("payload")
                            .path("headers")
                            .isEmpty())
                    .isTrue();
            assertThat(sent.path("params")
                            .path("arguments")
                            .path("context")
                            .path("subject")
                            .asText())
                    .isEqualTo("alice");
            assertThat(sent.path("params")
                            .path("arguments")
                            .path("context")
                            .path("permissions")
                            .toString())
                    .contains("tools.execute");
            assertThat(authorization.get()).isNull();
        }
    }

    @Test
    void violationMalformedShapeAndToolIdentityRewriteAreRejected() throws Exception {
        try (TestServer denied = new TestServer((e, b) -> complete(
                b.path("id"), Map.of("continue_processing", false, "violation", Map.of("reason", "policy denied"))))) {
            assertThat(plugin(denied.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                            .onToolPreInvoke(pre())
                            .allowed())
                    .isFalse();
        }
        try (TestServer malformed = new TestServer((e, b) ->
                complete(b.path("id"), Map.of("modified_payload", Map.of("name", "weather", "args", Map.of()))))) {
            assertThatThrownBy(() -> plugin(malformed.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                            .onToolPreInvoke(pre()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("continue_processing");
        }
        try (TestServer changed = new TestServer((e, b) -> complete(
                b.path("id"),
                Map.of("continue_processing", true, "modified_payload", Map.of("name", "other", "args", Map.of()))))) {
            assertThatThrownBy(() -> plugin(changed.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                            .onToolPreInvoke(pre()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tool identity");
        }
    }

    @Test
    void taskResultIsRejectedAndPipelineStageDeadlineBoundsSlowRemotePlugin() throws Exception {
        try (TestServer task = new TestServer((e, b) -> taskResult(b.path("id")))) {
            assertThatThrownBy(() -> plugin(task.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                            .onToolPreInvoke(pre()))
                    .isInstanceOfSatisfying(IllegalStateException.class, failure -> assertThat(failure.getCause())
                            .isInstanceOfSatisfying(McpServiceException.class, protocolFailure -> {
                                assertThat(protocolFailure.code())
                                        .isEqualTo(McpResultSemantics.MISSING_REQUIRED_CLIENT_CAPABILITY);
                                assertThat(protocolFailure.getMessage()).contains("capabilities required by result");
                            }));
        }
        try (TestServer slow = new TestServer((e, b) -> {
            Thread.sleep(180);
            return complete(b.path("id"), Map.of("continue_processing", true));
        })) {
            ExternalMcpPlugin remote = plugin(slow.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE));
            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(35), 2))) {
                long started = System.nanoTime();
                assertThatThrownBy(() -> pipeline.beforeTool("weather", JSON.createObjectNode(), null, "", "model"))
                        .isInstanceOfSatisfying(PluginExecutionException.class, x -> assertThat(x.kind())
                                .isEqualTo(PluginExecutionException.Kind.TIMEOUT));
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(150));
            }
        }
    }

    @Test
    void externalPluginRunsThroughSharedPipelineForPreAndPostTransforms() throws Exception {
        try (TestServer server = new TestServer((e, b) -> {
            String hook = e.getRequestHeaders().getFirst("Mcp-Name");
            if ("tool_pre_invoke".equals(hook)) {
                return complete(
                        b.path("id"),
                        Map.of(
                                "continue_processing",
                                true,
                                "modified_payload",
                                Map.of("name", "weather", "args", Map.of("city", "pipeline"))));
            }
            return complete(
                    b.path("id"),
                    Map.of(
                            "continue_processing",
                            true,
                            "modified_payload",
                            Map.of("name", "weather", "result", Map.of("safe", true))));
        })) {
            ExternalMcpPlugin remote = plugin(
                    server.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE));
            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(800), 2))) {
                JsonNode args = pipeline.beforeTool(
                        "weather", JSON.createObjectNode().put("city", "client"), null, "", "model");
                assertThat(args.path("city").asText()).isEqualTo("pipeline");
                JsonNode result = pipeline.afterTool(
                        "weather", args, JSON.createObjectNode().put("secret", "x"), null, "", "model");
                assertThat(result.path("safe").asBoolean()).isTrue();
                assertThat(result.has("secret")).isFalse();
            }
        }
    }

    @Test
    void postHookMapsOnlyResultAndAmbiguousViolationIsRejected() throws Exception {
        try (TestServer server = new TestServer((e, b) -> complete(
                b.path("id"),
                Map.of(
                        "continue_processing",
                        true,
                        "modified_payload",
                        Map.of("name", "weather", "result", Map.of("redacted", true)))))) {
            ExternalMcpPlugin plugin = plugin(server.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_POST_INVOKE));
            ToolPostInvokeContext context = new ToolPostInvokeContext(
                    "weather",
                    JSON.createObjectNode(),
                    JSON.createObjectNode().put("secret", "x"),
                    "alice",
                    "bearer",
                    Set.of(),
                    Set.of(),
                    "",
                    "model");
            assertThat(plugin.onToolPostInvoke(context).value().path("redacted").asBoolean())
                    .isTrue();
        }
        try (TestServer ambiguous = new TestServer((e, b) -> complete(
                b.path("id"), Map.of("continue_processing", true, "violation", Map.of("reason", "ambiguous"))))) {
            assertThatThrownBy(() -> plugin(ambiguous.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                            .onToolPreInvoke(pre()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("cannot include violation");
        }
    }

    @Test
    void promptAndResourceHooksUseContextForgeShapesWithoutCallerCredentials() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String, JsonNode> seen = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        try (TestServer server = new TestServer((e, b) -> {
            String hook = e.getRequestHeaders().getFirst("Mcp-Name");
            seen.put(hook, b.deepCopy());
            authorization.set(e.getRequestHeaders().getFirst("Authorization"));
            return switch (hook) {
                case "prompt_pre_fetch" ->
                    complete(
                            b.path("id"),
                            Map.of(
                                    "continue_processing",
                                    true,
                                    "modified_payload",
                                    Map.of("name", "hello", "args", Map.of("name", "safe"))));
                case "prompt_post_fetch" ->
                    complete(
                            b.path("id"),
                            Map.of(
                                    "continue_processing",
                                    true,
                                    "modified_payload",
                                    Map.of("name", "hello", "result", Map.of("post", true))));
                case "resource_pre_fetch" ->
                    complete(
                            b.path("id"),
                            Map.of(
                                    "continue_processing",
                                    true,
                                    "modified_payload",
                                    Map.of("uri", "demo://rewritten", "metadata", Map.of("checked", true))));
                case "resource_post_fetch" ->
                    complete(
                            b.path("id"),
                            Map.of(
                                    "continue_processing",
                                    true,
                                    "modified_payload",
                                    Map.of(
                                            "uri",
                                            "demo://rewritten",
                                            "content",
                                            Map.of("uri", "demo://rewritten", "text", "filtered"))));
                default -> throw new IllegalArgumentException("unexpected hook " + hook);
            };
        })) {
            ExternalMcpPlugin remote = plugin(
                    server.url(),
                    PluginMode.ENFORCE,
                    Set.of(
                            PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
                            PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH));
            PluginDecision ppre = remote.onPromptPreFetch(new PromptPreFetchContext(
                    "hello",
                    JSON.createObjectNode().put("name", "client"),
                    "alice",
                    "bearer",
                    Set.of("prompts.read"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            assertThat(ppre.value().path("name").asText()).isEqualTo("safe");
            PluginDecision ppost = remote.onPromptPostFetch(new PromptPostFetchContext(
                    "hello",
                    JSON.createObjectNode(),
                    JSON.createObjectNode().put("before", true),
                    "alice",
                    "bearer",
                    Set.of("prompts.read"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            assertThat(ppost.value().path("post").asBoolean()).isTrue();
            PluginDecision rpre = remote.onResourcePreFetch(new ResourcePreFetchContext(
                    "demo://original",
                    JSON.createObjectNode(),
                    "alice",
                    "bearer",
                    Set.of("resources.read"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            assertThat(rpre.value().path("uri").asText()).isEqualTo("demo://rewritten");
            assertThat(rpre.value().path("metadata").path("checked").asBoolean())
                    .isTrue();
            PluginDecision rpost = remote.onResourcePostFetch(new ResourcePostFetchContext(
                    "demo://rewritten",
                    JSON.createObjectNode().put("uri", "demo://rewritten").put("text", "raw"),
                    "alice",
                    "bearer",
                    Set.of("resources.read"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            assertThat(rpost.value().path("text").asText()).isEqualTo("filtered");

            JsonNode promptPre = seen.get("prompt_pre_fetch").path("params").path("arguments");
            assertThat(promptPre.path("plugin_name").asText()).isEqualTo("remote");
            assertThat(promptPre.path("payload").path("name").asText()).isEqualTo("hello");
            assertThat(promptPre.path("payload").path("args").path("name").asText())
                    .isEqualTo("client");
            assertThat(promptPre.path("context").path("subject").asText()).isEqualTo("alice");
            assertThat(promptPre.path("context").has("authorization")).isFalse();
            JsonNode resourcePre = seen.get("resource_pre_fetch")
                    .path("params")
                    .path("arguments")
                    .path("payload");
            assertThat(resourcePre.path("uri").asText()).isEqualTo("demo://original");
            assertThat(resourcePre.path("metadata").isObject()).isTrue();
            JsonNode resourcePost = seen.get("resource_post_fetch")
                    .path("params")
                    .path("arguments")
                    .path("payload");
            assertThat(resourcePost.path("uri").asText()).isEqualTo("demo://rewritten");
            assertThat(resourcePost.path("content").path("text").asText()).isEqualTo("raw");
            assertThat(authorization.get()).isNull();
        }
    }

    @Test
    void agentHooksUseContextForgeA2AShapesAndNoCallerTransportCredential() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String, JsonNode> seen = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicReference<String> auth = new AtomicReference<>();
        try (TestServer server = new TestServer((x, b) -> {
            String hook = x.getRequestHeaders().getFirst("Mcp-Name");
            seen.put(hook, b.deepCopy());
            auth.set(x.getRequestHeaders().getFirst("Authorization"));
            if ("agent_pre_invoke".equals(hook))
                return complete(
                        b.path("id"),
                        Map.of(
                                "continue_processing",
                                true,
                                "modified_payload",
                                Map.of(
                                        "agent_id",
                                        "a1",
                                        "messages",
                                        java.util.List.of(),
                                        "parameters",
                                        Map.of("query", "safe"),
                                        "headers",
                                        Map.of("x-request-id", "plugin"))));
            return complete(b.path("id"), Map.of("continue_processing", true));
        })) {
            ExternalMcpPlugin remote = plugin(
                    server.url(),
                    PluginMode.ENFORCE,
                    Set.of(PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE));
            PluginDecision pre = remote.onAgentPreInvoke(new AgentPreInvokeContext(
                    "a1",
                    JSON.createObjectNode().put("query", "client"),
                    JSON.createObjectNode().put("x-request-id", "r1"),
                    "alice",
                    "api_token",
                    Set.of("a2a.invoke"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            assertThat(pre.value().path("parameters").path("query").asText()).isEqualTo("safe");
            remote.onAgentPostInvoke(new AgentPostInvokeContext(
                    "a1",
                    JSON.createObjectNode().put("result", "ok"),
                    true,
                    "alice",
                    "api_token",
                    Set.of("a2a.invoke"),
                    Set.of("team-a"),
                    "server-1",
                    "model"));
            JsonNode preArgs = seen.get("agent_pre_invoke").path("params").path("arguments");
            assertThat(preArgs.path("payload").path("agent_id").asText()).isEqualTo("a1");
            assertThat(preArgs.path("payload")
                            .path("messages")
                            .get(0)
                            .path("role")
                            .asText())
                    .isEqualTo("user");
            assertThat(preArgs.path("payload").path("parameters").path("query").asText())
                    .isEqualTo("client");
            assertThat(preArgs.path("context").path("subject").asText()).isEqualTo("alice");
            JsonNode post = seen.get("agent_post_invoke")
                    .path("params")
                    .path("arguments")
                    .path("payload");
            assertThat(post.path("messages").get(0).path("role").asText()).isEqualTo("assistant");
            assertThat(post.path("tool_calls").isNull()).isTrue();
            assertThat(auth.get()).isNull();
        }
    }

    @Test
    void httpHooksUseContextForgeShapesWithoutLeakingOrCreatingProtectedHeaders() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String, JsonNode> seen = new java.util.concurrent.ConcurrentHashMap<>();
        try (TestServer server = new TestServer((e, b) -> {
            String hook = e.getRequestHeaders().getFirst("Mcp-Name");
            seen.put(hook, b.deepCopy());
            if ("http_pre_request".equals(hook))
                return complete(
                        b.path("id"),
                        Map.of(
                                "continue_processing",
                                true,
                                "modified_payload",
                                Map.of(
                                        "headers",
                                        Map.of(
                                                "x-safe",
                                                "plugin",
                                                "authorization",
                                                "Bearer forged",
                                                "cookie",
                                                "forged=1",
                                                "x-api-key",
                                                "forged",
                                                "x-vault-token",
                                                "forged"))));
            return complete(
                    b.path("id"),
                    Map.of(
                            "continue_processing",
                            true,
                            "modified_payload",
                            Map.of("response_headers", Map.of("x-post", "plugin", "set-cookie", "forged=1"))));
        })) {
            ExternalMcpPlugin remote = plugin(
                    server.url(),
                    PluginMode.ENFORCE,
                    Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST));
            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, java.util.List.of(remote)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(800), 2))) {
                icu.funkye.clever.routing.GatewayRequest in = new icu.funkye.clever.routing.GatewayRequest(
                        "GET",
                        "/health",
                        null,
                        Map.of(
                                "authorization",
                                java.util.List.of("Bearer client"),
                                "cookie",
                                java.util.List.of("sid=client"),
                                "x-api-key",
                                java.util.List.of("client-key"),
                                "x-vault-token",
                                java.util.List.of("vault"),
                                "x-safe",
                                java.util.List.of("client")),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 4567));
                var transformed = pipeline.beforeHttp(in);
                assertThat(transformed.header("x-safe")).isEqualTo("plugin");
                assertThat(transformed.header("authorization")).isEqualTo("Bearer client");
                assertThat(transformed.header("cookie")).isEqualTo("sid=client");
                assertThat(transformed.header("x-api-key")).isEqualTo("client-key");
                assertThat(transformed.header("x-vault-token")).isEqualTo("vault");
                var response = pipeline.afterHttp(
                        transformed,
                        new icu.funkye.clever.routing.GatewayResponse(
                                200,
                                Map.of("set-cookie", "server=1", "x-before", "ok"),
                                "ok".getBytes(StandardCharsets.UTF_8)));
                assertThat(response.headers())
                        .containsEntry("x-post", "plugin")
                        .containsEntry("set-cookie", "server=1");
            }
            JsonNode pre = seen.get("http_pre_request")
                    .path("params")
                    .path("arguments")
                    .path("payload");
            assertThat(pre.path("path").asText()).isEqualTo("/health");
            assertThat(pre.path("method").asText()).isEqualTo("GET");
            assertThat(pre.path("client_host").asText()).isEqualTo("127.0.0.1");
            assertThat(pre.path("client_port").asInt()).isEqualTo(4567);
            assertThat(pre.path("headers").has("authorization")).isFalse();
            assertThat(pre.path("headers").has("cookie")).isFalse();
            assertThat(pre.path("headers").has("x-api-key")).isFalse();
            assertThat(pre.path("headers").has("x-vault-token")).isFalse();
            JsonNode post = seen.get("http_post_request")
                    .path("params")
                    .path("arguments")
                    .path("payload");
            assertThat(post.path("status_code").asInt()).isEqualTo(200);
            assertThat(post.path("response_headers").has("set-cookie")).isFalse();
        }
    }

    @Test
    void invalidSchemeIsRejectedBeforeInvocation() {
        assertThatThrownBy(() -> new ExternalMcpPlugin(
                        "remote",
                        "",
                        "",
                        "file:///tmp/plugin",
                        PluginMode.ENFORCE,
                        10,
                        Set.of(PluginHook.TOOL_PRE_INVOKE),
                        Set.of(),
                        client()))
                .hasMessageContaining("absolute http/https");
    }

    private static ToolPreInvokeContext pre() {
        return new ToolPreInvokeContext(
                "weather", JSON.createObjectNode(), "alice", "bearer", Set.of(), Set.of(), "", "model");
    }

    private static ExternalMcpPlugin plugin(String url, PluginMode mode, Set<PluginHook> hooks) {
        return new ExternalMcpPlugin("remote", "test", "1", url, mode, 10, hooks, Set.of("external"), client());
    }

    private static McpUpstreamClient client() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 128 * 1024, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                128 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
    }

    private static String taskResult(JsonNode id) throws Exception {
        var root = JSON.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", id.deepCopy());
        var result = root.putObject("result");
        result.put("resultType", "task");
        result.put("taskId", "remote-task");
        result.put("status", "working");
        result.put("createdAt", "2026-08-30T00:00:00Z");
        result.put("lastUpdatedAt", "2026-08-30T00:00:00Z");
        result.putNull("ttlMs");
        return JSON.writeValueAsString(root);
    }

    private static String complete(JsonNode id, Map<String, Object> structured) throws Exception {
        var root = JSON.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.set("id", id.deepCopy());
        var result = root.putObject("result");
        result.put("resultType", "complete");
        result.putArray("content");
        result.set("structuredContent", JSON.valueToTree(structured));
        return JSON.writeValueAsString(root);
    }

    private interface Responder {
        String respond(HttpExchange exchange, JsonNode body) throws Exception;
    }

    private static final class TestServer implements AutoCloseable {
        final HttpServer server;

        TestServer(Responder responder) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    JsonNode body = JSON.readTree(exchange.getRequestBody());
                    byte[] out = responder.respond(exchange, body).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, out.length);
                    exchange.getResponseBody().write(out);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
