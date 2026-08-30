from pathlib import Path

Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java').write_text(r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Maps one bounded gRPC server stream onto Clever-owned MCP Task semantics. */
public final class GrpcStreamTaskService {
    static final int MAX_STREAM_MESSAGES = 256;
    static final int MAX_RESULT_JSON_BYTES = 16 * 1024 * 1024;
    static final long POLL_INTERVAL_MS = 250L;
    private static final long DEFAULT_RPC_TIMEOUT_MS = 30_000L;
    private static final long RESULT_TTL_MS = 15 * 60_000L;
    private static final long WORKER_GRACE_MS = 5_000L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TaskStore tasks;
    private final GrpcStreamTaskStateStore states;
    private final GrpcServiceStore services;
    private final ServerStore servers;
    private final GrpcServerStreamingInvoker invoker;
    private final ConcurrentHashMap<String, GrpcServerStreamingInvoker.StreamCall> activeCalls = new ConcurrentHashMap<>();

    public GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                                 ServerStore servers, GrpcServerStreamingInvoker invoker) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.states = Objects.requireNonNull(states, "states");
        this.services = Objects.requireNonNull(services, "services");
        this.servers = servers;
        this.invoker = Objects.requireNonNull(invoker, "invoker");
    }

    public JsonNode start(GrpcMcpToolProvider.Binding tool, JsonNode arguments, JsonNode params,
                          GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        if (!tasks.available() || !states.available()) {
            throw new McpServiceException(-32603,
                    "gRPC stream tasks require CLEVER_ENCRYPTION_KEY-backed task persistence");
        }
        if (tool.method().clientStreaming() || !tool.method().serverStreaming()) {
            throw new McpServiceException(-32602, "gRPC Tool is not server-streaming");
        }
        GrpcServiceRecord current = services.get(tool.service().id())
                .orElseThrow(() -> new McpServiceException(-32602, "gRPC Tool is no longer available"));
        if (!current.enabled() || current.version() != tool.service().version()
                || !PermissionPolicy.can(request.principal(), "grpc.invoke",
                current.visibility(), current.teamId(), current.ownerId())) {
            throw new McpServiceException(-32602, "gRPC Tool is no longer available");
        }
        requireServerAssociation(request.principal(), serverId, current.id());

        long now = System.currentTimeMillis();
        long rpcTimeout = current.timeoutMs() == null ? DEFAULT_RPC_TIMEOUT_MS : current.timeoutMs();
        long expiresAt = saturatingAdd(now, Math.max(RESULT_TTL_MS, saturatingAdd(rpcTimeout, 60_000L)));
        long leaseUntil = saturatingAdd(now, saturatingAdd(rpcTimeout, WORKER_GRACE_MS));
        String taskId = UUID.randomUUID().toString();
        String workerOwner = UUID.randomUUID().toString();
        Principal principal = request.principal();
        TaskBinding binding = new TaskBinding(taskId, TaskBinding.PROVIDER_GRPC, current.id(), taskId,
                principal.subject(), "tools/call", tool.toolName(), current.id(), "grpc.invoke",
                current.visibility(), current.teamId(), current.ownerId(), serverId, now, expiresAt, now,
                POLL_INTERVAL_MS, saturatingAdd(now, POLL_INTERVAL_MS), null, null, null);
        tasks.create(binding);
        try {
            states.createWorking(taskId, now);
        } catch (Exception failure) {
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!states.acquireWorker(taskId, workerOwner, leaseUntil, now)) {
            tasks.delete(taskId);
            throw new McpServiceException(-32603, "Failed to acquire gRPC stream task worker");
        }

        AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef = new AtomicReference<>();
        AtomicBoolean cancelRequested = new AtomicBoolean();
        StreamCollector collector = new StreamCollector(taskId, workerOwner, leaseUntil, callRef, cancelRequested);
        try {
            GrpcServerStreamingInvoker.StreamCall call = invoker.invokeServerStream(
                    current, tool.snapshot(), tool.method(), arguments, collector);
            callRef.set(call);
            activeCalls.put(taskId, call);
            if (cancelRequested.get() || states.get(taskId).map(state -> state.status() != GrpcStreamTaskState.Status.WORKING)
                    .orElse(true)) {
                activeCalls.remove(taskId, call);
                call.cancel();
            }
        } catch (IllegalArgumentException badArguments) {
            states.cancel(taskId, System.currentTimeMillis());
            tasks.delete(taskId);
            throw new McpServiceException(-32602, "Invalid gRPC stream arguments");
        } catch (GrpcInvocationException transportFailure) {
            states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
        } catch (Exception transportFailure) {
            states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
        }
        TaskBinding persisted = tasks.get(taskId)
                .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task persistence failed"));
        GrpcStreamTaskState state = states.get(taskId)
                .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task state persistence failed"));
        return taskJson(persisted, state, true);
    }

    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        AuthorizedTask authorized = requireAuthorized(params, request, serverId);
        long now = System.currentTimeMillis();
        GrpcStreamTaskState state = states.get(authorized.binding().id())
                .orElseThrow(GrpcStreamTaskService::notFound);
        if (state.status() == GrpcStreamTaskState.Status.WORKING
                && state.workerLeaseUntil() != null && state.workerLeaseUntil() < now) {
            states.failExpiredWorker(authorized.binding().id(), now);
            state = states.get(authorized.binding().id()).orElseThrow(GrpcStreamTaskService::notFound);
        }
        return taskJson(authorized.binding(), state, false);
    }

    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        requireAuthorized(params, request, serverId);
        throw new McpServiceException(-32602, "gRPC stream tasks do not accept inputResponses");
    }

    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        AuthorizedTask authorized = requireAuthorized(params, request, serverId);
        states.cancel(authorized.binding().id(), System.currentTimeMillis());
        GrpcServerStreamingInvoker.StreamCall call = activeCalls.remove(authorized.binding().id());
        if (call != null) call.cancel();
        ObjectNode ack = JSON.createObjectNode();
        ack.put("resultType", "complete");
        return ack;
    }

    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        return requireAuthorizedInternal(params, request, serverId).binding();
    }

    private AuthorizedTask requireAuthorizedInternal(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        JsonNode id = params.get("taskId");
        if (id == null || !id.isTextual() || id.asText().isBlank()) throw new McpServiceException(-32602, "taskId is required");
        TaskBinding binding = tasks.get(id.asText()).orElseThrow(GrpcStreamTaskService::notFound);
        if (!TaskBinding.PROVIDER_GRPC.equals(binding.providerType()) || !Objects.equals(binding.serverId(), serverId)) {
            throw notFound();
        }
        long now = System.currentTimeMillis();
        if (binding.expiresAt() != null && now >= binding.expiresAt()) {
            tasks.delete(binding.id());
            throw notFound();
        }
        Principal principal = request.principal();
        if (binding.creatorSubject() != null && !Objects.equals(binding.creatorSubject(), principal.subject())) throw notFound();
        if (!PermissionPolicy.can(principal, binding.requiredPermission(), binding.visibility(), binding.teamId(), binding.ownerId())) {
            throw notFound();
        }
        GrpcServiceRecord service = services.get(binding.providerId()).orElseThrow(GrpcStreamTaskService::notFound);
        if (!service.enabled() || !PermissionPolicy.can(principal, "grpc.invoke",
                service.visibility(), service.teamId(), service.ownerId())) throw notFound();
        requireServerAssociation(principal, serverId, service.id());
        return new AuthorizedTask(binding, service);
    }

    private void requireServerAssociation(Principal principal, String serverId, String serviceId) throws Exception {
        if (serverId == null) return;
        if (servers == null) throw notFound();
        ServerRecord server = servers.get(serverId).orElseThrow(GrpcStreamTaskService::notFound);
        if (!server.enabled() || !PermissionPolicy.can(principal, "servers.use",
                server.visibility(), server.teamId(), server.ownerId()) || !server.grpcServiceIds().contains(serviceId)) {
            throw notFound();
        }
    }

    private static ObjectNode taskJson(TaskBinding binding, GrpcStreamTaskState state, boolean createResult) {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", createResult ? "task" : "complete");
        task.put("taskId", binding.id());
        task.put("status", state.status().wireValue());
        task.put("createdAt", Instant.ofEpochMilli(binding.createdAt()).toString());
        task.put("lastUpdatedAt", Instant.ofEpochMilli(state.updatedAt()).toString());
        if (binding.expiresAt() == null) task.putNull("ttlMs");
        else task.put("ttlMs", Math.max(0L, binding.expiresAt() - binding.createdAt()));
        if (state.status() == GrpcStreamTaskState.Status.WORKING) {
            task.put("pollIntervalMs", POLL_INTERVAL_MS);
            task.put("statusMessage", "Received " + state.receivedMessages() + " gRPC stream messages");
        } else if (state.status() == GrpcStreamTaskState.Status.COMPLETED) {
            JsonNode result = state.result();
            task.set("result", result != null && result.isObject() ? result : JSON.createObjectNode());
        } else if (state.status() == GrpcStreamTaskState.Status.FAILED) {
            String status = state.grpcStatus() == null ? "UNKNOWN" : state.grpcStatus();
            ObjectNode error = task.putObject("error");
            error.put("code", -32001);
            error.put("message", "gRPC stream failed with status " + status);
            error.putObject("data").put("grpcStatus", status);
        }
        return task;
    }

    private final class StreamCollector implements GrpcServerStreamingInvoker.Listener {
        private final String taskId;
        private final String owner;
        private final long leaseUntil;
        private final AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef;
        private final AtomicBoolean cancelRequested;
        private final ArrayNode messages = JSON.createArrayNode();
        private boolean terminal;
        private int received;
        private long payloadBytes = 64L;

        private StreamCollector(String taskId, String owner, long leaseUntil,
                                AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef,
                                AtomicBoolean cancelRequested) {
            this.taskId = taskId;
            this.owner = owner;
            this.leaseUntil = leaseUntil;
            this.callRef = callRef;
            this.cancelRequested = cancelRequested;
        }

        @Override
        public synchronized void onNext(JsonNode message) {
            if (terminal) return;
            try {
                byte[] bytes = JSON.writeValueAsBytes(message);
                if (received >= MAX_STREAM_MESSAGES
                        || payloadBytes + bytes.length + 1L > MAX_RESULT_JSON_BYTES - 128L) {
                    fail("RESOURCE_EXHAUSTED", true);
                    return;
                }
                messages.add(message == null ? JSON.nullNode() : message.deepCopy());
                received++;
                payloadBytes += bytes.length + 1L;
                if (!states.recordProgress(taskId, owner, received, leaseUntil, System.currentTimeMillis())) {
                    terminal = true;
                    requestCancel();
                }
            } catch (Exception persistenceFailure) {
                fail("INTERNAL", true);
            }
        }

        @Override
        public synchronized void onCompleted() {
            if (terminal) return;
            terminal = true;
            ObjectNode result = JSON.createObjectNode();
            result.set("messages", messages.deepCopy());
            result.put("messageCount", received);
            try {
                if (JSON.writeValueAsBytes(result).length > MAX_RESULT_JSON_BYTES) {
                    states.fail(taskId, owner, received, "RESOURCE_EXHAUSTED", System.currentTimeMillis());
                } else {
                    states.complete(taskId, owner, received, result, System.currentTimeMillis());
                }
            } catch (Exception ignored) {
                try { states.fail(taskId, owner, received, "INTERNAL", System.currentTimeMillis()); }
                catch (Exception ignoredAgain) { }
            } finally {
                activeCalls.remove(taskId);
            }
        }

        @Override
        public synchronized void onError(String statusCode) {
            if (terminal) return;
            terminal = true;
            try { states.fail(taskId, owner, received, statusCode, System.currentTimeMillis()); }
            catch (Exception ignored) { }
            finally { activeCalls.remove(taskId); }
        }

        private void fail(String statusCode, boolean cancel) {
            if (terminal) return;
            terminal = true;
            try { states.fail(taskId, owner, received, statusCode, System.currentTimeMillis()); }
            catch (Exception ignored) { }
            finally {
                activeCalls.remove(taskId);
                if (cancel) requestCancel();
            }
        }

        private void requestCancel() {
            cancelRequested.set(true);
            GrpcServerStreamingInvoker.StreamCall call = callRef.get();
            if (call != null) call.cancel();
        }
    }

    private static McpServiceException notFound() { return new McpServiceException(-32602, "Task not found"); }

    private static long saturatingAdd(long left, long right) {
        if (right <= 0) return left;
        if (left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }

    private record AuthorizedTask(TaskBinding binding, GrpcServiceRecord service) {}
}
''')

Path('core/src/test/java/icu/funkye/clever/grpc/GrpcStreamTaskServiceTest.java').write_text(r'''package icu.funkye.clever.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.GrpcJdbcModule;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcStreamTaskStateStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GrpcStreamTaskServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HikariDataSource dataSource;
    private JdbcTaskStore tasks;
    private JdbcGrpcStreamTaskStateStore states;
    private JdbcGrpcServiceStore services;
    private RecordingStreamInvoker invoker;
    private GrpcStreamTaskService service;
    private GrpcMcpToolProvider.Binding binding;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:grpc-stream-service-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        config.setUsername("sa"); config.setPassword(""); config.setMaximumPoolSize(3);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();
        SecretCipher cipher = cipher();
        tasks = new JdbcTaskStore(dataSource, cipher);
        states = new JdbcGrpcStreamTaskStateStore(dataSource, cipher);
        services = new JdbcGrpcServiceStore(dataSource, cipher);
        GrpcServiceRecord grpc = services.create(new GrpcServiceRecord(
                "grpc-1", "demo", "example.test:443", "demo stream", true, true,
                null, null, null, List.of(), 5_000L, 1024L * 1024L, true,
                Visibility.PRIVATE, null, "user-1", 100L, 100L, 0L));
        GrpcMethodDefinition method = new GrpcMethodDefinition("demo.Stream", "Watch", "demo.Stream/Watch",
                "demo.Request", "demo.Response", false, true,
                JSON.createObjectNode().put("type", "object"), JSON.createObjectNode().put("type", "object"));
        GrpcDiscoverySnapshot snapshot = new GrpcDiscoverySnapshot(grpc.id(), grpc.version(), true, 1,
                List.of(method), "descriptor-not-used-by-fake", 100L);
        binding = new GrpcMcpToolProvider.Binding(grpc, snapshot, method, GrpcMcpToolProvider.toolName(grpc, method));
        invoker = new RecordingStreamInvoker();
        service = new GrpcStreamTaskService(tasks, states, services, null, invoker);
    }

    @AfterEach void tearDown() { if (dataSource != null) dataSource.close(); }

    @Test
    void serverStreamBecomesBoundedDurableTaskAndCompletesWithEncryptedResult() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode().put("query", "x"), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        assertThat(created.path("resultType").asText()).isEqualTo("task");
        assertThat(created.path("status").asText()).isEqualTo("working");
        TaskBinding stored = tasks.get(taskId).orElseThrow();
        assertThat(stored.providerType()).isEqualTo(TaskBinding.PROVIDER_GRPC);
        assertThat(stored.providerId()).isEqualTo("grpc-1");
        assertThat(stored.requiredPermission()).isEqualTo("grpc.invoke");

        invoker.next(JSON.createObjectNode().put("value", 1));
        invoker.next(JSON.createObjectNode().put("value", 2));
        JsonNode working = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(working.path("status").asText()).isEqualTo("working");
        assertThat(working.path("statusMessage").asText()).contains("2");

        invoker.complete();
        JsonNode completed = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(completed.path("resultType").asText()).isEqualTo("complete");
        assertThat(completed.path("status").asText()).isEqualTo("completed");
        assertThat(completed.path("result").path("messageCount").asInt()).isEqualTo(2);
        assertThat(completed.path("result").path("messages").size()).isEqualTo(2);
    }

    @Test
    void messageLimitFailsClosedAndCancelsTransportWithoutPersistingPartialPayload() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        for (int i = 0; i <= GrpcStreamTaskService.MAX_STREAM_MESSAGES; i++) {
            invoker.next(JSON.createObjectNode().put("index", i));
        }
        JsonNode failed = service.get(taskParams(taskId), request("user-1"), null);
        assertThat(failed.path("status").asText()).isEqualTo("failed");
        assertThat(failed.path("error").path("data").path("grpcStatus").asText()).isEqualTo("RESOURCE_EXHAUSTED");
        assertThat(invoker.cancelled.get()).isTrue();
        assertThat(states.get(taskId).orElseThrow().result()).isNull();
    }

    @Test
    void cancelIsIdempotentAndTaskHandleCannotCrossCreatorBoundary() throws Exception {
        JsonNode created = service.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        String taskId = created.path("taskId").asText();
        assertThatThrownBy(() -> service.get(taskParams(taskId), request("other-user"), null))
                .isInstanceOf(McpServiceException.class).hasMessage("Task not found");
        assertThat(service.cancel(taskParams(taskId), request("user-1"), null).path("resultType").asText())
                .isEqualTo("complete");
        assertThat(invoker.cancelled.get()).isTrue();
        assertThat(service.get(taskParams(taskId), request("user-1"), null).path("status").asText())
                .isEqualTo("cancelled");
        assertThat(service.cancel(taskParams(taskId), request("user-1"), null).path("resultType").asText())
                .isEqualTo("complete");
    }

    private static GatewayRequest request(String subject) {
        Principal principal = new Principal(subject, CredentialType.SESSION, Set.of("grpc.invoke"), null, false);
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
    }

    private static JsonNode taskParams() {
        var root = JSON.createObjectNode();
        root.putObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        return root;
    }

    private static JsonNode taskParams(String taskId) {
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) taskParams();
        root.put("taskId", taskId);
        return root;
    }

    private static SecretCipher cipher() {
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        return SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
    }

    private static final class RecordingStreamInvoker implements GrpcServerStreamingInvoker {
        private Listener listener;
        private final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public StreamCall invokeServerStream(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot,
                                             GrpcMethodDefinition definition, JsonNode arguments, Listener listener) {
            this.listener = listener;
            return () -> cancelled.set(true);
        }

        void next(JsonNode value) { listener.onNext(value); }
        void complete() { listener.onCompleted(); }
    }
}
''')
