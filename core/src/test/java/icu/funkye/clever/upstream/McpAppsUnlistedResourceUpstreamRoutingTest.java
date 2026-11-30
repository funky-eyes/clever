package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class McpAppsUnlistedResourceUpstreamRoutingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String URI = "ui://weather/dashboard";

    @Test
    void appReadRoutesUnlistedLinkedResourceToOwningGateway() throws Exception {
        AtomicReference<String> observedMethod = new AtomicReference<>();
        AtomicReference<String> observedUri = new AtomicReference<>();
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                observedMethod.set(request.path("method").asText());
                observedUri.set(request.path("params").path("uri").asText());
                ObjectNode response = JSON.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.set("id", request.get("id").deepCopy());
                ObjectNode result = response.putObject("result");
                result.put("resultType", "complete");
                result.put("ttlMs", 0);
                result.put("cacheScope", "private");
                ObjectNode content = result.putArray("contents").addObject();
                content.put("uri", URI);
                content.put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
                content.put("text", "<html>weather</html>");
                byte[] bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        httpServer.start();
        try {
            GatewayRecord gateway = gateway(httpServer);
            ToolRecord linkedTool = linkedTool(gateway.id());
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new FixedRegistry(gateway, linkedTool),
                    clientForLoopback(),
                    disabledTasks(),
                    null,
                    server(linkedTool.id()),
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    PluginPipeline.disabled());
            GatewayRequest request = new GatewayRequest(
                            "POST",
                            "/appbridge/sessions/bridge-1/rpc",
                            null,
                            Map.of(),
                            new byte[0],
                            new InetSocketAddress("127.0.0.1", 1234))
                    .withPrincipal(Principal.bootstrap());
            ObjectNode params = JSON.createObjectNode().put("uri", URI);

            JsonNode result = service.readAppResource(URI, params, request);

            assertThat(observedMethod).hasValue("resources/read");
            assertThat(observedUri).hasValue(URI);
            assertThat(result.path("contents")).hasSize(1);
            assertThat(result.path("contents").get(0).path("uri").asText()).isEqualTo(URI);
            assertThat(result.path("contents").get(0).path("text").asText()).isEqualTo("<html>weather</html>");
        } finally {
            httpServer.stop(0);
        }
    }

    private static McpUpstreamClient clientForLoopback() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
    }

    private static GatewayRecord gateway(HttpServer server) {
        return new GatewayRecord(
                "gateway-1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Map.of(),
                List.of(),
                1,
                1,
                1,
                1,
                0,
                0);
    }

    private static ToolRecord linkedTool(String gatewayId) {
        ObjectNode meta = JSON.createObjectNode();
        meta.putObject("ui").put("resourceUri", URI);
        return new ToolRecord(
                "tool-1",
                gatewayId,
                "weather",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                1,
                1,
                1);
    }

    private static ServerRecord server(String toolId) {
        return new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Set.of(toolId),
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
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
        };
    }

    private static final class FixedRegistry implements RegistryStore {
        private final GatewayRecord gateway;
        private final ToolRecord tool;

        private FixedRegistry(GatewayRecord gateway, ToolRecord tool) {
            this.gateway = gateway;
            this.tool = tool;
        }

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
            return false;
        }

        @Override
        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}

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
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return List.of();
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
}
