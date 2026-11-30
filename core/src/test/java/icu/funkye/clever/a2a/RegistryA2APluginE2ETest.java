package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryA2APluginE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void preAndPostHooksWrapRealA2AAdapterAndDenyStopsNetwork() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            calls.incrementAndGet();
            received.set(JSON.readTree(exchange.getRequestBody()));
            String query = received.get().path("params").path("query").asText();
            ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
            reply.putObject("result").put("echo", query);
            reply.set("id", received.get().path("id").deepCopy());
            byte[] response = reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            CleverPlugin transformer = new CleverPlugin() {
                public String name() {
                    return "transform";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE);
                }

                public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                    var v = c.arguments().deepCopy();
                    v.withObject("params").put("query", "pre");
                    return PluginDecision.allow(v);
                }

                public PluginDecision onToolPostInvoke(ToolPostInvokeContext c) {
                    var v = (tools.jackson.databind.node.ObjectNode) c.result().deepCopy();
                    v.put("postProcessed", true);
                    return PluginDecision.allow(v);
                }
            };
            try (PluginPipeline pipeline = pipeline(transformer)) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set(
                        "arguments",
                        JSON.createObjectNode()
                                .put("method", "SendMessage")
                                .set("params", JSON.createObjectNode().put("query", "client")));
                JsonNode result = service.callTool("a2a_planner", params, request());
                assertThat(calls).hasValue(1);
                assertThat(received.get().path("params").path("query").asText()).isEqualTo("pre");
                assertThat(result.path("structuredContent")
                                .path("result")
                                .path("echo")
                                .asText())
                        .isEqualTo("pre");
                assertThat(result.path("postProcessed").asBoolean()).isTrue();
            }
            CleverPlugin blocker = new CleverPlugin() {
                public String name() {
                    return "block";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) {
                    return PluginDecision.deny("blocked");
                }
            };
            try (PluginPipeline pipeline = pipeline(blocker)) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));
                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessage("blocked");
                assertThat(calls).hasValue(1);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void mcpA2AToolUsesTheSameVersionedMethodNamesAsTheDirectA2AApi() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        AtomicReference<String> versionHeader = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                received.set(JSON.readTree(exchange.getRequestBody()));
                versionHeader.set(exchange.getRequestHeaders().getFirst("A2A-Version"));
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.putObject("result").put("ok", true);
                reply.set("id", received.get().path("id").deepCopy());
                byte[] response = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            String[][] cases = {
                {"0.2", null, "message/send"},
                {"0.2", "SendMessage", "message/send"},
                {"0.2", "GetTask", "tasks/get"},
                {"v0.2.9", "tasks/cancel", "tasks/cancel"},
                {"1.0", null, "SendMessage"},
                {"1.0", "message/send", "SendMessage"},
                {"1.0", "tasks/get", "GetTask"}
            };
            for (int i = 0; i < cases.length; i++) {
                String[] testCase = cases[i];
                A2AAgentRecord agent = new A2AAgentRecord(
                        "a1",
                        "planner",
                        "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                        "jsonrpc",
                        testCase[0],
                        null,
                        List.of(),
                        "none",
                        null,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                try (PluginPipeline pipeline = PluginPipeline.disabled()) {
                    RegistryMcpGatewayService service = service(agent, executor, pipeline);
                    ObjectNode arguments = JSON.createObjectNode();
                    arguments.set("params", JSON.createObjectNode().put("query", "hello"));
                    if (testCase[1] != null) arguments.put("method", testCase[1]);
                    ObjectNode toolCall = JSON.createObjectNode();
                    toolCall.set("arguments", arguments);
                    JsonNode result = service.callTool("a2a_planner", toolCall, request());

                    assertThat(result.path("isError").asBoolean())
                            .as(testCase[0])
                            .isFalse();
                    assertThat(received.get().path("method").asText())
                            .as(testCase[0] + "/" + testCase[1])
                            .isEqualTo(testCase[2]);
                    assertThat(received.get().path("params").path("query").asText())
                            .isEqualTo("hello");
                    assertThat(versionHeader.get()).startsWith(testCase[0].startsWith("1") ? "1." : "0.");
                    assertThat(network).hasValue(i + 1);
                }
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void mcpA2AToolRejectsMalformedOrUncorrelatedSuccessfulJsonRpcReplies() throws Exception {
        AtomicReference<String> responseMode = new AtomicReference<>("valid");
        AtomicInteger network = new AtomicInteger();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                JsonNode requestBody = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", requestBody.path("id").deepCopy());
                String mode = responseMode.get();
                switch (mode) {
                    case "valid",
                            "wrong-id",
                            "wrong-version",
                            "numeric-version",
                            "wrong-media",
                            "missing-media",
                            "duplicate-media",
                            "conflicting-media",
                            "merged-media",
                            "unterminated-media",
                            "unquoted-media",
                            "quoted-parameter",
                            "invalid-utf8",
                            "valid-utf8",
                            "duplicate-field",
                            "trailing-json",
                            "trailing-garbage",
                            "both" -> {
                        ObjectNode result = reply.putObject("result");
                        result.put("ok", true);
                        if ("invalid-utf8".equals(mode)) result.put("text", "bad");
                        if ("valid-utf8".equals(mode)) result.put("text", "日本語 / 中文 / 한국어");
                        if ("wrong-id".equals(mode)) reply.put("id", "unrelated-task");
                        if ("wrong-version".equals(mode)) reply.put("jsonrpc", "1.0");
                        if ("numeric-version".equals(mode)) reply.put("jsonrpc", 2.0);
                        if ("both".equals(mode))
                            reply.putObject("error").put("code", -32000).put("message", "double result");
                    }
                    case "error", "bad-error" -> {
                        ObjectNode error = reply.putObject("error");
                        error.put("code", -32000);
                        if ("error".equals(mode)) error.put("message", "upstream failure");
                    }
                    case "no-outcome", "html", "http-error", "http-redirect" -> {}
                    default -> throw new IllegalStateException("Unsupported test case: " + mode);
                }
                String rendered =
                        switch (mode) {
                            case "html" -> "<html>bad gateway</html>";
                            case "http-error" -> "upstream temporarily unavailable";
                            case "http-redirect" -> "redirect refused";
                            case "duplicate-field" ->
                                "{\"jsonrpc\":\"2.0\",\"id\":\""
                                        + requestBody.path("id").asText()
                                        + "\",\"result\":{\"ok\":true},\"result\":{\"ok\":false}}";
                            case "trailing-json" -> reply + " {}";
                            case "trailing-garbage" -> reply + " unexpected";
                            default -> reply.toString();
                        };
                byte[] body = rendered.getBytes(StandardCharsets.UTF_8);
                if ("invalid-utf8".equals(mode)) {
                    // All characters in this test response are ASCII before
                    // corruption, so the string index equals the byte index.
                    // A leading C3 followed by ASCII 'a' is invalid UTF-8,
                    // but new String(bytes, UTF_8) would silently replace it.
                    int invalidAt = rendered.indexOf("\"bad\"");
                    if (invalidAt < 0) throw new IllegalStateException("missing UTF-8 test marker");
                    body[invalidAt + 1] = (byte) 0xc3;
                }
                if (!"missing-media".equals(mode)) {
                    exchange.getResponseHeaders()
                            .set(
                                    "content-type",
                                    switch (mode) {
                                        case "wrong-media" -> "text/html; charset=utf-8";
                                        case "merged-media" -> "application/json; charset=utf-8, text/html";
                                        case "unterminated-media" ->
                                            "application/json; profile=\"unterminated, text/html";
                                        case "unquoted-media" ->
                                            "application/json; profile=unquoted\"value, text/html\"";
                                        case "quoted-parameter" -> "application/json; profile=\"urn:example,alpha\"";
                                        default -> "application/json; charset=utf-8";
                                    });
                    if ("duplicate-media".equals(mode) || "conflicting-media".equals(mode)) {
                        // Even two identical Content-Type fields are ambiguous
                        // because this is not an HTTP list-valued field.
                        exchange.getResponseHeaders()
                                .add(
                                        "content-type",
                                        "conflicting-media".equals(mode)
                                                ? "text/html; charset=utf-8"
                                                : "application/json; charset=utf-8");
                    }
                }
                exchange.sendResponseHeaders(
                        "http-error".equals(mode) ? 502 : "http-redirect".equals(mode) ? 302 : 200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            try (PluginPipeline pipeline = PluginPipeline.disabled()) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);
                ObjectNode toolCall = JSON.createObjectNode();
                toolCall.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));
                JsonNode valid = service.callTool("a2a_planner", toolCall, request());
                assertThat(valid.path("isError").asBoolean()).isFalse();
                assertThat(valid.path("structuredContent")
                                .path("result")
                                .path("ok")
                                .asBoolean())
                        .isTrue();

                responseMode.set("error");
                JsonNode upstreamError = service.callTool("a2a_planner", toolCall, request());
                assertThat(upstreamError.path("isError").asBoolean()).isTrue();
                assertThat(upstreamError
                                .path("structuredContent")
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32000);

                responseMode.set("http-error");
                JsonNode httpError = service.callTool("a2a_planner", toolCall, request());
                assertThat(httpError.path("isError").asBoolean()).isTrue();

                responseMode.set("http-redirect");
                JsonNode redirect = service.callTool("a2a_planner", toolCall, request());
                assertThat(redirect.path("isError").asBoolean()).isTrue();

                int expectedCalls = 4;
                for (String invalid : List.of(
                        "wrong-id",
                        "wrong-version",
                        "numeric-version",
                        "wrong-media",
                        "missing-media",
                        "duplicate-media",
                        "conflicting-media",
                        "merged-media",
                        "unterminated-media",
                        "unquoted-media",
                        "invalid-utf8",
                        "duplicate-field",
                        "trailing-json",
                        "trailing-garbage",
                        "both",
                        "bad-error",
                        "no-outcome",
                        "html")) {
                    responseMode.set(invalid);
                    assertThatThrownBy(() -> service.callTool("a2a_planner", toolCall, request()))
                            .as(invalid)
                            .isInstanceOf(McpServiceException.class)
                            .satisfies(error -> assertThat(((McpServiceException) error).code())
                                    .isEqualTo(-32603))
                            .hasMessageContaining("invalid JSON-RPC response");
                    assertThat(network).hasValue(++expectedCalls);
                }
                // Commas inside correctly quoted parameter values remain legal.
                responseMode.set("quoted-parameter");
                JsonNode quotedResult = service.callTool("a2a_planner", toolCall, request());
                assertThat(quotedResult.path("isError").asBoolean()).isFalse();
                assertThat(network).hasValue(++expectedCalls);

                responseMode.set("valid-utf8");
                JsonNode unicodeResult = service.callTool("a2a_planner", toolCall, request());
                assertThat(unicodeResult.path("isError").asBoolean()).isFalse();
                assertThat(unicodeResult
                                .path("structuredContent")
                                .path("result")
                                .path("text")
                                .asText())
                        .isEqualTo("日本語 / 中文 / 한국어");
                assertThat(network).hasValue(++expectedCalls);

                // Direct A2A invokes intentionally return raw upstream status, MIME and body.
                // Tightening the MCP Tool projection must not change that transparent contract.
                responseMode.set("wrong-media");
                ObjectNode directRpc = JSON.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("method", "SendMessage")
                        .put("id", "direct-id");
                directRpc.set("params", JSON.createObjectNode());
                var rawResponse = executor.invokeJsonRpc(agent, directRpc, request());
                assertThat(rawResponse.status()).isEqualTo(200);
                assertThat(rawResponse.headers()).containsEntry("content-type", "text/html; charset=utf-8");
                assertThat(JSON.readTree(rawResponse.body()).path("id").asText())
                        .isEqualTo("direct-id");
                assertThat(network).hasValue(++expectedCalls);

                responseMode.set("merged-media");
                rawResponse = executor.invokeJsonRpc(agent, directRpc, request());
                assertThat(rawResponse.status()).isEqualTo(200);
                assertThat(rawResponse.headers())
                        .containsEntry("content-type", "application/json; charset=utf-8, text/html");
                assertThat(JSON.readTree(rawResponse.body()).path("id").asText())
                        .isEqualTo("direct-id");
                assertThat(network).hasValue(++expectedCalls);

                // The direct A2A proxy still returns the upstream bytes, even
                // when an MCP projection of the same success must fail closed.
                responseMode.set("invalid-utf8");
                rawResponse = executor.invokeJsonRpc(agent, directRpc, request());
                assertThat(rawResponse.status()).isEqualTo(200);
                assertThat(rawResponse.body()).contains((byte) 0xc3);
                assertThat(network).hasValue(++expectedCalls);

                responseMode.set("missing-media");
                rawResponse = executor.invokeJsonRpc(agent, directRpc, request());
                assertThat(rawResponse.status()).isEqualTo(200);
                assertThat(rawResponse.headers()).doesNotContainKey("content-type");
                assertThat(JSON.readTree(rawResponse.body()).path("id").asText())
                        .isEqualTo("direct-id");
                assertThat(network).hasValue(++expectedCalls);

                // Direct calls preserve the upstream status/body. Because
                // GatewayResponse supports only singleton headers, they must
                // not select one of two identical or conflicting media types.
                for (String ambiguous : List.of("duplicate-media", "conflicting-media")) {
                    responseMode.set(ambiguous);
                    rawResponse = executor.invokeJsonRpc(agent, directRpc, request());
                    assertThat(rawResponse.status()).as(ambiguous).isEqualTo(200);
                    assertThat(rawResponse.headers()).as(ambiguous).doesNotContainKey("content-type");
                    assertThat(JSON.readTree(rawResponse.body()).path("id").asText())
                            .isEqualTo("direct-id");
                    assertThat(network).hasValue(++expectedCalls);
                }
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void a2aToolRejectsArgumentsThatViolateAdvertisedInputSchemaBeforeNetwork() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                JsonNode incoming = JSON.readTree(exchange.getRequestBody());
                received.set(incoming.deepCopy());
                ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", incoming.get("id").deepCopy());
                response.putObject("result").put("ok", true);
                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            try (PluginPipeline pipeline = PluginPipeline.disabled()) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);

                ObjectNode missingParams = JSON.createObjectNode();
                missingParams.put("method", "SendMessage");
                ObjectNode request = JSON.createObjectNode();
                request.set("arguments", missingParams);
                assertThatThrownBy(() -> service.callTool("a2a_planner", request, request()))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                        .hasMessageContaining("inputSchema")
                        .hasMessageContaining("required");

                ObjectNode badMethod = JSON.createObjectNode();
                badMethod.put("method", 42);
                badMethod.putObject("params");
                ObjectNode second = JSON.createObjectNode();
                second.set("arguments", badMethod);
                assertThatThrownBy(() -> service.callTool("a2a_planner", second, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("inputSchema")
                        .hasMessageContaining("type");

                for (JsonNode invalid : List.of(
                        JSON.getNodeFactory().textNode("not-structured"),
                        JSON.getNodeFactory().numberNode(4),
                        JSON.getNodeFactory().booleanNode(true),
                        JSON.nullNode())) {
                    ObjectNode wrong = JSON.createObjectNode();
                    wrong.set("params", invalid);
                    ObjectNode wrongCall = JSON.createObjectNode();
                    wrongCall.set("arguments", wrong);
                    assertThatThrownBy(() -> service.callTool("a2a_planner", wrongCall, request()))
                            .as(invalid.toString())
                            .isInstanceOfSatisfying(McpServiceException.class, failure -> assertThat(failure.code())
                                    .isEqualTo(-32602))
                            .hasMessageContaining("inputSchema");
                }
                assertThat(network).hasValue(0);

                JsonNode schema = service.listTools(request())
                        .get(0)
                        .path("inputSchema")
                        .path("properties")
                        .path("params")
                        .path("type");
                assertThat(schema.isArray()).isTrue();
                assertThat(schema.get(0).asText()).isEqualTo("object");
                assertThat(schema.get(1).asText()).isEqualTo("array");

                ArrayNode positional = JSON.createArrayNode();
                positional.add("first");
                positional.addObject().put("priority", 3);
                ObjectNode positionalArguments = JSON.createObjectNode();
                positionalArguments.set("params", positional);
                ObjectNode positionalCall = JSON.createObjectNode();
                positionalCall.set("arguments", positionalArguments);
                JsonNode result = service.callTool("a2a_planner", positionalCall, request());
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(received.get().get("params")).isEqualTo(positional);
                assertThat(network).hasValue(1);

                ObjectNode named = JSON.createObjectNode().put("query", "by-name");
                ObjectNode namedArguments = JSON.createObjectNode();
                namedArguments.set("params", named);
                ObjectNode namedCall = JSON.createObjectNode();
                namedCall.set("arguments", namedArguments);
                assertThat(service.callTool("a2a_planner", namedCall, request())
                                .path("isError")
                                .asBoolean())
                        .isFalse();
                assertThat(received.get().get("params")).isEqualTo(named);
                assertThat(network).hasValue(2);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void agentHooksTransformParamsRefilterHeadersAndPostFailureIsFailOpen() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<JsonNode> receivedBody = new AtomicReference<>();
        AtomicReference<com.sun.net.httpserver.Headers> receivedHeaders = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            network.incrementAndGet();
            receivedBody.set(JSON.readTree(exchange.getRequestBody()));
            receivedHeaders.set(exchange.getRequestHeaders());
            ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
            reply.putObject("result").put("ok", true);
            reply.set("id", receivedBody.get().path("id").deepCopy());
            byte[] response = reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("x-keep", "x-drop", "authorization", "cookie", "x-vault-tokens"),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            AtomicInteger postCalls = new AtomicInteger();
            CleverPlugin plugin = new CleverPlugin() {
                public String name() {
                    return "agent-policy";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.AGENT_PRE_INVOKE, PluginHook.AGENT_POST_INVOKE);
                }

                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c) {
                    ObjectNode p = c.mutablePayload();
                    ((ObjectNode) p.get("parameters")).put("query", "agent-pre");
                    ObjectNode h = (ObjectNode) p.get("headers");
                    h.remove("x-drop");
                    h.put("x-keep", "plugin");
                    h.put("authorization", "Bearer injected");
                    h.put("cookie", "evil=1");
                    h.put("x-vault-tokens", "vault-secret");
                    h.put("x-not-whitelisted", "nope");
                    return PluginDecision.allow(p);
                }

                public PluginDecision onAgentPostInvoke(AgentPostInvokeContext c) {
                    postCalls.incrementAndGet();
                    throw new IllegalStateException("post failure must not fail response");
                }
            };
            try (PluginPipeline pipeline = pipeline(plugin)) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set(
                        "arguments",
                        JSON.createObjectNode()
                                .set("params", JSON.createObjectNode().put("query", "client")));
                GatewayRequest req = new GatewayRequest(
                                "POST",
                                "/mcp",
                                null,
                                Map.of(
                                        "x-keep",
                                        List.of("client"),
                                        "x-drop",
                                        List.of("drop"),
                                        "authorization",
                                        List.of("Bearer caller"),
                                        "cookie",
                                        List.of("sid=caller"),
                                        "x-vault-tokens",
                                        List.of("caller-vault")),
                                new byte[0],
                                new InetSocketAddress("127.0.0.1", 1))
                        .withPrincipal(Principal.bootstrap());
                JsonNode result = service.callTool("a2a_planner", params, req);
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(receivedBody.get().path("params").path("query").asText())
                        .isEqualTo("agent-pre");
                assertThat(receivedHeaders.get().getFirst("x-keep")).isEqualTo("plugin");
                assertThat(receivedHeaders.get().getFirst("x-drop")).isNull();
                assertThat(receivedHeaders.get().getFirst("authorization")).isNull();
                assertThat(receivedHeaders.get().getFirst("cookie")).isNull();
                assertThat(receivedHeaders.get().getFirst("x-vault-tokens")).isNull();
                assertThat(receivedHeaders.get().getFirst("x-not-whitelisted")).isNull();
                assertThat(postCalls).hasValue(1);
                assertThat(network).hasValue(1);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void mcpA2AToolPreservesRepeatedAllowlistedHeadersAcrossAgentPlugins() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<List<String>> receivedMulti = new AtomicReference<>();
        AtomicReference<String> receivedBlocked = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                receivedMulti.set(exchange.getRequestHeaders().get("X-Multi"));
                receivedBlocked.set(exchange.getRequestHeaders().getFirst("X-Blocked"));
                JsonNode requestBody = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", requestBody.get("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("X-Multi"),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    0L);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            GatewayRequest incoming = new GatewayRequest(
                            "POST",
                            "/mcp",
                            null,
                            Map.of("X-Multi", List.of("red", "blue"), "X-Blocked", List.of("not-allowlisted")),
                            new byte[0],
                            new InetSocketAddress("127.0.0.1", 1))
                    .withPrincipal(Principal.bootstrap());
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));

            try (PluginPipeline disabled = PluginPipeline.disabled()) {
                RegistryMcpGatewayService service = service(agent, executor, disabled);
                JsonNode result = service.callTool("a2a_planner", params, incoming);
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(receivedMulti.get()).containsExactlyInAnyOrder("red", "blue");
                assertThat(receivedBlocked.get()).isNull();
                assertThat(network).hasValue(1);
            }

            CleverPlugin transform = new CleverPlugin() {
                public String name() {
                    return "multi-header-transform";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.AGENT_PRE_INVOKE);
                }

                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                    assertThat(context.headers().path("X-Multi").isArray()).isTrue();
                    assertThat(context.headers().path("X-Multi").size()).isEqualTo(2);
                    ObjectNode payload = context.mutablePayload();
                    ObjectNode headers = (ObjectNode) payload.get("headers");
                    ArrayNode multi = (ArrayNode) headers.get("X-Multi");
                    multi.remove(0);
                    multi.add("green");
                    headers.putArray("X-Blocked").add("plugin-injected");
                    return PluginDecision.allow(payload);
                }
            };
            try (PluginPipeline pipeline = pipeline(transform)) {
                JsonNode result = service(agent, executor, pipeline).callTool("a2a_planner", params, incoming);
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(receivedMulti.get()).containsExactlyInAnyOrder("blue", "green");
                assertThat(receivedBlocked.get()).isNull();
                assertThat(network).hasValue(2);
            }

            CleverPlugin malformed = new CleverPlugin() {
                public String name() {
                    return "non-string-header-item";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.AGENT_PRE_INVOKE);
                }

                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                    ObjectNode payload = context.mutablePayload();
                    ((ArrayNode) payload.path("headers").get("X-Multi")).add(42);
                    return PluginDecision.allow(payload);
                }
            };
            try (PluginPipeline pipeline = pipeline(malformed)) {
                assertThatThrownBy(() -> service(agent, executor, pipeline).callTool("a2a_planner", params, incoming))
                        .isInstanceOfSatisfying(McpServiceException.class, error -> assertThat(error.code())
                                .isEqualTo(-32603));
                assertThat(network).hasValue(2);
            }

            // The direct API already preserves repeated values and remains unchanged.
            ObjectNode rpc = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "direct-request");
            rpc.set("params", JSON.createObjectNode());
            assertThat(executor.invokeJsonRpc(agent, rpc, incoming).status()).isEqualTo(200);
            assertThat(receivedMulti.get()).containsExactlyInAnyOrder("red", "blue");
            assertThat(receivedBlocked.get()).isNull();
            assertThat(network).hasValue(3);
        } finally {
            http.stop(0);
        }
    }

    @Test
    void agentPreDenyStopsA2ANetwork() throws Exception {
        AtomicInteger network = new AtomicInteger();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", e -> {
            network.incrementAndGet();
            e.sendResponseHeaders(500, -1);
            e.close();
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            CleverPlugin deny = new CleverPlugin() {
                public String name() {
                    return "deny-agent";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.AGENT_PRE_INVOKE);
                }

                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c) {
                    return PluginDecision.deny("agent denied");
                }
            };
            try (PluginPipeline pipeline = pipeline(deny)) {
                RegistryMcpGatewayService service = service(agent, executor, pipeline);
                var params = JSON.createObjectNode();
                params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));
                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessage("agent denied");
                assertThat(network).hasValue(0);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void a2aToolRechecksRegistrationAfterAgentPluginBeforeEveryHttpAttempt() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> upstreamAuthorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                upstreamAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode requestBody = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", requestBody.path("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
            A2AAgentRecord initial = new A2AAgentRecord(
                    "a1",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "bearer",
                    JSON.createObjectNode().put("token", "old-secret"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    0L);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));

            for (String change :
                    List.of("rotate", "rotate-unversioned", "endpoint-unversioned", "disable", "delete", "rename")) {
                AtomicReference<A2AAgentRecord> registered = new AtomicReference<>(initial);
                AtomicInteger beforeHooks = new AtomicInteger();
                A2AAgentStore liveStore = mutableAgents(registered);
                CleverPlugin changeDuringHook = new CleverPlugin() {
                    public String name() {
                        return "replace-registration";
                    }

                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.AGENT_PRE_INVOKE);
                    }

                    public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                        if (beforeHooks.incrementAndGet() == 1) {
                            if ("delete".equals(change)) {
                                registered.set(null);
                            } else {
                                registered.set(new A2AAgentRecord(
                                        initial.id(),
                                        "rename".equals(change) ? "renamed" : initial.name(),
                                        "endpoint-unversioned".equals(change)
                                                ? "http://127.0.0.1:9/moved"
                                                : initial.endpointUrl(),
                                        initial.agentType(),
                                        initial.protocolVersion(),
                                        initial.description(),
                                        initial.passthroughHeaders(),
                                        initial.authType(),
                                        ("rotate".equals(change) || "rotate-unversioned".equals(change))
                                                ? JSON.createObjectNode().put("token", "fresh-secret")
                                                : initial.authConfig(),
                                        initial.tags(),
                                        initial.timeoutMs(),
                                        !"disable".equals(change),
                                        initial.visibility(),
                                        initial.teamId(),
                                        initial.ownerId(),
                                        initial.createdAt(),
                                        initial.updatedAt() + 1,
                                        ("rotate-unversioned".equals(change) || "endpoint-unversioned".equals(change))
                                                ? initial.version()
                                                : initial.version() + 1));
                            }
                        }
                        return PluginDecision.allow(context.mutablePayload());
                    }
                };
                int beforeNetwork = network.get();
                try (PluginPipeline pipeline = pipeline(changeDuringHook)) {
                    RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                            emptyRegistry(),
                            null,
                            disabledTasks(),
                            null,
                            null,
                            null,
                            null,
                            liveStore,
                            executor,
                            PlatformRuntimeMetrics.disabled(),
                            null,
                            new McpAppsPolicy(false),
                            pipeline);
                    assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                            .as(change)
                            .isInstanceOf(McpServiceException.class)
                            .hasMessage("A2A agent changed during invocation");
                    assertThat(network).as(change).hasValue(beforeNetwork);

                    if ("rotate".equals(change) || "rotate-unversioned".equals(change)) {
                        JsonNode retried = service.callTool("a2a_planner", params, request());
                        assertThat(retried.path("isError").asBoolean()).isFalse();
                        assertThat(network).hasValue(beforeNetwork + 1);
                        assertThat(upstreamAuthorization.get()).isEqualTo("Bearer fresh-secret");
                    }
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void credentialRotationDuringTransportPreparationDoesNotLeakStaleBearerThroughMcpTool() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> seenAuth = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", body.get("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] response = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            AtomicReference<A2AAgentRecord> live = new AtomicReference<>();
            AtomicReference<A2AAgentRecord> rotated = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicBoolean changeOnCredentialRead =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            // The old bearer value is first materialized in the transport's
            // auth-header preparation, after the original MCP pre-invoke
            // registration check. A real concurrent admin rotation here
            // must be rejected before any HTTP network dispatch.
            ObjectNode staleAuth = new ObjectNode(JSON.getNodeFactory()) {
                @Override
                public JsonNode get(String name) {
                    if ("token".equals(name) && changeOnCredentialRead.compareAndSet(true, false)) {
                        live.set(rotated.get());
                    }
                    return super.get(name);
                }
            };
            staleAuth.put("token", "old-secret");
            String endpoint = "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a";
            A2AAgentRecord first = new A2AAgentRecord(
                    "a1",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "bearer",
                    staleAuth,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    0L);
            rotated.set(new A2AAgentRecord(
                    first.id(),
                    first.name(),
                    first.endpointUrl(),
                    first.agentType(),
                    first.protocolVersion(),
                    first.description(),
                    first.passthroughHeaders(),
                    first.authType(),
                    JSON.createObjectNode().put("token", "new-secret"),
                    first.tags(),
                    first.timeoutMs(),
                    true,
                    first.visibility(),
                    first.teamId(),
                    first.ownerId(),
                    first.createdAt(),
                    first.updatedAt() + 1,
                    first.version() + 1));
            live.set(first);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));
            try (PluginPipeline pipeline = PluginPipeline.disabled()) {
                RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                        emptyRegistry(),
                        null,
                        disabledTasks(),
                        null,
                        null,
                        null,
                        null,
                        mutableAgents(live),
                        executor,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline);

                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                        .isInstanceOfSatisfying(McpServiceException.class, error -> assertThat(error.code())
                                .isEqualTo(-32003))
                        .hasMessage("A2A agent changed during invocation");
                assertThat(network).hasValue(0);
                // The current record holds the instrumented auth node directly;
                // prove the simulated rotation happened during credential reads.
                assertThat(changeOnCredentialRead.get()).isFalse();

                // A new invocation may use the rotated credential, never the
                // stale request's old bearer token.
                JsonNode fresh = service.callTool("a2a_planner", params, request());
                assertThat(fresh.path("isError").asBoolean()).isFalse();
                assertThat(network).hasValue(1);
                assertThat(seenAuth.get()).isEqualTo("Bearer new-secret");
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void retryPolicyCannotReplayAnA2AToolAttemptAfterCredentialRotation() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> seenAuthorization = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                JsonNode received = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", received.path("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] body = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AAgentRecord initial = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "bearer",
                    JSON.createObjectNode().put("token", "old-secret"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            AtomicReference<A2AAgentRecord> registered = new AtomicReference<>(initial);
            AtomicInteger retryDecisions = new AtomicInteger();
            CleverPlugin rotateBeforeRetry = new CleverPlugin() {
                public String name() {
                    return "rotate-on-retry";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public ToolRetryDirective onToolRetry(ToolPostInvokeContext context, int attempt, JsonNode config) {
                    if (retryDecisions.getAndIncrement() != 0) return ToolRetryDirective.none();
                    registered.set(new A2AAgentRecord(
                            initial.id(),
                            initial.name(),
                            initial.endpointUrl(),
                            initial.agentType(),
                            initial.protocolVersion(),
                            initial.description(),
                            initial.passthroughHeaders(),
                            initial.authType(),
                            JSON.createObjectNode().put("token", "new-secret"),
                            initial.tags(),
                            initial.timeoutMs(),
                            true,
                            initial.visibility(),
                            initial.teamId(),
                            initial.ownerId(),
                            initial.createdAt(),
                            initial.updatedAt() + 1,
                            initial.version() + 1));
                    return ToolRetryDirective.retryAfter(0L);
                }
            };
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            try (PluginPipeline pipeline = pipeline(rotateBeforeRetry)) {
                RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                        emptyRegistry(),
                        null,
                        disabledTasks(),
                        null,
                        null,
                        null,
                        null,
                        mutableAgents(registered),
                        executor,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline);
                ObjectNode params = JSON.createObjectNode();
                params.set(
                        "arguments",
                        JSON.createObjectNode()
                                .set("params", JSON.createObjectNode().put("query", "retry")));

                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessage("A2A agent changed during invocation");
                assertThat(network).hasValue(1);
                // Only the already-sent first request used the old credential.
                assertThat(seenAuthorization.get()).isEqualTo("Bearer old-secret");
                assertThat(retryDecisions).hasValue(1);

                // A new tools/call resolves the updated durable registration.
                JsonNode fresh = service.callTool("a2a_planner", params, request());
                assertThat(fresh.path("isError").asBoolean()).isFalse();
                assertThat(network).hasValue(2);
                assertThat(seenAuthorization.get()).isEqualTo("Bearer new-secret");
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void scopedA2AToolRechecksVirtualServerAfterPluginMutations() throws Exception {
        AtomicInteger network = new AtomicInteger();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                JsonNode requestBody = JSON.readTree(exchange.getRequestBody());
                ObjectNode reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", requestBody.path("id").deepCopy());
                reply.putObject("result").put("ok", true);
                byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "bearer",
                    JSON.createObjectNode().put("token", "server-secret"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    0L);
            ServerRecord original = new ServerRecord(
                    "server-1",
                    "agents",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(agent.id()),
                    Set.of(),
                    1L,
                    1L,
                    0L);
            A2AExecutor executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            ObjectNode params = JSON.createObjectNode();
            params.set("arguments", JSON.createObjectNode().set("params", JSON.createObjectNode()));

            for (String mutation : List.of("detach", "disable", "delete", "scope", "version")) {
                AtomicReference<ServerRecord> current = new AtomicReference<>(original);
                AtomicInteger lookups = new AtomicInteger();
                ServerStore liveStore = new ServerStore() {
                    public List<ServerRecord> list() {
                        return Optional.ofNullable(current.get()).stream().toList();
                    }

                    public Optional<ServerRecord> get(String id) {
                        lookups.incrementAndGet();
                        return Optional.ofNullable(current.get())
                                .filter(server -> server.id().equals(id));
                    }

                    public ServerRecord create(ServerRecord value) {
                        throw new UnsupportedOperationException();
                    }

                    public ServerRecord update(ServerRecord value) {
                        throw new UnsupportedOperationException();
                    }

                    public boolean delete(String id) {
                        throw new UnsupportedOperationException();
                    }
                };
                CleverPlugin revokeServerDuringHook = new CleverPlugin() {
                    public String name() {
                        return "mutate-server-before-a2a";
                    }

                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.AGENT_PRE_INVOKE);
                    }

                    public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                        if ("delete".equals(mutation)) {
                            current.set(null);
                        } else {
                            current.set(new ServerRecord(
                                    original.id(),
                                    original.name(),
                                    original.description(),
                                    original.icon(),
                                    original.tags(),
                                    !"disable".equals(mutation),
                                    "scope".equals(mutation) ? Visibility.PRIVATE : original.visibility(),
                                    original.teamId(),
                                    "scope".equals(mutation) ? "another-owner" : original.ownerId(),
                                    original.toolIds(),
                                    original.resourceIds(),
                                    original.promptIds(),
                                    "detach".equals(mutation) ? Set.of() : original.a2aAgentIds(),
                                    original.grpcServiceIds(),
                                    original.createdAt(),
                                    original.updatedAt() + 1,
                                    "scope".equals(mutation) ? original.version() : original.version() + 1));
                        }
                        return PluginDecision.allow(context.mutablePayload());
                    }
                };
                try (PluginPipeline pipeline = pipeline(revokeServerDuringHook)) {
                    RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                            emptyRegistry(),
                            null,
                            disabledTasks(),
                            liveStore,
                            original,
                            null,
                            null,
                            fixedAgents(agent),
                            executor,
                            PlatformRuntimeMetrics.disabled(),
                            null,
                            new McpAppsPolicy(false),
                            pipeline);
                    assertThatThrownBy(() -> service.callTool("a2a_planner", params, request()))
                            .as(mutation)
                            .isInstanceOfSatisfying(McpServiceException.class, failure -> {
                                assertThat(failure.code()).isEqualTo(-32003);
                                assertThat(failure.getMessage()).isEqualTo("A2A agent changed during invocation");
                            });
                    assertThat(network).as(mutation).hasValue(0);
                    assertThat(lookups).as(mutation).hasValue(1);
                }
            }

            // Unchanged Server membership still permits a call; the last-minute
            // database read is a fence, not a blanket block on scoped traffic.
            AtomicReference<ServerRecord> unchanged = new AtomicReference<>(original);
            AtomicInteger lookups = new AtomicInteger();
            ServerStore stableStore = new ServerStore() {
                public List<ServerRecord> list() {
                    return List.of(original);
                }

                public Optional<ServerRecord> get(String id) {
                    lookups.incrementAndGet();
                    return Optional.ofNullable(unchanged.get())
                            .filter(server -> server.id().equals(id));
                }

                public ServerRecord create(ServerRecord value) {
                    throw new UnsupportedOperationException();
                }

                public ServerRecord update(ServerRecord value) {
                    throw new UnsupportedOperationException();
                }

                public boolean delete(String id) {
                    throw new UnsupportedOperationException();
                }
            };
            RegistryMcpGatewayService working = new RegistryMcpGatewayService(
                    emptyRegistry(),
                    null,
                    disabledTasks(),
                    stableStore,
                    original,
                    null,
                    null,
                    fixedAgents(agent),
                    executor);
            assertThat(working.callTool("a2a_planner", params, request())
                            .path("isError")
                            .asBoolean())
                    .isFalse();
            assertThat(network).hasValue(1);
            assertThat(lookups).hasValue(1);
        } finally {
            http.stop(0);
        }
    }

    private static A2AAgentStore mutableAgents(AtomicReference<A2AAgentRecord> live) {
        return new A2AAgentStore() {
            public List<A2AAgentRecord> list(boolean includeInactive) {
                A2AAgentRecord current = live.get();
                return current != null && (includeInactive || current.enabled()) ? List.of(current) : List.of();
            }

            public Optional<A2AAgentRecord> get(String id) {
                return Optional.ofNullable(live.get()).filter(a -> a.id().equals(id));
            }

            public Optional<A2AAgentRecord> findByName(String name) {
                return Optional.ofNullable(live.get()).filter(a -> a.name().equals(name));
            }

            public A2AAgentRecord create(A2AAgentRecord value) {
                throw new UnsupportedOperationException();
            }

            public A2AAgentRecord update(A2AAgentRecord value, long version) {
                throw new UnsupportedOperationException();
            }

            public boolean delete(String id) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static RegistryMcpGatewayService service(A2AAgentRecord agent, A2AExecutor executor, PluginPipeline p) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                null,
                null,
                null,
                fixedAgents(agent),
                executor,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                p);
    }

    private static PluginPipeline pipeline(CleverPlugin p) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(p)), new PluginExecutionSettings(Duration.ofMillis(500), 4));
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1))
                .withPrincipal(Principal.bootstrap());
    }

    private static A2AAgentStore fixedAgents(A2AAgentRecord a) {
        return new A2AAgentStore() {
            public List<A2AAgentRecord> list(boolean x) {
                return List.of(a);
            }

            public Optional<A2AAgentRecord> get(String id) {
                return Optional.of(a);
            }

            public Optional<A2AAgentRecord> findByName(String n) {
                return a.name().equals(n) ? Optional.of(a) : Optional.empty();
            }

            public A2AAgentRecord create(A2AAgentRecord v) {
                throw new UnsupportedOperationException();
            }

            public A2AAgentRecord update(A2AAgentRecord v, long e) {
                throw new UnsupportedOperationException();
            }

            public boolean delete(String id) {
                return false;
            }
        };
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
            public List<GatewayRecord> listGateways() {
                return List.of();
            }

            public Optional<GatewayRecord> getGateway(String id) {
                return Optional.empty();
            }

            public GatewayRecord createGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public GatewayRecord updateGateway(GatewayRecord v) {
                throw new UnsupportedOperationException();
            }

            public boolean deleteGateway(String id) {
                return false;
            }

            public void replaceSnapshot(String id, List<ToolRecord> t, List<ResourceRecord> r, List<PromptRecord> p) {}

            public List<ToolRecord> listTools() {
                return List.of();
            }

            public List<ToolRecord> listTools(boolean x) {
                return List.of();
            }

            public Optional<ToolRecord> getTool(String id) {
                return Optional.empty();
            }

            public List<ResourceRecord> listResources() {
                return List.of();
            }

            public List<ResourceRecord> listResources(boolean x) {
                return List.of();
            }

            public Optional<ResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            public List<PromptRecord> listPrompts() {
                return List.of();
            }

            public List<PromptRecord> listPrompts(boolean x) {
                return List.of();
            }

            public Optional<PromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            public List<ToolRecord> findToolsByName(String n) {
                return List.of();
            }

            public List<ResourceRecord> findResourcesByUri(String u) {
                return List.of();
            }

            public List<PromptRecord> findPromptsByName(String n) {
                return List.of();
            }
        };
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            public boolean available() {
                return false;
            }

            public TaskBinding create(TaskBinding v) {
                throw new UnsupportedOperationException();
            }

            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            public boolean delete(String id) {
                return false;
            }

            public boolean acquirePollLease(String id, String o, long l, long n) {
                return false;
            }

            public void updateRuntimeHints(String id, Long e, Long p, long n) {}

            public void completePoll(String id, String o, Long next, long n) {}

            public void failPoll(String id, String o, Long next, long n) {}

            public void updateStatusFingerprint(String id, String f, long n) {}
        };
    }
}
