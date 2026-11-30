package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskProxyService;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TaskCleanupUpstreamCancelTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void rejectedBoundTaskIsCancelledUpstreamBeforeLocalBindingIsDropped() throws Exception {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> taskId = new AtomicReference<>();
        AtomicReference<String> mcpName = new AtomicReference<>();
        AtomicReference<JsonNode> clientCapabilities = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                mcpName.set(exchange.getRequestHeaders().getFirst("Mcp-Name"));
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                method.set(request.path("method").asText());
                taskId.set(request.path("params").path("taskId").asText());
                clientCapabilities.set(request.path("params")
                        .path("_meta")
                        .path("io.modelcontextprotocol/clientCapabilities")
                        .deepCopy());

                ObjectNode response = JSON.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.set("id", request.path("id").deepCopy());
                response.putObject("result").put("resultType", "complete");
                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient upstream = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, policy, oauth);

            GatewayRecord gateway = new GatewayRecord(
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
                    1L,
                    1L,
                    1L,
                    0,
                    0,
                    0);
            RegistryStore registry = registry(gateway);

            long now = System.currentTimeMillis();
            TaskBinding binding = new TaskBinding(
                    "clever-1",
                    "g1",
                    "upstream-1",
                    null,
                    "tools/call",
                    "helper",
                    "tool-1",
                    "tools.execute",
                    Visibility.PUBLIC,
                    null,
                    null,
                    null,
                    now,
                    null,
                    now,
                    null,
                    null,
                    "A:seed",
                    null,
                    null);
            RecordingTaskStore tasks = new RecordingTaskStore(binding);
            TaskProxyService service = new TaskProxyService(registry, tasks, upstream);

            ObjectNode requestBody = JSON.createObjectNode();
            requestBody.put("jsonrpc", "2.0");
            requestBody.put("id", "client-1");
            requestBody.put("method", "tools/call");
            ObjectNode params = requestBody.putObject("params");
            params.put("name", "helper");
            params.putObject("arguments");
            ObjectNode meta = params.putObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
            meta.putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions")
                    .putObject("io.modelcontextprotocol/tasks");
            GatewayRequest incoming = new GatewayRequest(
                    "POST", "/mcp", null, Map.of(), requestBody.toString().getBytes(StandardCharsets.UTF_8), null);

            ObjectNode rejected =
                    JSON.createObjectNode().put("resultType", "task").put("taskId", "clever-1");

            assertThat(service.discardBoundTaskIfPresent(rejected, incoming)).isTrue();
            assertThat(method.get()).isEqualTo("tasks/cancel");
            assertThat(taskId.get()).isEqualTo("upstream-1");
            assertThat(mcpName.get()).isEqualTo("upstream-1");
            assertThat(clientCapabilities.get().path("extensions").has("io.modelcontextprotocol/tasks"))
                    .isTrue();
            assertThat(tasks.deletedId).isEqualTo("clever-1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void clientCancelKeepsBindingUntilUpstreamReportsTerminalState() throws Exception {
        AtomicReference<String> cancelTaskId = new AtomicReference<>();
        AtomicReference<String> cancelMcpName = new AtomicReference<>();
        AtomicReference<String> getTaskId = new AtomicReference<>();

        long createdAt = System.currentTimeMillis();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                String taskId = request.path("params").path("taskId").asText();

                ObjectNode response = JSON.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.set("id", request.path("id").deepCopy());
                ObjectNode result = response.putObject("result");
                result.put("resultType", "complete");
                if ("tasks/cancel".equals(method)) {
                    cancelTaskId.set(taskId);
                    cancelMcpName.set(exchange.getRequestHeaders().getFirst("Mcp-Name"));
                } else if ("tasks/get".equals(method)) {
                    getTaskId.set(taskId);
                    result.put("taskId", "upstream-1");
                    result.put("status", "cancelled");
                    result.put("createdAt", Instant.ofEpochMilli(createdAt).toString());
                    result.put(
                            "lastUpdatedAt",
                            Instant.ofEpochMilli(createdAt + 1L).toString());
                    result.putNull("ttlMs");
                }

                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient upstream = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, policy, oauth);

            GatewayRecord gateway = new GatewayRecord(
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
                    1L,
                    1L,
                    1L,
                    0,
                    0,
                    0);
            RegistryStore registry = registry(gateway);
            TaskBinding binding = new TaskBinding(
                    "clever-1",
                    TaskBinding.PROVIDER_MCP_GATEWAY,
                    "g1",
                    "upstream-1",
                    null,
                    null,
                    "tools/call",
                    "helper",
                    null,
                    null,
                    "tools.execute",
                    Visibility.PUBLIC,
                    null,
                    null,
                    null,
                    createdAt,
                    null,
                    createdAt,
                    null,
                    null,
                    "A:seed",
                    null,
                    null);
            RecordingTaskStore tasks = new RecordingTaskStore(binding);
            TaskProxyService service = new TaskProxyService(registry, tasks, upstream);

            ObjectNode taskParams = JSON.createObjectNode().put("taskId", "clever-1");
            taskParams
                    .putObject("_meta")
                    .putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions")
                    .putObject("io.modelcontextprotocol/tasks");
            GatewayRequest incoming = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null)
                    .withPrincipal(Principal.bootstrap());

            JsonNode cancelAck = service.cancel(taskParams, incoming);
            assertThat(cancelAck.path("resultType").asText()).isEqualTo("complete");
            assertThat(cancelTaskId.get()).isEqualTo("upstream-1");
            assertThat(cancelMcpName.get()).isEqualTo("upstream-1");
            assertThat(tasks.deletedId).isNull();
            assertThat(tasks.get("clever-1")).isPresent();

            JsonNode terminal = service.get(taskParams, incoming);
            assertThat(getTaskId.get()).isEqualTo("upstream-1");
            assertThat(terminal.path("taskId").asText()).isEqualTo("clever-1");
            assertThat(terminal.path("status").asText()).isEqualTo("cancelled");
            assertThat(tasks.deletedId).isNull();
        } finally {
            server.stop(0);
        }
    }

    private static RegistryStore registry(GatewayRecord gateway) {
        return (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(), new Class<?>[] {RegistryStore.class}, (proxy, method, args) -> {
                    if ("getGateway".equals(method.getName())) return Optional.of(gateway);
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class RecordingTaskStore implements TaskStore {
        private final TaskBinding binding;
        private String deletedId;

        private RecordingTaskStore(TaskBinding binding) {
            this.binding = binding;
        }

        @Override
        public TaskBinding create(TaskBinding value) {
            return value;
        }

        @Override
        public Optional<TaskBinding> get(String id) {
            return binding.id().equals(id) ? Optional.of(binding) : Optional.empty();
        }

        @Override
        public boolean delete(String id) {
            deletedId = id;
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
