package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryModelHeaderTransformIntegrationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void policyTransformRebuildsDeclaredHeadersAndPreservesUnknownIntermediaryHeaders() throws Exception {
        AtomicReference<String> tenantHeader = new AtomicReference<>();
        AtomicReference<String> enabledHeader = new AtomicReference<>();
        AtomicReference<List<String>> unknownHeader = new AtomicReference<>();
        AtomicReference<JsonNode> receivedBody = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            tenantHeader.set(exchange.getRequestHeaders().getFirst("Mcp-Param-Tenant"));
            enabledHeader.set(exchange.getRequestHeaders().getFirst("Mcp-Param-Enabled"));
            unknownHeader.set(exchange.getRequestHeaders().get("Mcp-Param-Future-Extension"));
            receivedBody.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
        });
        try {
            GatewayRecord gateway = gateway(server);
            ToolRecord tool = tool();
            AtomicInteger pluginCalls = new AtomicInteger();
            CleverPlugin transform = transformPlugin(pluginCalls);
            try (PluginPipeline pipeline = pipeline(transform)) {
                RegistryMcpGatewayService service = service(gateway, tool, pipeline);
                ObjectNode params = params("client-tenant", true);
                GatewayRequest request = request(Map.of(
                        "mcp-param-tenant", List.of("client-tenant"),
                        "mcp-param-enabled", List.of("true"),
                        "mcp-param-future-extension", List.of("opaque", "values")));

                JsonNode result = service.callTool("echo", params, request);

                assertThat(result.path("resultType").asText()).isEqualTo("complete");
                assertThat(pluginCalls.get()).isEqualTo(1);
                assertThat(tenantHeader.get()).isEqualTo("policy-tenant");
                assertThat(enabledHeader.get()).isNull();
                assertThat(unknownHeader.get()).containsExactly("opaque", "values");
                JsonNode arguments = receivedBody.get().path("params").path("arguments");
                assertThat(arguments.path("tenant").asText()).isEqualTo("policy-tenant");
                assertThat(arguments.has("enabled")).isFalse();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sharedToolServiceRejectsExplicitNonObjectArgumentsWithoutUpstreamCall() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            upstreamCalls.incrementAndGet();
            received.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
        });
        try {
            ObjectNode schema = JSON.createObjectNode().put("type", "object");
            RegistryMcpGatewayService service =
                    service(gateway(server), toolWithSchema(schema), PluginPipeline.disabled());
            ObjectNode params = JSON.createObjectNode().put("name", "echo");
            for (JsonNode invalid : List.of(
                    JSON.createArrayNode(), JSON.getNodeFactory().textNode("not-an-object"),
                    JSON.getNodeFactory().numberNode(7), JSON.nullNode())) {
                params.set("arguments", invalid);
                assertThatThrownBy(() -> service.callTool("echo", params, request(Map.of())))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                        .hasMessageContaining("tools/call arguments must be an object");
                assertThat(upstreamCalls.get()).isZero();
            }
            assertThatThrownBy(() ->
                            service.callTool("echo", JSON.getNodeFactory().textNode("not-params"), request(Map.of())))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                    .hasMessageContaining("tools/call params must be an object");
            assertThat(upstreamCalls.get()).isZero();

            // Omitting the optional arguments member is valid MCP: forward an empty object.
            params.remove("arguments");
            JsonNode result = service.callTool("echo", params, request(Map.of()));
            assertThat(result.path("resultType").asText()).isEqualTo("complete");
            assertThat(upstreamCalls.get()).isEqualTo(1);
            assertThat(received.get().path("params").path("arguments").isObject())
                    .isTrue();
            assertThat(received.get().path("params").path("arguments").isEmpty())
                    .isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inconsistentClientHeaderIsRejectedBeforePolicyAndBeforeUpstream() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer server = server(exchange -> upstreamCalls.incrementAndGet());
        try {
            GatewayRecord gateway = gateway(server);
            ToolRecord tool = tool();
            AtomicInteger pluginCalls = new AtomicInteger();
            CleverPlugin transform = transformPlugin(pluginCalls);
            try (PluginPipeline pipeline = pipeline(transform)) {
                RegistryMcpGatewayService service = service(gateway, tool, pipeline);
                ObjectNode params = params("client-tenant", true);
                GatewayRequest request = request(Map.of(
                        "mcp-param-tenant", List.of("forged-tenant"),
                        "mcp-param-enabled", List.of("true")));

                assertThatThrownBy(() -> service.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32020));
                assertThat(pluginCalls.get()).isZero();
                assertThat(upstreamCalls.get()).isZero();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void federatedInputSchemaRejectsInvalidValuesBeforeHttpAndAcceptsValidInput() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            upstreamCalls.incrementAndGet();
            received.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
        });
        try {
            ObjectNode schema = JSON.createObjectNode().put("type", "object");
            schema.putArray("required").add("count");
            schema.putObject("properties")
                    .putObject("count")
                    .put("type", "integer")
                    .put("minimum", 1);
            RegistryMcpGatewayService service =
                    service(gateway(server), toolWithSchema(schema), PluginPipeline.disabled());
            ObjectNode params = JSON.createObjectNode().put("name", "echo");
            for (JsonNode arguments : List.of(
                    JSON.createObjectNode(),
                    JSON.createObjectNode().put("count", "not-an-integer"),
                    JSON.createObjectNode().put("count", 0))) {
                params.set("arguments", arguments);
                assertThatThrownBy(() -> service.callTool("echo", params, request(Map.of())))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                        .hasMessageContaining("Federated tool arguments do not satisfy inputSchema");
                assertThat(upstreamCalls.get()).isZero();
            }
            params.set("arguments", JSON.createObjectNode().put("count", 2));
            JsonNode result = service.callTool("echo", params, request(Map.of()));
            assertThat(result.path("resultType").asText()).isEqualTo("complete");
            assertThat(upstreamCalls.get()).isEqualTo(1);
            assertThat(received.get()
                            .path("params")
                            .path("arguments")
                            .path("count")
                            .asInt())
                    .isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pluginCannotTurnFederatedArgumentsInvalidBeforeNetworkDispatch() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer server = server(exchange -> upstreamCalls.incrementAndGet());
        try {
            ObjectNode schema = JSON.createObjectNode().put("type", "object");
            schema.putArray("required").add("count");
            schema.putObject("properties").putObject("count").put("type", "integer");
            CleverPlugin transformer = new CleverPlugin() {
                @Override
                public String name() {
                    return "invalid-federated-transform";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    ObjectNode invalid = (ObjectNode) context.arguments().deepCopy();
                    invalid.put("count", "plugin-introduced-bad-value");
                    return PluginDecision.allow(invalid);
                }
            };
            try (PluginPipeline pipeline = pipeline(transformer)) {
                RegistryMcpGatewayService service = service(gateway(server), toolWithSchema(schema), pipeline);
                ObjectNode params = JSON.createObjectNode().put("name", "echo");
                params.set("arguments", JSON.createObjectNode().put("count", 3));

                assertThatThrownBy(() -> service.callTool("echo", params, request(Map.of())))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                        .hasMessageContaining("Federated tool arguments do not satisfy inputSchema");
                assertThat(upstreamCalls.get()).isZero();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unsupportedFederatedSchemaCannotTriggerExternalReferenceOrUpstreamCall() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer server = server(exchange -> upstreamCalls.incrementAndGet());
        try {
            ObjectNode externalRef = JSON.createObjectNode().put("type", "object");
            externalRef
                    .putObject("properties")
                    .putObject("count")
                    .put("$ref", "https://example.invalid/not-a-local-schema.json");
            ObjectNode unsupportedAssertion = JSON.createObjectNode().put("type", "object");
            unsupportedAssertion
                    .putObject("patternProperties")
                    .putObject("^count$")
                    .put("type", "integer");
            for (ObjectNode schema : List.of(externalRef, unsupportedAssertion)) {
                RegistryMcpGatewayService service =
                        service(gateway(server), toolWithSchema(schema), PluginPipeline.disabled());
                ObjectNode params = JSON.createObjectNode().put("name", "echo");
                params.set("arguments", JSON.createObjectNode().put("count", 2));
                assertThatThrownBy(() -> service.callTool("echo", params, request(Map.of())))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                        .hasMessageContaining("Federated tool arguments do not satisfy inputSchema");
                assertThat(upstreamCalls.get()).isZero();
            }
        } finally {
            server.stop(0);
        }
    }

    private static RegistryMcpGatewayService service(GatewayRecord gateway, ToolRecord tool, PluginPipeline pipeline) {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targetPolicy);
        McpUpstreamClient upstream = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                targetPolicy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
        return new RegistryMcpGatewayService(
                new SingleToolRegistry(gateway, tool),
                upstream,
                new UnavailableTaskStore(),
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                pipeline);
    }

    private static PluginPipeline pipeline(CleverPlugin plugin) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)));
    }

    private static CleverPlugin transformPlugin(AtomicInteger calls) {
        return new CleverPlugin() {
            @Override
            public String name() {
                return "model-header-transform";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                calls.incrementAndGet();
                ObjectNode transformed = (ObjectNode) context.arguments().deepCopy();
                transformed.put("tenant", "policy-tenant");
                transformed.remove("enabled");
                return PluginDecision.allow(transformed);
            }
        };
    }

    private static ToolRecord tool() {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("tenant").put("type", "string").put("x-mcp-header", "Tenant");
        properties.putObject("enabled").put("type", "boolean").put("x-mcp-header", "Enabled");
        return toolWithSchema(schema);
    }

    private static ToolRecord toolWithSchema(JsonNode schema) {
        return new ToolRecord(
                "t1", "g1", "echo", null, schema, null, null, null, true, Visibility.PUBLIC, null, null, 1, 1, 1);
    }

    private static GatewayRecord gateway(HttpServer server) {
        return new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
    }

    private static ObjectNode params(String tenant, boolean enabled) {
        ObjectNode params = JSON.createObjectNode().put("name", "echo");
        params.putObject("arguments").put("tenant", tenant).put("enabled", enabled);
        return params;
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", null, headers, new byte[0], null);
    }

    private static HttpServer server(ExchangeObserver observer) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                observer.observe(exchange);
                byte[] response =
                        "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"content\":[]}}"
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    @FunctionalInterface
    private interface ExchangeObserver {
        void observe(com.sun.net.httpserver.HttpExchange exchange) throws java.io.IOException;
    }

    private record SingleToolRegistry(GatewayRecord gateway, ToolRecord tool) implements RegistryStore {
        @Override
        public List<GatewayRecord> listGateways() {
            return List.of(gateway);
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return gateway.id().equals(id) ? Optional.of(gateway) : Optional.empty();
        }

        @Override
        public GatewayRecord createGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteGateway(String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ToolRecord> listTools() {
            return List.of(tool);
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return List.of(tool);
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return tool.name().equals(name) ? List.of(tool) : List.of();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }

    private static final class UnavailableTaskStore implements TaskStore {
        @Override
        public boolean available() {
            return false;
        }

        @Override
        public TaskBinding create(TaskBinding binding) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<TaskBinding> get(String id) {
            return Optional.empty();
        }

        @Override
        public boolean delete(String id) {
            return false;
        }

        @Override
        public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
            return false;
        }

        @Override
        public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

        @Override
        public void completePoll(String id, String owner, Long nextPollAt, long now) {}

        @Override
        public void failPoll(String id, String owner, Long nextPollAt, long now) {}

        @Override
        public void updateStatusFingerprint(String id, String fingerprint, long now) {}
    }
}
