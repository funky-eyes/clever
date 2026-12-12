package icu.funkye.clever.tasks;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskProxyServiceBindingCleanupTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void nonStringResultTypesNeverBindOrDeleteTasks() throws Exception {
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(null, store, null);
        for (JsonNode invalid : List.of(JSON.createObjectNode(), JSON.createArrayNode())) {
            ObjectNode result = JSON.createObjectNode();
            result.set("resultType", invalid);
            assertThat(service.bindToolResultIfTask(null, result, null)).isSameAs(result);
            assertThat(service.bindDirectGatewayToolTask(null, null, result, null, null))
                    .isSameAs(result);
            assertThat(service.discardBoundTaskIfPresent(result)).isFalse();
        }
        assertThat(store.deleteCalls).hasValue(0);
    }

    @Test
    void discardOnlyDeletesRewrittenCleverTaskEnvelope() throws Exception {
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(null, store, null);

        ObjectNode task = JSON.createObjectNode().put("resultType", "task").put("taskId", "clever-1");
        assertThat(service.discardBoundTaskIfPresent(task)).isTrue();
        assertThat(store.deletedId).isEqualTo("clever-1");
        assertThat(store.deleteCalls).hasValue(1);

        ObjectNode complete =
                JSON.createObjectNode().put("resultType", "complete").put("taskId", "must-not-delete");
        assertThat(service.discardBoundTaskIfPresent(complete)).isFalse();
        assertThat(service.discardBoundTaskIfPresent(JSON.createObjectNode().put("resultType", "task")))
                .isFalse();
        assertThat(service.discardBoundTaskIfPresent(
                        JSON.createObjectNode().put("resultType", "task").put("taskId", "")))
                .isFalse();
        assertThat(service.discardBoundTaskIfPresent(null)).isFalse();
        assertThat(store.deleteCalls).hasValue(1);
    }

    @Test
    void bindingPersistsInitialUpstreamTaskVersion() throws Exception {
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(null, store, null);
        ToolRecord tool = new ToolRecord(
                "tool-1",
                "g1",
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L);
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "task");
        result.put("taskId", "upstream-1");
        result.put("status", "working");
        result.put("statusMessage", "working");
        result.put("createdAt", "2026-08-26T00:00:00Z");
        result.put("lastUpdatedAt", "2026-08-26T00:00:01Z");
        result.put("ttlMs", 60_000L);
        result.put("pollIntervalMs", 500L);
        byte[] body =
                """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"_meta":{"io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/tasks":{}}}}}}
                """
                        .getBytes(StandardCharsets.UTF_8);
        GatewayRequest request =
                new GatewayRequest("POST", "/mcp", null, Map.of(), body, null).withPrincipal(Principal.bootstrap());

        JsonNode rewritten = service.bindToolResultIfTask(tool, result, request);

        assertThat(rewritten.path("taskId").asText()).isEqualTo(store.createdBinding.id());
        assertThat(store.createdBinding.upstreamTaskId()).isEqualTo("upstream-1");
        assertThat(store.createdUpstreamUpdatedAt).isEqualTo(Instant.parse("2026-08-26T00:00:01Z"));
    }

    @Test
    void directProxyTaskHandleRequiresMatchingSelectorOwnerModeAndGatewayVersion() throws Exception {
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "dynamic",
                "https://example.test/mcp",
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
                7L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(registry(gateway, null), store, null);
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "task").put("taskId", "upstream-private-1");
        result.put("status", "working");
        String created = Instant.now().toString();
        result.put("createdAt", created).put("lastUpdatedAt", created);
        result.put("ttlMs", 600_000L);
        result.put("pollIntervalMs", 500L);
        ObjectNode callParams = JSON.createObjectNode();
        callParams
                .putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject(TaskCapability.EXTENSION_ID);
        GatewayRequest selected = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("X-Context-Forge-Gateway-Id", List.of("g1")), new byte[0], null)
                .withPrincipal(Principal.bootstrap());

        JsonNode rewritten = service.bindDirectGatewayToolTask(gateway, "dynamic-tool", result, callParams, selected);
        TaskBinding binding = store.createdBinding;
        assertThat(rewritten.path("taskId").asText()).isEqualTo(binding.id()).isNotEqualTo("upstream-private-1");
        assertThat(binding.sourceEntityId()).isNull();
        assertThat(binding.sourceEntityVersion()).isEqualTo(gateway.version());
        assertThat(binding.gatewayId()).isEqualTo(gateway.id());
        assertThat(binding.creatorSubject()).isEqualTo(selected.principal().subject());
        assertThat(binding.sourceName()).isEqualTo("dynamic-tool");
        assertThat(store.createdUpstreamUpdatedAt).isEqualTo(Instant.parse(created));
        ObjectNode taskParams = JSON.createObjectNode().put("taskId", binding.id());
        assertThat(service.requireAuthorized(taskParams, selected, null)).isEqualTo(binding);
        assertThatThrownBy(() -> service.requireAuthorized(
                        taskParams,
                        new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null)
                                .withPrincipal(Principal.bootstrap()),
                        null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThatThrownBy(() -> service.requireAuthorized(
                        taskParams,
                        new GatewayRequest(
                                        "POST",
                                        "/mcp",
                                        null,
                                        Map.of("X-Context-Forge-Gateway-Id", List.of("other")),
                                        new byte[0],
                                        null)
                                .withPrincipal(Principal.bootstrap()),
                        null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThatThrownBy(() ->
                        service.requireAuthorized(taskParams, selected.withPrincipal(Principal.anonymous()), null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");

        GatewayRecord newer = new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                true,
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.addHeaders(),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt() + 1,
                gateway.version() + 1,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        assertThatThrownBy(() -> new TaskProxyService(registry(newer, null), store, null)
                        .requireAuthorized(taskParams, selected, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        GatewayRecord catalog = new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                true,
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.addHeaders(),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt(),
                gateway.version(),
                0,
                0,
                0);
        assertThatThrownBy(() -> new TaskProxyService(registry(catalog, null), store, null)
                        .requireAuthorized(taskParams, selected, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
    }

    @Test
    void directProxyBinderRejectsAbsentDuplicateOrDifferentSelectorsWithoutPersistence() throws Exception {
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "direct",
                "https://example.test/mcp",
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
                7L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(registry(gateway, null), store, null);
        String createdAt = Instant.now().toString();
        ObjectNode upstream = JSON.createObjectNode()
                .put("resultType", "task")
                .put("taskId", "secret-upstream-id")
                .put("status", "working")
                .put("createdAt", createdAt)
                .put("lastUpdatedAt", createdAt)
                .put("ttlMs", 60_000L);
        ObjectNode params = JSON.createObjectNode();
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject(TaskCapability.EXTENSION_ID);

        for (Map<String, List<String>> headers : List.of(
                Map.<String, List<String>>of(),
                Map.of("X-Context-Forge-Gateway-Id", List.of("other")),
                Map.of("X-Context-Forge-Gateway-Id", List.of("g1", "other")),
                Map.of("X-Context-Forge-Gateway-Id", List.of("g1/invalid")))) {
            GatewayRequest selected = new GatewayRequest("POST", "/mcp", null, headers, new byte[0], null)
                    .withPrincipal(Principal.bootstrap());
            assertThatThrownBy(
                            () -> service.bindDirectGatewayToolTask(gateway, "async-tool", upstream, params, selected))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Invalid direct-proxy Task binding context")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
            assertThat(store.createdBinding).isNull();
        }

        GatewayRequest selected = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("X-Context-Forge-Gateway-Id", List.of("g1")), new byte[0], null)
                .withPrincipal(
                        new Principal("read-only", CredentialType.SESSION, Set.of("tools.read"), Set.of(), false));
        assertThatThrownBy(() -> service.bindDirectGatewayToolTask(gateway, "async-tool", upstream, params, selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Invalid direct-proxy Task binding context");
        assertThat(store.createdBinding).isNull();

        GatewayRecord modified = new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                true,
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.addHeaders(),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt() + 1,
                gateway.version() + 1,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        TaskProxyService stale = new TaskProxyService(registry(modified, null), store, null);
        GatewayRequest authorized = selected.withPrincipal(Principal.bootstrap());
        assertThatThrownBy(() -> stale.bindDirectGatewayToolTask(gateway, "async-tool", upstream, params, authorized))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Invalid direct-proxy Task binding context");
        assertThat(store.createdBinding).isNull();
    }

    @Test
    void expiredTaskIsOnlyDeletedAfterCallerAuthorization() throws Exception {
        long expiredAt = System.currentTimeMillis() - 1_000L;
        TaskBinding binding = new TaskBinding(
                "task-1",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                "g1",
                "upstream-1",
                "bootstrap",
                null,
                "tools/call",
                "tool",
                null,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                expiredAt - 60_000L,
                expiredAt,
                expiredAt - 60_000L,
                null,
                null,
                null,
                null,
                null);
        RecordingTaskStore store = new RecordingTaskStore(binding);
        TaskProxyService service = new TaskProxyService(registry(publicGateway(), null), store, null);
        ObjectNode params = JSON.createObjectNode().put("taskId", binding.id());

        GatewayRequest unauthorized = request(Principal.anonymous());
        assertThatThrownBy(() -> service.requireAuthorized(params, unauthorized, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThat(store.deleteCalls).hasValue(0);

        GatewayRequest owner = request(Principal.bootstrap());
        assertThatThrownBy(() -> service.requireAuthorized(params, owner, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task has expired");
        assertThat(store.deleteCalls).hasValue(1);
        assertThat(store.deletedId).isEqualTo(binding.id());
    }

    @Test
    void currentParentGatewayScopeCannotBeBypassedByPermissiveTaskBindingOrToolRow() throws Exception {
        GatewayRecord privateGateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://example.test/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "gateway-owner",
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
        ToolRecord publicTool = new ToolRecord(
                "tool-1",
                "g1",
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                1);
        TaskBinding binding = new TaskBinding(
                "task-parent",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                "g1",
                "upstream-parent",
                "other-user",
                null,
                "tools/call",
                "tool",
                publicTool.id(),
                publicTool.version(),
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                1L,
                null,
                1L,
                null,
                null,
                null,
                null,
                null);
        RecordingTaskStore store = new RecordingTaskStore(binding);
        TaskProxyService service = new TaskProxyService(registry(privateGateway, publicTool), store, null);
        Principal nonOwner =
                new Principal("other-user", CredentialType.SESSION, Set.of("*"), Set.of("some-team"), false);

        assertThatThrownBy(() -> service.requireAuthorized(
                        JSON.createObjectNode().put("taskId", binding.id()), request(nonOwner), null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThat(store.deleteCalls).hasValue(0);
    }

    @Test
    void oldPublicTaskRechecksCallerGrantAndCurrentToolOwnership() throws Exception {
        GatewayRecord gateway = publicGateway();
        TaskBinding binding = new TaskBinding(
                "task-policy-change",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                gateway.id(),
                "upstream-private-task",
                "task-owner",
                null,
                "tools/call",
                "tool",
                "tool-1",
                1L,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                null,
                1L,
                null,
                1L,
                null,
                null,
                null,
                null,
                null);
        var params = JSON.createObjectNode().put("taskId", binding.id());
        var formerPermission =
                new Principal("task-owner", CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        var noPermission = new Principal("task-owner", CredentialType.SESSION, Set.of("tools.read"), Set.of(), false);
        var store = new RecordingTaskStore(binding);
        var publicService = new TaskProxyService(
                registry(gateway, taskTool(gateway.id(), true, Visibility.PUBLIC, null)), store, null);
        assertThat(publicService.requireAuthorized(params, request(formerPermission), null))
                .isEqualTo(binding);
        assertThatThrownBy(() -> publicService.requireAuthorized(params, request(noPermission), null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        for (ToolRecord current : List.of(
                taskTool(gateway.id(), false, Visibility.PUBLIC, null),
                taskTool(gateway.id(), true, Visibility.PRIVATE, "different-owner"))) {
            var changedService = new TaskProxyService(registry(gateway, current), store, null);
            assertThatThrownBy(() -> changedService.requireAuthorized(params, request(formerPermission), null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");
        }
        assertThat(store.deleteCalls).hasValue(0);
    }

    private static ToolRecord taskTool(String gatewayId, boolean enabled, Visibility visibility, String ownerId) {
        return new ToolRecord(
                "tool-1",
                gatewayId,
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                enabled,
                visibility,
                null,
                ownerId,
                1,
                1,
                1);
    }

    @Test
    void serverScopedTaskRechecksCurrentWorkloadServerAllowlist() throws Exception {
        GatewayRecord gateway = publicGateway();
        ToolRecord tool = new ToolRecord(
                "tool-1",
                gateway.id(),
                "tool",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                1);
        ServerRecord server = new ServerRecord(
                "server-1",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(tool.id()),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                1L);
        TaskBinding binding = new TaskBinding(
                "task-workload",
                TaskBinding.PROVIDER_MCP_GATEWAY,
                gateway.id(),
                "upstream-workload",
                "alice",
                "workload-a",
                "tools/call",
                "tool",
                tool.id(),
                tool.version(),
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                server.id(),
                1L,
                null,
                1L,
                null,
                null,
                null,
                null,
                null);
        RecordingTaskStore store = new RecordingTaskStore(binding);
        TaskProxyService service = new TaskProxyService(registry(gateway, tool), store, null, serverStore(server));
        Principal revoked = new Principal(
                "alice",
                CredentialType.SESSION,
                Set.of("*"),
                Map.of(),
                null,
                true,
                null,
                new WorkloadIdentity("workload-a", WorkloadKind.AGENT, "agent", Set.of()));

        var allowed = new Principal(
                "alice",
                CredentialType.SESSION,
                Set.of("*"),
                Map.of(),
                null,
                true,
                null,
                new WorkloadIdentity("workload-a", WorkloadKind.AGENT, "agent", Set.of(server.id())));
        var params = JSON.createObjectNode().put("taskId", binding.id());
        assertThat(service.requireAuthorized(params, request(allowed), server.id()))
                .isEqualTo(binding);
        assertThatThrownBy(() -> service.requireAuthorized(params, request(revoked), server.id()))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        var disabled = new ServerRecord(
                server.id(),
                server.name(),
                null,
                null,
                List.of(),
                false,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(tool.id()),
                Set.of(),
                Set.of(),
                1L,
                1L,
                1L);
        var disabledService = new TaskProxyService(registry(gateway, tool), store, null, serverStore(disabled));
        assertThatThrownBy(() -> disabledService.requireAuthorized(params, request(allowed), server.id()))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThat(store.deleteCalls).hasValue(0);
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
    }

    @Test
    void explicitTaskGetRejectsSnapshotKnownToBeOlderThanPersistedState() {
        assertThatThrownBy(() -> TaskProxyService.requireExplicitObservationNotStale(true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("stale task snapshot");
        assertThatCode(() -> TaskProxyService.requireExplicitObservationNotStale(false))
                .doesNotThrowAnyException();
    }

    @Test
    void taskOperationMetricsAttributeUpstreamProtocolErrorsByStage() {
        McpServiceException malformedUpstream = new McpServiceException(-32603, "malformed upstream task");

        assertThat(TaskProxyService.taskOutcome(malformedUpstream, true)).isEqualTo("upstream_error");
        assertThat(TaskProxyService.taskOutcome(malformedUpstream, false)).isEqualTo("internal_error");
        assertThat(TaskProxyService.taskOutcome(new McpServiceException(-32602, "Task not found"), true))
                .isEqualTo("client_error");
        assertThat(TaskProxyService.taskOutcome(new McpServiceException(-32001, "upstream unavailable"), false))
                .isEqualTo("upstream_error");
    }

    @Test
    void missingTaskCapabilityIsRecordedAsClientError() {
        RecordingTaskStore store = new RecordingTaskStore();
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        TaskProxyService service = new TaskProxyService(null, store, null, null, metrics);

        assertThatThrownBy(() -> service.get(JSON.createObjectNode(), null))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32021));

        assertThat(metrics.prometheus())
                .contains("clever_task_operations_total{operation=\"get\",outcome=\"client_error\"} 1");
    }

    private static GatewayRecord publicGateway() {
        return new GatewayRecord(
                "g1",
                "gateway",
                "http://example.test/mcp",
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
                0,
                0,
                0,
                0);
    }

    private static RegistryStore registry(GatewayRecord gateway, ToolRecord tool) {
        return (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGateway" -> gateway.id().equals(args[0]) ? Optional.of(gateway) : Optional.empty();
                    case "getGatewayPreviewMetadata" ->
                        gateway.id().equals(args[0])
                                ? Optional.of(GatewayPreviewMetadata.from(gateway))
                                : Optional.empty();
                    case "getTool" -> tool != null && tool.id().equals(args[0]) ? Optional.of(tool) : Optional.empty();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ServerStore serverStore(ServerRecord server) {
        return (ServerStore) Proxy.newProxyInstance(
                ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        return server.id().equals(args[0]) ? Optional.of(server) : Optional.empty();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class RecordingTaskStore implements TaskStore {
        private final AtomicInteger deleteCalls = new AtomicInteger();
        private final TaskBinding binding;
        private String deletedId;
        private TaskBinding createdBinding;
        private Instant createdUpstreamUpdatedAt;

        private RecordingTaskStore() {
            this(null);
        }

        private RecordingTaskStore(TaskBinding binding) {
            this.binding = binding;
        }

        @Override
        public TaskBinding create(TaskBinding binding) {
            createdBinding = binding;
            return binding;
        }

        @Override
        public TaskBinding create(TaskBinding binding, Instant upstreamUpdatedAt) {
            createdBinding = binding;
            createdUpstreamUpdatedAt = upstreamUpdatedAt;
            return binding;
        }

        @Override
        public Optional<TaskBinding> get(String id) {
            if (binding != null && binding.id().equals(id)) return Optional.of(binding);
            return createdBinding != null && createdBinding.id().equals(id)
                    ? Optional.of(createdBinding)
                    : Optional.empty();
        }

        @Override
        public boolean delete(String id) {
            deleteCalls.incrementAndGet();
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
