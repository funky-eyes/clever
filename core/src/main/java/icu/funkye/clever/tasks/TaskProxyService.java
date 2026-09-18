package icu.funkye.clever.tasks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Proxies the MCP Tasks extension while replacing upstream task handles with Clever-owned opaque IDs.
 * Every task operation is re-authorized; the opaque ID is routing state, not authorization by itself.
 */
public final class TaskProxyService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> VALID_STATUSES = Set.of(
            "working", "input_required", "completed", "failed", "cancelled");

    private final RegistryStore registry;
    private final TaskStore tasks;
    private final McpUpstreamClient upstream;
    private final ServerStore servers;
    private final PlatformRuntimeMetrics metrics;

    public TaskProxyService(RegistryStore registry, TaskStore tasks, McpUpstreamClient upstream) {
        this(registry, tasks, upstream, null, PlatformRuntimeMetrics.disabled());
    }

    public TaskProxyService(RegistryStore registry, TaskStore tasks, McpUpstreamClient upstream, ServerStore servers) {
        this(registry, tasks, upstream, servers, PlatformRuntimeMetrics.disabled());
    }

    public TaskProxyService(RegistryStore registry, TaskStore tasks, McpUpstreamClient upstream, ServerStore servers,
                            PlatformRuntimeMetrics metrics) {
        this.registry = registry;
        this.tasks = tasks;
        this.upstream = upstream;
        this.servers = servers;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
    }

    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result,
                                         GatewayRequest request, String serverId) throws Exception {
        if (!"task".equals(result.path("resultType").asText())) return result;
        long started = metrics.startTimer();
        try {
            if (!tasks.available()) {
                throw new McpServiceException(-32603,
                        "Upstream returned a task but Clever task persistence is disabled; configure CLEVER_ENCRYPTION_KEY");
            }
            TaskCapability.require(requestParams(request));
            if (!(result instanceof ObjectNode object)) {
                throw new McpServiceException(-32603, "Upstream task result must be an object");
            }
            validateTaskShape(object, true);
            String upstreamTaskId = object.path("taskId").asText();
            long createdAt = parseCreatedAt(object.path("createdAt").asText());
            Long expiresAt = expiry(createdAt, object.get("ttlMs"));
            Long pollIntervalMs = pollInterval(object.get("pollIntervalMs"));
            long now = System.currentTimeMillis();
            Long nextPollAt = pollIntervalMs == null ? null : saturatingAdd(now, pollIntervalMs);
            String cleverTaskId = UUID.randomUUID().toString();
            Principal principal = request.principal();
            ObjectNode rewritten = object.deepCopy();
            rewritten.put("taskId", cleverTaskId);
            TaskBinding binding = new TaskBinding(
                    cleverTaskId,
                    TaskBinding.PROVIDER_MCP_GATEWAY,
                    tool.gatewayId(),
                    upstreamTaskId,
                    principal.subject(),
                    currentWorkloadId(principal),
                    "tools/call",
                    tool.name(),
                    tool.id(),
                    "tools.execute",
                    tool.visibility(),
                    tool.teamId(),
                    tool.ownerId(),
                    serverId,
                    createdAt,
                    expiresAt,
                    now,
                    pollIntervalMs,
                    nextPollAt,
                    TaskStatusFingerprint.of(rewritten),
                    null,
                    null);
            tasks.create(binding);
            metrics.observeTask("bind", "success", started);
            return rewritten;
        } catch (Exception | Error failure) {
            metrics.observeTask("bind", taskOutcome(failure), started);
            throw failure;
        }
    }

    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result, GatewayRequest request) throws Exception {
        return bindToolResultIfTask(tool, result, request, null);
    }

    /**
     * Remove a Clever-owned task binding when a downstream policy rejects the just-created response.
     * The method never interprets non-task payloads and never accepts an upstream id outside a rewritten
     * Clever task envelope, so synchronous tool results cannot be accidentally deleted.
     */
    public boolean discardBoundTaskIfPresent(JsonNode result) throws Exception {
        if (result == null || !"task".equals(result.path("resultType").asText())) return false;
        JsonNode id = result.get("taskId");
        if (id == null || !id.isTextual() || id.asText().isBlank()) return false;
        return tasks.delete(id.asText());
    }

    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        long started = metrics.startTimer();
        try {
            TaskCapability.require(params);
            TaskBinding binding = requireAuthorized(params, request, serverId);
            ObjectNode forwarded = rewriteTaskId(params, binding.upstreamTaskId());
            JsonNode result = upstream.invoke(requireGateway(binding.gatewayId()), "tasks/get",
                    binding.upstreamTaskId(), forwarded, request);
            ObjectNode task = requireTaskResult(result, binding);
            Long expiresAt = expiry(binding.createdAt(), task.get("ttlMs"));
            Long pollIntervalMs = pollInterval(task.get("pollIntervalMs"));
            tasks.updateRuntimeHints(binding.id(), expiresAt, pollIntervalMs, System.currentTimeMillis());
            task.put("taskId", binding.id());
            metrics.observeTask("get", "success", started);
            return task;
        } catch (Exception | Error failure) {
            metrics.observeTask("get", taskOutcome(failure), started);
            throw failure;
        }
    }

    public JsonNode get(JsonNode params, GatewayRequest request) throws Exception {
        return get(params, request, null);
    }

    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        long started = metrics.startTimer();
        try {
            TaskCapability.require(params);
            TaskBinding binding = requireAuthorized(params, request, serverId);
            if (!params.path("inputResponses").isObject()) {
                throw new McpServiceException(-32602, "tasks/update requires object inputResponses");
            }
            ObjectNode forwarded = rewriteTaskId(params, binding.upstreamTaskId());
            JsonNode result = upstream.invoke(requireGateway(binding.gatewayId()), "tasks/update",
                    binding.upstreamTaskId(), forwarded, request);
            requireCompleteAck(result, "tasks/update");
            metrics.observeTask("update", "success", started);
            return result;
        } catch (Exception | Error failure) {
            metrics.observeTask("update", taskOutcome(failure), started);
            throw failure;
        }
    }

    public JsonNode update(JsonNode params, GatewayRequest request) throws Exception {
        return update(params, request, null);
    }

    public JsonNode cancel(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        long started = metrics.startTimer();
        try {
            TaskCapability.require(params);
            TaskBinding binding = requireAuthorized(params, request, serverId);
            ObjectNode forwarded = rewriteTaskId(params, binding.upstreamTaskId());
            JsonNode result = upstream.invoke(requireGateway(binding.gatewayId()), "tasks/cancel",
                    binding.upstreamTaskId(), forwarded, request);
            requireCompleteAck(result, "tasks/cancel");
            metrics.observeTask("cancel", "success", started);
            return result;
        } catch (Exception | Error failure) {
            metrics.observeTask("cancel", taskOutcome(failure), started);
            throw failure;
        }
    }

    public JsonNode cancel(JsonNode params, GatewayRequest request) throws Exception {
        return cancel(params, request, null);
    }

    /** Resolve a local task and re-check every authorization boundary that was active when it was created. */
    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        JsonNode idNode = params.get("taskId");
        if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()) {
            throw new McpServiceException(-32602, "taskId is required");
        }
        TaskBinding binding = tasks.get(idNode.asText())
                .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
        if (!TaskBinding.PROVIDER_MCP_GATEWAY.equals(binding.providerType())) {
            // Provider-owned tasks must be dispatched by their provider runtime. Never reinterpret a
            // gRPC/local task routing id as an MCP Gateway id.
            throw new McpServiceException(-32602, "Task not found");
        }
        if (!Objects.equals(binding.serverId(), serverId)) {
            // Prevent a task created through one Virtual Server from being replayed through the global
            // endpoint or a different Virtual Server, where a different association boundary would apply.
            throw new McpServiceException(-32602, "Task not found");
        }
        if (binding.expiresAt() != null && System.currentTimeMillis() >= binding.expiresAt()) {
            tasks.delete(binding.id());
            throw new McpServiceException(-32602, "Task has expired");
        }
        Principal principal = request.principal();
        if (binding.creatorSubject() != null && !binding.creatorSubject().equals(principal.subject())) {
            throw new McpServiceException(-32602, "Task not found");
        }
        if (!Objects.equals(binding.creatorWorkloadId(), currentWorkloadId(principal))) {
            // A task created under Agent/Application A cannot be replayed by the same user directly or
            // through Agent/Application B. Legacy pre-ownership rows carry an unclaimable sentinel.
            throw new McpServiceException(-32602, "Task not found");
        }
        if (!PermissionPolicy.can(principal, binding.requiredPermission(), binding.visibility(),
                binding.teamId(), binding.ownerId())) {
            throw new McpServiceException(-32602, "Task not found");
        }

        ToolRecord current = null;
        if (binding.sourceEntityId() != null) {
            current = registry.getTool(binding.sourceEntityId())
                    .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
            if (!current.enabled() || !PermissionPolicy.can(principal, binding.requiredPermission(), current.visibility(),
                    current.teamId(), current.ownerId())) {
                throw new McpServiceException(-32602, "Task not found");
            }
        }

        if (binding.serverId() != null) {
            if (servers == null) throw new McpServiceException(-32602, "Task not found");
            ServerRecord server = servers.get(binding.serverId())
                    .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
            if (!server.enabled() || !PermissionPolicy.can(principal, "servers.use", server.visibility(),
                    server.teamId(), server.ownerId())) {
                throw new McpServiceException(-32602, "Task not found");
            }
            if (current != null && !server.toolIds().contains(current.id())) {
                throw new McpServiceException(-32602, "Task not found");
            }
        }
        return binding;
    }

    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request) throws Exception {
        return requireAuthorized(params, request, null);
    }

    private static String currentWorkloadId(Principal principal) {
        return principal != null && principal.workloadIdentity() != null ? principal.workloadIdentity().id() : null;
    }

    private static String taskOutcome(Throwable failure) {
        if (failure instanceof McpServiceException service) {
            if (service.code() == -32600 || service.code() == -32601 || service.code() == -32602
                    || service.code() == TaskCapability.MISSING_REQUIRED_CLIENT_CAPABILITY) {
                return "client_error";
            }
            if (service.code() == -32001) return "upstream_error";
        }
        return "internal_error";
    }

    private GatewayRecord requireGateway(String gatewayId) throws Exception {
        GatewayRecord gateway = registry.getGateway(gatewayId)
                .orElseThrow(() -> new McpServiceException(-32602, "Task backend no longer exists"));
        if (!gateway.enabled()) throw new McpServiceException(-32602, "Task backend is disabled");
        return gateway;
    }

    private static ObjectNode rewriteTaskId(JsonNode params, String upstreamTaskId) throws McpServiceException {
        if (!(params instanceof ObjectNode object)) throw new McpServiceException(-32602, "params must be an object");
        ObjectNode copy = object.deepCopy();
        copy.put("taskId", upstreamTaskId);
        return copy;
    }

    private static ObjectNode requireTaskResult(JsonNode value, TaskBinding binding) throws McpServiceException {
        if (!(value instanceof ObjectNode object)) {
            throw new McpServiceException(-32603, "Upstream tasks/get returned a non-object result");
        }
        if (!"complete".equals(object.path("resultType").asText())) {
            throw new McpServiceException(-32603, "Upstream tasks/get returned invalid resultType");
        }
        validateTaskShape(object, false);
        if (!binding.upstreamTaskId().equals(object.path("taskId").asText())) {
            throw new McpServiceException(-32603, "Upstream taskId changed unexpectedly");
        }
        long createdAt = parseCreatedAt(object.path("createdAt").asText());
        if (createdAt != binding.createdAt()) {
            throw new McpServiceException(-32603, "Upstream task createdAt changed unexpectedly");
        }
        return object.deepCopy();
    }

    private static void requireCompleteAck(JsonNode value, String method) throws McpServiceException {
        if (!value.isObject() || !"complete".equals(value.path("resultType").asText())) {
            throw new McpServiceException(-32603, "Upstream " + method + " returned invalid acknowledgement");
        }
    }

    static void validateTaskShape(ObjectNode task, boolean createResult) throws McpServiceException {
        JsonNode taskIdNode = task.get("taskId");
        String status = task.path("status").asText();
        String createdAt = task.path("createdAt").asText();
        if (taskIdNode == null || !taskIdNode.isTextual() || taskIdNode.asText().isBlank()) {
            throw new McpServiceException(-32603, "Upstream task has invalid taskId");
        }
        if (!VALID_STATUSES.contains(status)) throw new McpServiceException(-32603, "Upstream task has invalid status");
        if (createdAt.isBlank()) throw new McpServiceException(-32603, "Upstream task has no createdAt");
        parseCreatedAt(createdAt);
        JsonNode lastUpdatedAt = task.get("lastUpdatedAt");
        if (lastUpdatedAt == null || !lastUpdatedAt.isTextual() || lastUpdatedAt.asText().isBlank()) {
            throw new McpServiceException(-32603, "Upstream task has no lastUpdatedAt");
        }
        parseCreatedAt(lastUpdatedAt.asText());
        JsonNode ttlMs = task.get("ttlMs");
        if (ttlMs == null) {
            throw new McpServiceException(-32603, "Upstream task has no ttlMs");
        }
        if (!ttlMs.isNull()) {
            if (!ttlMs.isIntegralNumber() || !ttlMs.canConvertToLong() || ttlMs.asLong() < 0) {
                throw new McpServiceException(-32603, "Upstream task ttlMs must be a non-negative integer or null");
            }
        }
        if (task.has("pollIntervalMs")) {
            if (!task.get("pollIntervalMs").isIntegralNumber() || !task.get("pollIntervalMs").canConvertToLong()
                    || task.get("pollIntervalMs").asLong() < 0) {
                throw new McpServiceException(-32603, "Upstream task pollIntervalMs must be a non-negative integer");
            }
        }
        if (createResult && !"task".equals(task.path("resultType").asText())) {
            throw new McpServiceException(-32603, "CreateTaskResult must use resultType=task");
        }
        if (task.has("statusMessage") && !task.get("statusMessage").isTextual()) {
            throw new McpServiceException(-32603, "Upstream task statusMessage must be a string");
        }
        switch (status) {
            case "input_required" ->
                    McpResultSemantics.validateTaskInputRequests(task.get("inputRequests"));
            case "completed" -> {
                if (!task.path("result").isObject()) {
                    throw new McpServiceException(-32603, "completed task must include object result");
                }
            }
            case "failed" -> {
                if (!task.path("error").isObject()) {
                    throw new McpServiceException(-32603, "failed task must include object error");
                }
            }
            default -> {
                // working/cancelled have no additional required payload fields.
            }
        }
    }

    private static long parseCreatedAt(String value) throws McpServiceException {
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new McpServiceException(-32603, "Upstream task timestamp is not ISO-8601 UTC time");
        }
    }

    private static Long expiry(long createdAt, JsonNode ttl) throws McpServiceException {
        if (ttl == null || ttl.isNull()) return null;
        if (!ttl.isIntegralNumber() || !ttl.canConvertToLong()) {
            throw new McpServiceException(-32603, "Upstream task ttlMs must be an integer or null");
        }
        long value = ttl.asLong();
        if (value < 0) throw new McpServiceException(-32603, "Upstream task ttlMs must be non-negative");
        try {
            return Math.addExact(createdAt, value);
        } catch (ArithmeticException e) {
            throw new McpServiceException(-32603, "Upstream task ttlMs overflows timestamp range");
        }
    }

    private static Long pollInterval(JsonNode value) throws McpServiceException {
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new McpServiceException(-32603, "Upstream task pollIntervalMs must be a non-negative integer");
        }
        long interval = value.asLong();
        if (interval < 0) {
            throw new McpServiceException(-32603, "Upstream task pollIntervalMs must be a non-negative integer");
        }
        return interval;
    }

    private static long saturatingAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) return Long.MAX_VALUE;
        return left + right;
    }

    private static JsonNode requestParams(GatewayRequest request) {
        try {
            return JSON.readTree(request.body()).path("params");
        } catch (Exception e) {
            return JSON.createObjectNode();
        }
    }
}
