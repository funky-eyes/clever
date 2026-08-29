package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TaskRouterServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void routesByDurableProviderTypeWithoutExposingProviderAbsence() throws Exception {
        MemoryTaskStore store = new MemoryTaskStore();
        store.create(binding("mcp-1", TaskBinding.PROVIDER_MCP_GATEWAY));
        store.create(binding("grpc-1", TaskBinding.PROVIDER_GRPC));
        RecordingProvider mcp = new RecordingProvider(TaskBinding.PROVIDER_MCP_GATEWAY);
        RecordingProvider grpc = new RecordingProvider(TaskBinding.PROVIDER_GRPC);
        TaskRouterService router = new TaskRouterService(store, mcp, grpc);

        assertThat(router.get(params("mcp-1"), request(), null).path("provider").asText()).isEqualTo("mcp_gateway");
        assertThat(router.get(params("grpc-1"), request(), null).path("provider").asText()).isEqualTo("grpc");
        assertThat(mcp.gets).isEqualTo(1);
        assertThat(grpc.gets).isEqualTo(1);

        TaskRouterService mcpOnly = new TaskRouterService(store, mcp);
        assertThatThrownBy(() -> mcpOnly.get(params("grpc-1"), request(), null))
                .isInstanceOf(McpServiceException.class).hasMessage("Task not found");
    }

    @Test
    void requiresTasksCapabilityBeforeLookingUpDurableHandle() {
        MemoryTaskStore store = new MemoryTaskStore();
        TaskRouterService router = new TaskRouterService(store, new RecordingProvider(TaskBinding.PROVIDER_MCP_GATEWAY));
        JsonNode params = JSON.createObjectNode().put("taskId", "missing");
        assertThatThrownBy(() -> router.get(params, request(), null))
                .isInstanceOf(McpServiceException.class)
                .extracting(error -> ((McpServiceException) error).code())
                .isEqualTo(TaskCapability.MISSING_REQUIRED_CLIENT_CAPABILITY);
        assertThat(store.gets).isZero();
    }

    private static JsonNode params(String id) {
        var root = JSON.createObjectNode();
        root.put("taskId", id);
        root.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        return root;
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
    }

    private static TaskBinding binding(String id, String provider) {
        return new TaskBinding(id, provider, "provider-1", "provider-task-1", "user-1", "tools/call", "demo",
                null, provider.equals(TaskBinding.PROVIDER_GRPC) ? "grpc.invoke" : "tools.execute",
                Visibility.PUBLIC, null, null, null, 1L, null, 1L, null, null, null, null, null);
    }

    private static final class RecordingProvider implements ProviderTaskService {
        private final String type;
        private int gets;
        private RecordingProvider(String type) { this.type = type; }
        @Override public String providerType() { return type; }
        @Override public JsonNode get(JsonNode params, GatewayRequest request, String serverId) {
            gets++;
            return JSON.createObjectNode().put("provider", type);
        }
        @Override public JsonNode update(JsonNode params, GatewayRequest request, String serverId) { return get(params, request, serverId); }
        @Override public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) { return get(params, request, serverId); }
        @Override public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class MemoryTaskStore implements TaskStore {
        private final Map<String, TaskBinding> values = new LinkedHashMap<>();
        private int gets;
        @Override public TaskBinding create(TaskBinding binding) { values.put(binding.id(), binding); return binding; }
        @Override public Optional<TaskBinding> get(String id) { gets++; return Optional.ofNullable(values.get(id)); }
        @Override public boolean delete(String id) { return values.remove(id) != null; }
        @Override public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) { return false; }
        @Override public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) { }
        @Override public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) { }
        @Override public void failPoll(String id, String owner, Long nextPollAt, long now) { }
        @Override public void updateStatusFingerprint(String id, String fingerprint, long now) { }
    }
}
