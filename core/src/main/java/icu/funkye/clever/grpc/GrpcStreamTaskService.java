package icu.funkye.clever.grpc;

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
import icu.funkye.clever.tasks.ProviderTaskService;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Maps one bounded gRPC server stream onto Clever-owned MCP Task semantics. */
public final class GrpcStreamTaskService implements ProviderTaskService {
    static final int MAX_STREAM_MESSAGES = 256;
    static final int MAX_RESULT_JSON_BYTES = 16 * 1024 * 1024;
    static final int MAX_ACTIVE_STREAMS = 128;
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
    private final Semaphore streamCapacity;
    private final ConcurrentHashMap<String, ActiveStream> activeStreams = new ConcurrentHashMap<>();

    public GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                                 ServerStore servers, GrpcServerStreamingInvoker invoker) {
        this(tasks, states, services, servers, invoker, MAX_ACTIVE_STREAMS);
    }

    GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                          ServerStore servers, GrpcServerStreamingInvoker invoker, int maxActiveStreams) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.states = Objects.requireNonNull(states, "states");
        this.services = Objects.requireNonNull(services, "services");
        this.servers = servers;
        this.invoker = Objects.requireNonNull(invoker, "invoker");
        if (maxActiveStreams <= 0) throw new IllegalArgumentException("maxActiveStreams must be positive");
        this.streamCapacity = new Semaphore(maxActiveStreams);
    }

    @Override
    public String providerType() { return TaskBinding.PROVIDER_GRPC; }

    public boolean available() { return tasks.available() && states.available(); }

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
        if (!streamCapacity.tryAcquire()) {
            throw new McpServiceException(-32603, "gRPC stream task capacity exceeded");
        }
        StreamPermit permit = new StreamPermit(streamCapacity);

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
        try {
            tasks.create(binding);
        } catch (Exception | Error failure) {
            permit.release();
            throw failure;
        }
        try {
            states.createWorking(taskId, now);
        } catch (Exception | Error failure) {
            permit.release();
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        final boolean workerAcquired;
        try {
            workerAcquired = states.acquireWorker(taskId, workerOwner, leaseUntil, now);
        } catch (Exception | Error failure) {
            permit.release();
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!workerAcquired) {
            permit.release();
            tasks.delete(taskId);
            throw new McpServiceException(-32603, "Failed to acquire gRPC stream task worker");
        }

        AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef = new AtomicReference<>();
        AtomicBoolean cancelRequested = new AtomicBoolean();
        StreamCollector collector = new StreamCollector(taskId, workerOwner, leaseUntil, callRef, cancelRequested, permit);
        try {
            GrpcServerStreamingInvoker.StreamCall call = invoker.invokeServerStream(
                    current, tool.snapshot(), tool.method(), arguments, collector);
            callRef.set(call);
            if (cancelRequested.get() || states.get(taskId).map(state -> state.status() != GrpcStreamTaskState.Status.WORKING)
                    .orElse(true)) {
                call.cancel();
                permit.release();
            } else {
                activeStreams.put(taskId, new ActiveStream(call, permit));
            }
        } catch (IllegalArgumentException badArguments) {
            permit.release();
            states.cancel(taskId, System.currentTimeMillis());
            tasks.delete(taskId);
            throw new McpServiceException(-32602, "Invalid gRPC stream arguments");
        } catch (GrpcInvocationException transportFailure) {
            permit.release();
            try {
                states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
            } catch (Exception | Error persistenceFailure) {
                try { tasks.delete(taskId); } catch (Exception cleanup) { persistenceFailure.addSuppressed(cleanup); }
                throw persistenceFailure;
            }
        } catch (Exception transportFailure) {
            permit.release();
            try {
                states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
            } catch (Exception | Error persistenceFailure) {
                try { tasks.delete(taskId); } catch (Exception cleanup) { persistenceFailure.addSuppressed(cleanup); }
                throw persistenceFailure;
            }
        }
        try {
            TaskBinding persisted = tasks.get(taskId)
                    .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task persistence failed"));
            GrpcStreamTaskState state = states.get(taskId)
                    .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task state persistence failed"));
            return taskJson(persisted, state, true);
        } catch (Exception | Error failure) {
            ActiveStream active = activeStreams.remove(taskId);
            if (active != null) {
                try { active.call().cancel(); } catch (RuntimeException ignored) { }
                finally { active.permit().release(); }
            } else {
                permit.release();
            }
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override
    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        AuthorizedTask authorized = requireAuthorizedInternal(params, request, serverId);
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

    @Override
    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        requireAuthorized(params, request, serverId);
        throw new McpServiceException(-32602, "gRPC stream tasks do not accept inputResponses");
    }

    @Override
    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        TaskCapability.require(params);
        AuthorizedTask authorized = requireAuthorizedInternal(params, request, serverId);
        states.cancel(authorized.binding().id(), System.currentTimeMillis());
        ActiveStream active = activeStreams.remove(authorized.binding().id());
        if (active != null) {
            try { active.call().cancel(); } finally { active.permit().release(); }
        }
        ObjectNode ack = JSON.createObjectNode();
        ack.put("resultType", "complete");
        return ack;
    }

    @Override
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
        private final StreamPermit permit;
        private final ArrayNode messages = JSON.createArrayNode();
        private boolean terminal;
        private int received;
        private long payloadBytes = 64L;

        private StreamCollector(String taskId, String owner, long leaseUntil,
                                AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef,
                                AtomicBoolean cancelRequested, StreamPermit permit) {
            this.taskId = taskId;
            this.owner = owner;
            this.leaseUntil = leaseUntil;
            this.callRef = callRef;
            this.cancelRequested = cancelRequested;
            this.permit = permit;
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
                releaseActive(taskId, permit);
            }
        }

        @Override
        public synchronized void onError(String statusCode) {
            if (terminal) return;
            terminal = true;
            try { states.fail(taskId, owner, received, statusCode, System.currentTimeMillis()); }
            catch (Exception ignored) { }
            finally { releaseActive(taskId, permit); }
        }

        private void fail(String statusCode, boolean cancel) {
            if (terminal) return;
            terminal = true;
            try { states.fail(taskId, owner, received, statusCode, System.currentTimeMillis()); }
            catch (Exception ignored) { }
            finally {
                releaseActive(taskId, permit);
                if (cancel) requestCancel();
            }
        }

        private void requestCancel() {
            cancelRequested.set(true);
            GrpcServerStreamingInvoker.StreamCall call = callRef.get();
            if (call != null) call.cancel();
        }
    }

    private void releaseActive(String taskId, StreamPermit permit) {
        ActiveStream active = activeStreams.remove(taskId);
        if (active != null) active.permit().release();
        permit.release();
    }

    private record ActiveStream(GrpcServerStreamingInvoker.StreamCall call, StreamPermit permit) {}

    private static final class StreamPermit {
        private final Semaphore capacity;
        private final AtomicBoolean released = new AtomicBoolean();
        private StreamPermit(Semaphore capacity) { this.capacity = capacity; }
        private void release() {
            if (released.compareAndSet(false, true)) capacity.release();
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
