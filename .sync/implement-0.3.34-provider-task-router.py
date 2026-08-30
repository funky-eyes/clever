from pathlib import Path

Path('core/src/main/java/icu/funkye/clever/tasks/ProviderTaskService.java').write_text(r'''package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.routing.GatewayRequest;

/** Provider-specific task protocol implementation behind the provider-neutral TaskBinding router. */
public interface ProviderTaskService {
    String providerType();
    JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception;
    TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception;
}
''')

Path('core/src/main/java/icu/funkye/clever/tasks/TaskRouterService.java').write_text(r'''package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Dispatches MCP task operations to the provider recorded in the durable TaskBinding. */
public final class TaskRouterService {
    private final TaskStore tasks;
    private final Map<String, ProviderTaskService> providers;

    public TaskRouterService(TaskStore tasks, ProviderTaskService... providers) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        LinkedHashMap<String, ProviderTaskService> indexed = new LinkedHashMap<>();
        if (providers != null) {
            for (ProviderTaskService provider : providers) {
                if (provider == null) continue;
                String type = provider.providerType();
                if (type == null || type.isBlank()) throw new IllegalArgumentException("Task provider type is required");
                ProviderTaskService previous = indexed.putIfAbsent(type, provider);
                if (previous != null && previous != provider) {
                    throw new IllegalArgumentException("Duplicate task provider: " + type);
                }
            }
        }
        this.providers = Map.copyOf(indexed);
    }

    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).get(params, request, serverId);
    }

    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).update(params, request, serverId);
    }

    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).cancel(params, request, serverId);
    }

    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return resolve(params).requireAuthorized(params, request, serverId);
    }

    private ProviderTaskService resolve(JsonNode params) throws Exception {
        // Preserve the Tasks-extension capability gate before any durable-handle lookup to avoid existence oracles.
        TaskCapability.require(params);
        JsonNode idNode = params.get("taskId");
        if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()) {
            throw new McpServiceException(-32602, "taskId is required");
        }
        TaskBinding binding = tasks.get(idNode.asText()).orElseThrow(TaskRouterService::notFound);
        ProviderTaskService provider = providers.get(binding.providerType());
        if (provider == null) throw notFound();
        return provider;
    }

    private static McpServiceException notFound() {
        return new McpServiceException(-32602, "Task not found");
    }
}
''')

path = Path('core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java')
text = path.read_text()
text = text.replace('public final class TaskProxyService {', 'public final class TaskProxyService implements ProviderTaskService {', 1)
constructor_anchor = '    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result,\n'
if constructor_anchor not in text: raise SystemExit('TaskProxyService method anchor not found')
text = text.replace(constructor_anchor,
'''    @Override\n    public String providerType() { return TaskBinding.PROVIDER_MCP_GATEWAY; }\n\n''' + constructor_anchor, 1)
# Add @Override only to the server-scoped provider contract methods, not compatibility overloads.
for sig in [
    '    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {'
]:
    if sig not in text: raise SystemExit('TaskProxyService contract method missing: ' + sig)
    text = text.replace(sig, '    @Override\n' + sig, 1)
path.write_text(text)

path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java')
text = path.read_text()
if 'import icu.funkye.clever.tasks.ProviderTaskService;\n' not in text:
    text = text.replace('import icu.funkye.clever.tasks.TaskBinding;\n',
                        'import icu.funkye.clever.tasks.ProviderTaskService;\nimport icu.funkye.clever.tasks.TaskBinding;\n', 1)
text = text.replace('public final class GrpcStreamTaskService {',
                    'public final class GrpcStreamTaskService implements ProviderTaskService {', 1)
start_anchor = '    public JsonNode start(GrpcMcpToolProvider.Binding tool, JsonNode arguments, JsonNode params,\n'
if start_anchor not in text: raise SystemExit('GrpcStreamTaskService start anchor missing')
text = text.replace(start_anchor,
'''    @Override\n    public String providerType() { return TaskBinding.PROVIDER_GRPC; }\n\n''' + start_anchor, 1)
for sig in [
    '    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {',
    '    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {'
]:
    if sig not in text: raise SystemExit('GrpcStreamTaskService contract method missing: ' + sig)
    text = text.replace(sig, '    @Override\n' + sig, 1)
path.write_text(text)

Path('core/src/test/java/icu/funkye/clever/tasks/TaskRouterServiceTest.java').write_text(r'''package icu.funkye.clever.tasks;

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
''')
