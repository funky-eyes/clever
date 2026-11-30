package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryMcpTaskPostProcessingCleanupTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void malformedPostPluginTaskResultCancelsUpstreamAndDeletesUnexposedBinding() throws Exception {
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicInteger cancelCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                String method = request.path("method").asText();
                ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id").deepCopy());
                if ("tools/call".equals(method)) {
                    toolCalls.incrementAndGet();
                    ObjectNode task = response.putObject("result");
                    task.put("resultType", "task");
                    task.put("taskId", "upstream-task-1");
                    task.put("status", "working");
                    task.put("createdAt", "2026-09-22T00:00:00Z");
                    task.put("lastUpdatedAt", "2026-09-22T00:00:01Z");
                    task.put("ttlMs", 60_000);
                    task.put("pollIntervalMs", 1_000);
                } else if ("tasks/cancel".equals(method)) {
                    cancelCalls.incrementAndGet();
                    response.putObject("result").put("resultType", "complete");
                } else {
                    response.putObject("error").put("code", -32601).put("message", "unexpected method");
                }
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();

        try {
            GatewayRecord gateway = gateway(server);
            ToolRecord tool = tool();
            RecordingTaskStore taskStore = new RecordingTaskStore();
            CleverPlugin malformed = new CleverPlugin() {
                @Override
                public String name() {
                    return "malformed-task-meta";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                @Override
                public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
                    ObjectNode result = (ObjectNode) context.result().deepCopy();
                    result.putObject("_meta").put("io.modelcontextprotocol/serverInfo", "not-an-object");
                    return PluginDecision.allow(result);
                }
            };

            try (PluginPipeline pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(malformed)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                RegistryMcpGatewayService service = service(gateway, tool, taskStore, pipeline);
                ObjectNode params = params();
                GatewayRequest request = request(params);

                assertThatThrownBy(() -> service.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("serverInfo");

                assertThat(toolCalls).hasValue(1);
                assertThat(cancelCalls).hasValue(1);
                assertThat(taskStore.deleteCalls).hasValue(1);
                assertThat(taskStore.binding).isNull();
            }
        } finally {
            server.stop(0);
        }
    }

    private static RegistryMcpGatewayService service(
            GatewayRecord gateway, ToolRecord tool, TaskStore taskStore, PluginPipeline pipeline) {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targetPolicy);
        McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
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
                taskStore,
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

    private static ObjectNode params() {
        ObjectNode params = JSON.createObjectNode().put("name", "echo");
        params.putObject("arguments");
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject("io.modelcontextprotocol/tasks");
        return params;
    }

    private static GatewayRequest request(ObjectNode params) throws Exception {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", "client-1");
        envelope.put("method", "tools/call");
        envelope.set("params", params.deepCopy());
        return new GatewayRequest("POST", "/mcp", null, Map.of(), JSON.writeValueAsBytes(envelope), null)
                .withPrincipal(Principal.bootstrap());
    }

    private static ToolRecord tool() {
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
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

    private static final class RecordingTaskStore implements TaskStore {
        private final AtomicInteger deleteCalls = new AtomicInteger();
        private TaskBinding binding;

        @Override
        public TaskBinding create(TaskBinding value) {
            binding = value;
            return value;
        }

        @Override
        public Optional<TaskBinding> get(String id) {
            return binding != null && binding.id().equals(id) ? Optional.of(binding) : Optional.empty();
        }

        @Override
        public boolean delete(String id) {
            if (binding == null || !binding.id().equals(id)) return false;
            binding = null;
            deleteCalls.incrementAndGet();
            return true;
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
