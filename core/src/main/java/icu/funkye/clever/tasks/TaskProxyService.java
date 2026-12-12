package icu.funkye.clever.tasks;

import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.BoundedJsonSchemaValidator;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.UUID;

/**
 * Proxies the MCP Tasks extension while replacing upstream task handles with Clever-owned opaque IDs.
 * Every task operation is re-authorized; the opaque ID is routing state, not authorization by itself.
 */
public final class TaskProxyService {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final BoundedJsonSchemaValidator SCHEMA_VALIDATOR = new BoundedJsonSchemaValidator();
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

    public TaskProxyService(
            RegistryStore registry,
            TaskStore tasks,
            McpUpstreamClient upstream,
            ServerStore servers,
            PlatformRuntimeMetrics metrics) {
        this.registry = registry;
        this.tasks = tasks;
        this.upstream = upstream;
        this.servers = servers;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
    }

    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result, GatewayRequest request, String serverId)
            throws Exception {
        if (!"task".equals(result.path("resultType").asString(""))) return result;
        long started = metrics.startTimer();
        try {
            if (!tasks.available()) {
                throw new McpServiceException(
                        -32603,
                        "Upstream returned a task but Clever task persistence is disabled; configure CLEVER_ENCRYPTION_KEY");
            }
            TaskCapability.require(requestParams(request));
            if (!(result instanceof ObjectNode object)) {
                throw new McpServiceException(-32603, "Upstream task result must be an object");
            }
            validateTaskShape(object, true);
            String upstreamTaskId = object.path("taskId").asText();
            Instant createdInstant = parseTaskInstant(object.path("createdAt").asText());
            Instant upstreamUpdatedAt =
                    parseTaskInstant(object.path("lastUpdatedAt").asText());
            requireTaskTimestampOrder(createdInstant, upstreamUpdatedAt);
            long createdAt = createdInstant.toEpochMilli();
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
                    tool.version(),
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
            tasks.create(binding, upstreamUpdatedAt);
            metrics.observeTask("bind", "success", started);
            return rewritten;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:120", failure);
            metrics.observeTask("bind", taskOutcome(failure), started);
            throw failure;
        }
    }

    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result, GatewayRequest request) throws Exception {
        return bindToolResultIfTask(tool, result, request, null);
    }

    /**
     * Persist a refreshless Direct Proxy task as a Clever-owned opaque ID.
     * A direct task has no registered Tool row. Reuse sourceEntityVersion
     * as the immutable Gateway version fence only when sourceEntityId is null.
     * Every follow-up operation requires the same explicit Gateway selector.
     */
    public JsonNode bindDirectGatewayToolTask(
            GatewayRecord gateway, String toolName, JsonNode result, JsonNode callParams, GatewayRequest request)
            throws Exception {
        if (!"task".equals(result.path("resultType").asString(""))) return result;
        long started = metrics.startTimer();
        try {
            if (!tasks.available()) {
                throw new McpServiceException(-32603, "Direct-proxy Task persistence is disabled");
            }
            TaskCapability.require(callParams);
            if (gateway == null
                    || !gateway.enabled()
                    || gateway.mode() != GatewayMode.DIRECT_PROXY
                    || toolName == null
                    || toolName.isBlank()
                    || request == null
                    || request.principal() == null
                    || !request.principal().authenticated()) {
                throw new McpServiceException(-32603, "Invalid direct-proxy Task binding context");
            }
            // This method is also callable without the dispatcher. Reuse its
            // credential-free selector/RBAC preflight and compare the current
            // persisted authorization version with the exact supplied Gateway
            // snapshot BEFORE creating any local task handle. A mismatched
            // selector, revoked permission or concurrently updated Gateway
            // must never persist routing state under a different owner.
            final GatewayPreviewMetadata authorizedGateway;
            try {
                authorizedGateway = GatewayDirectProxySelector.authorized(
                                registry, request, request.principal(), "tools.execute", false)
                        .orElse(null);
            } catch (IllegalArgumentException malformedSelector) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:169", malformedSelector);
                throw new McpServiceException(-32602, "Invalid direct-proxy Task binding context");
            }
            if (authorizedGateway == null || !authorizedGateway.equals(GatewayPreviewMetadata.from(gateway))) {
                throw new McpServiceException(-32602, "Invalid direct-proxy Task binding context");
            }
            if (!(result instanceof ObjectNode object)) {
                throw new McpServiceException(-32603, "Upstream task result must be an object");
            }
            validateTaskShape(object, true);
            Instant createdInstant = parseTaskInstant(object.path("createdAt").asText());
            Instant upstreamUpdatedAt =
                    parseTaskInstant(object.path("lastUpdatedAt").asText());
            requireTaskTimestampOrder(createdInstant, upstreamUpdatedAt);
            long createdAt = createdInstant.toEpochMilli();
            Long expiresAt = expiry(createdAt, object.get("ttlMs"));
            Long pollIntervalMs = pollInterval(object.get("pollIntervalMs"));
            long now = System.currentTimeMillis();
            String localId = UUID.randomUUID().toString();
            Principal principal = request.principal();
            ObjectNode rewritten = object.deepCopy();
            rewritten.put("taskId", localId);
            TaskBinding binding = new TaskBinding(
                    localId,
                    TaskBinding.PROVIDER_MCP_GATEWAY,
                    gateway.id(),
                    object.path("taskId").asText(),
                    principal.subject(),
                    currentWorkloadId(principal),
                    "tools/call",
                    toolName,
                    null,
                    gateway.version(),
                    "tools.execute",
                    gateway.visibility(),
                    gateway.teamId(),
                    gateway.ownerId(),
                    null,
                    createdAt,
                    expiresAt,
                    now,
                    pollIntervalMs,
                    pollIntervalMs == null ? null : saturatingAdd(now, pollIntervalMs),
                    TaskStatusFingerprint.of(rewritten),
                    null,
                    null);
            tasks.create(binding, upstreamUpdatedAt);
            metrics.observeTask("bind", "success", started);
            return rewritten;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:220", failure);
            metrics.observeTask("bind", taskOutcome(failure), started);
            throw failure;
        }
    }

    private static boolean directGatewayBinding(TaskBinding binding) {
        return binding.sourceEntityId() == null
                && binding.sourceEntityVersion() != null
                && "tools/call".equals(binding.sourceMethod());
    }

    /**
     * Remove a Clever-owned task binding when a downstream policy rejects the just-created response.
     * The method never interprets non-task payloads and never accepts an upstream id outside a rewritten
     * Clever task envelope, so synchronous tool results cannot be accidentally deleted.
     */
    public boolean discardBoundTaskIfPresent(JsonNode result) throws Exception {
        return discardBoundTaskIfPresent(result, null);
    }

    public boolean discardBoundTaskIfPresent(JsonNode result, GatewayRequest request) throws Exception {
        if (result == null || !"task".equals(result.path("resultType").asString(""))) return false;
        JsonNode id = result.get("taskId");
        if (id == null || !id.isTextual() || id.asText().isBlank()) return false;
        String cleverTaskId = id.asText();
        TaskBinding binding = tasks.get(cleverTaskId).orElse(null);
        if (binding != null && request != null && TaskBinding.PROVIDER_MCP_GATEWAY.equals(binding.providerType())) {
            cancelUpstreamBestEffort(binding, request);
        }
        return tasks.delete(cleverTaskId);
    }

    void validateCompletedToolOutput(TaskBinding binding, JsonNode task) throws Exception {
        if (binding == null
                || task == null
                || !"completed".equals(task.path("status").asString(""))) return;
        if (!"tools/call".equals(binding.sourceMethod()) || binding.sourceEntityId() == null) return;
        ToolRecord tool = registry.getTool(binding.sourceEntityId())
                .orElseThrow(() -> new McpServiceException(-32602, "Task source Tool no longer exists"));
        // The task must be checked against the Tool contract that was advertised when it was created.
        // Clever intentionally does not copy potentially large outputSchema JSON into every task row, so a
        // catalog version drift disables this additional schema check instead of applying a newer contract
        // retroactively to an older task. Protocol shape and authorization checks still apply independently.
        if (binding.sourceEntityVersion() == null || binding.sourceEntityVersion() != tool.version()) return;
        JsonNode schema = tool.outputSchema();
        if (schema == null || schema.isNull()) return;

        JsonNode toolResult = task.get("result");
        if (toolResult == null || !toolResult.isObject()) {
            throw new McpServiceException(-32603, "Completed Tool task result must be an object");
        }
        if (toolResult.path("isError").asBoolean(false)) return;

        BoundedJsonSchemaValidator.Validation schemaSupport = SCHEMA_VALIDATOR.validateSchema(schema);
        if (!schemaSupport.valid()) {
            // The upstream owns this result and Clever has not transformed it. Do not reject protocol-valid
            // JSON Schema features outside the bounded Native-Image-safe validator's supported assertion subset.
            return;
        }
        JsonNode structured = toolResult.get("structuredContent");
        if (structured == null) {
            throw new McpServiceException(
                    -32603, "Completed Tool task with outputSchema must contain structuredContent");
        }
        BoundedJsonSchemaValidator.Validation validation = SCHEMA_VALIDATOR.validate(schema, structured);
        if (!validation.valid()) {
            throw new McpServiceException(
                    -32603, "Completed Tool task result violates outputSchema: " + validation.summary());
        }
    }

    private void cancelUpstreamBestEffort(TaskBinding binding, GatewayRequest request) {
        if (upstream == null || registry == null || binding == null || request == null) return;
        try {
            ObjectNode params = JSON.createObjectNode();
            params.put("taskId", binding.upstreamTaskId());
            JsonNode originalParams = requestParams(request);
            JsonNode meta = originalParams.get("_meta");
            if (meta != null && meta.isObject()) params.set("_meta", meta.deepCopy());
            JsonNode result = upstream.invoke(
                    requireGateway(binding.gatewayId()), "tasks/cancel", binding.upstreamTaskId(), params, request);
            requireCompleteAck(result, "tasks/cancel");
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:305", ignored);
            // The client will never receive this task handle after policy rejection. Cancellation is best-effort;
            // local routing state must still be deleted so a failed upstream cancel cannot resurrect the task.
        }
    }

    public JsonNode get(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        return getObservation(params, request, serverId, null).task();
    }

    public TaskObservation getObservation(JsonNode params, GatewayRequest request, String serverId, String leaseOwner)
            throws Exception {
        long started = metrics.startTimer();
        try {
            TaskCapability.require(params);
            TaskBinding binding = requireAuthorized(params, request, serverId);
            ObjectNode forwarded = rewriteTaskId(params, binding.upstreamTaskId());
            JsonNode result = invokeAuthorizedTask(binding, "tasks/get", forwarded, params, request, serverId);
            if (directGatewayBinding(binding)) requireAuthorized(params, request, serverId);
            ObjectNode task = requireTaskResult(result, binding);
            TaskStatusFingerprint.requireNoTerminalRegression(
                    binding.statusFingerprint(), task.path("status").asText());
            validateCompletedToolOutput(binding, task);
            Instant upstreamUpdatedAt =
                    parseTaskInstant(task.path("lastUpdatedAt").asText());
            Long expiresAt = expiry(binding.createdAt(), task.get("ttlMs"));
            Long pollIntervalMs = pollInterval(task.get("pollIntervalMs"));
            boolean runtimeStateAccepted = tasks.updateRuntimeHintsIfNewer(
                    binding.id(), upstreamUpdatedAt, expiresAt, pollIntervalMs, System.currentTimeMillis(), leaseOwner);
            if (!runtimeStateAccepted) {
                boolean stale = tasks.runtimeObservationIsStale(binding.id(), upstreamUpdatedAt);
                String source = leaseOwner == null ? "explicit" : "poll";
                String reason;
                if (leaseOwner == null && !stale) {
                    // An explicit GET may race a background poll lease. It cannot mutate hints/scheduling while the
                    // lease is active, but it must still advance the durable upstream version so the older in-flight
                    // poll response cannot commit after this newer observation.
                    boolean advanced = tasks.advanceRuntimeVersionIfNewer(
                            binding.id(),
                            upstreamUpdatedAt,
                            TaskStatusFingerprint.terminal(task.path("status").asText()),
                            System.currentTimeMillis());
                    stale = !advanced || tasks.runtimeObservationIsStale(binding.id(), upstreamUpdatedAt);
                    reason = stale ? "version_fence" : "active_lease";
                } else {
                    reason = stale ? "stale_version" : "lease_lost";
                }
                metrics.taskRuntimeObservationRejected(source, reason);
                if (leaseOwner == null) {
                    requireExplicitObservationNotStale(stale);
                }
            }
            task.put("taskId", binding.id());
            metrics.observeTask("get", "success", started);
            return new TaskObservation(task, runtimeStateAccepted, upstreamUpdatedAt);
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:362", failure);
            metrics.observeTask("get", taskOutcome(failure, true), started);
            throw failure;
        }
    }

    public JsonNode get(JsonNode params, GatewayRequest request) throws Exception {
        return get(params, request, null);
    }

    public record TaskObservation(JsonNode task, boolean runtimeStateAccepted, Instant upstreamUpdatedAt) {}

    static void requireExplicitObservationNotStale(boolean stale) throws McpServiceException {
        if (stale) {
            throw new McpServiceException(-32603, "Upstream tasks/get returned a stale task snapshot");
        }
    }

    public JsonNode update(JsonNode params, GatewayRequest request, String serverId) throws Exception {
        long started = metrics.startTimer();
        try {
            TaskCapability.require(params);
            TaskBinding binding = requireAuthorized(params, request, serverId);
            JsonNode inputResponses = params.get("inputResponses");
            if (inputResponses == null || !inputResponses.isObject()) {
                throw new McpServiceException(-32602, "tasks/update requires object inputResponses");
            }

            ObjectNode probe = JSON.createObjectNode();
            probe.put("taskId", binding.id());
            JsonNode meta = params.get("_meta");
            if (meta != null && meta.isObject()) probe.set("_meta", meta.deepCopy());
            JsonNode current = get(probe, request, serverId);
            ObjectNode filtered =
                    McpResultSemantics.filterTaskInputResponses(current.get("inputRequests"), inputResponses);
            if (filtered.isEmpty()) {
                metrics.observeTask("update", "success", started);
                return JSON.createObjectNode();
            }

            ObjectNode forwarded = rewriteTaskId(params, binding.upstreamTaskId());
            forwarded.set("inputResponses", filtered);
            JsonNode result = invokeAuthorizedTask(binding, "tasks/update", forwarded, params, request, serverId);
            if (directGatewayBinding(binding)) requireAuthorized(params, request, serverId);
            requireCompleteAck(result, "tasks/update");
            metrics.observeTask("update", "success", started);
            return result;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:411", failure);
            metrics.observeTask("update", taskOutcome(failure, true), started);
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
            JsonNode result = invokeAuthorizedTask(binding, "tasks/cancel", forwarded, params, request, serverId);
            if (directGatewayBinding(binding)) requireAuthorized(params, request, serverId);
            requireCompleteAck(result, "tasks/cancel");
            metrics.observeTask("cancel", "success", started);
            return result;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:434", failure);
            metrics.observeTask("cancel", taskOutcome(failure, true), started);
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
        TaskBinding binding =
                tasks.get(idNode.asText()).orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
        if (!TaskBinding.PROVIDER_MCP_GATEWAY.equals(binding.providerType())) {
            // Provider-owned tasks must be dispatched by their provider runtime. Never reinterpret a
            // gRPC/local task routing id as an MCP Gateway id.
            throw new McpServiceException(-32602, "Task not found");
        }
        Principal principal = request.principal();
        if (!Objects.equals(binding.serverId(), serverId)) {
            // Prevent a task created through one Virtual Server from being replayed through the global
            // endpoint or a different Virtual Server, where a different association boundary would apply.
            throw taskAccessDenied(principal);
        }
        if (binding.creatorSubject() != null && !binding.creatorSubject().equals(principal.subject())) {
            throw taskAccessDenied(principal);
        }
        if (!Objects.equals(binding.creatorWorkloadId(), currentWorkloadId(principal))) {
            // A task created under Agent/Application A cannot be replayed by the same user directly or
            // through Agent/Application B. Legacy pre-ownership rows carry an unclaimable sentinel.
            throw taskAccessDenied(principal);
        }
        if (!PermissionPolicy.can(
                principal, binding.requiredPermission(), binding.visibility(), binding.teamId(), binding.ownerId())) {
            throw taskAccessDenied(principal);
        }

        if (registry == null) {
            throw new McpServiceException(-32602, "Task not found");
        }
        if (directGatewayBinding(binding)) {
            String selected;
            try {
                selected = GatewayDirectProxySelector.selectorId(request);
            } catch (IllegalArgumentException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:485", invalid);
                throw new McpServiceException(-32602, "Task not found");
            }
            // A workload can be narrowed to named Virtual Servers after it
            // created a root Direct Proxy Task. Ownership by workload ID is
            // necessary but not sufficient: preserve the same unrestricted
            // root-Gateway boundary used at dispatch and task creation.
            if (!Objects.equals(selected, binding.gatewayId()) || binding.serverId() != null) {
                throw new McpServiceException(-32602, "Task not found");
            }
            if (principal.workloadIdentity() != null
                    && !principal.workloadIdentity().unrestrictedServers()) {
                throw taskAccessDenied(principal);
            }
        }
        GatewayRecord currentGateway = registry.getGateway(binding.gatewayId())
                .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
        if (!currentGateway.enabled()
                || (directGatewayBinding(binding)
                        && (currentGateway.mode() != GatewayMode.DIRECT_PROXY
                                || currentGateway.version() != binding.sourceEntityVersion()))) {
            throw new McpServiceException(-32602, "Task not found");
        }
        if (!PermissionPolicy.can(
                principal,
                binding.requiredPermission(),
                currentGateway.visibility(),
                currentGateway.teamId(),
                currentGateway.ownerId())) {
            throw taskAccessDenied(principal);
        }

        ToolRecord current = null;
        if (binding.sourceEntityId() != null) {
            current = registry.getTool(binding.sourceEntityId())
                    .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
            if (!current.enabled()) throw new McpServiceException(-32602, "Task not found");
            if (!PermissionPolicy.can(
                    principal,
                    binding.requiredPermission(),
                    current.visibility(),
                    current.teamId(),
                    current.ownerId())) {
                throw taskAccessDenied(principal);
            }
        }

        if (binding.serverId() != null) {
            if (servers == null) throw new McpServiceException(-32602, "Task not found");
            ServerRecord server = servers.get(binding.serverId())
                    .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));
            if (!server.enabled()) throw new McpServiceException(-32602, "Task not found");
            if ((principal.workloadIdentity() != null
                            && !principal.workloadIdentity().allowsServer(server.id()))
                    || !PermissionPolicy.can(
                            principal, "servers.use", server.visibility(), server.teamId(), server.ownerId())) {
                throw taskAccessDenied(principal);
            }
            if (current != null && !server.toolIds().contains(current.id())) {
                throw new McpServiceException(-32602, "Task not found");
            }
        }

        // Expiry is task state, not authorization. Check it only after every ownership/ACL/scope
        // boundary so an unauthorized caller cannot distinguish an expired task from an unknown task
        // or trigger deletion of another caller's routing state.
        if (binding.expiresAt() != null) {
            long now = System.currentTimeMillis();
            if (now >= binding.expiresAt()) {
                // Do not tear routing state out from under an in-flight subscription poll. Cleanup and authorized
                // request expiry use the same TTL + inactive-lease fence; the active owner will release/expire its
                // lease before a later cleanup can remove the row.
                tasks.deleteExpiredIfUnleased(binding.id(), now);
                throw new McpServiceException(-32602, "Task has expired");
            }
        }
        return binding;
    }

    private static McpServiceException taskAccessDenied(Principal principal) {
        if (principal.authenticated()) SecurityAuditService.localDecision(Outcome.ACCESS_DENIED);
        return new McpServiceException(-32602, "Task not found");
    }

    public TaskBinding requireAuthorized(JsonNode params, GatewayRequest request) throws Exception {
        return requireAuthorized(params, request, null);
    }

    private static String currentWorkloadId(Principal principal) {
        return principal != null && principal.workloadIdentity() != null
                ? principal.workloadIdentity().id()
                : null;
    }

    private static String taskOutcome(Throwable failure) {
        return taskOutcome(failure, false);
    }

    static String taskOutcome(Throwable failure, boolean upstreamProtocolErrors) {
        if (failure instanceof McpServiceException service) {
            if (service.code() == -32600
                    || service.code() == -32601
                    || service.code() == -32602
                    || service.code() == TaskCapability.MISSING_REQUIRED_CLIENT_CAPABILITY) {
                return "client_error";
            }
            if (service.code() == -32001 || (upstreamProtocolErrors && service.code() == -32603)) {
                return "upstream_error";
            }
        }
        return "internal_error";
    }

    /**
     * Catalog Tasks preserve the existing transport contract. Direct Proxy
     * Tasks re-read their exact persisted authorization just before every
     * outbound attempt, including an OAuth 401 retry.
     */
    private JsonNode invokeAuthorizedTask(
            TaskBinding binding,
            String method,
            ObjectNode forwarded,
            JsonNode localParams,
            GatewayRequest request,
            String serverId)
            throws Exception {
        GatewayRecord gateway = requireGateway(binding.gatewayId());
        if (!directGatewayBinding(binding)) {
            return upstream.invoke(gateway, method, binding.upstreamTaskId(), forwarded, request);
        }
        return upstream.invoke(
                gateway,
                method,
                binding.upstreamTaskId(),
                forwarded,
                request,
                gateway.teamId(),
                () -> requireAuthorized(localParams, request, serverId));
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
        if (!"complete".equals(object.path("resultType").asString(""))) {
            throw new McpServiceException(-32603, "Upstream tasks/get returned invalid resultType");
        }
        validateTaskShape(object, false);
        if (!binding.upstreamTaskId().equals(object.path("taskId").asText())) {
            throw new McpServiceException(-32603, "Upstream taskId changed unexpectedly");
        }
        Instant createdAt = parseTaskInstant(object.path("createdAt").asText());
        Instant lastUpdatedAt = parseTaskInstant(object.path("lastUpdatedAt").asText());
        requireTaskTimestampOrder(createdAt, lastUpdatedAt);
        if (createdAt.toEpochMilli() != binding.createdAt()) {
            throw new McpServiceException(-32603, "Upstream task createdAt changed unexpectedly");
        }
        return object.deepCopy();
    }

    private static void requireCompleteAck(JsonNode value, String method) throws McpServiceException {
        McpResultSemantics.validateMethodResultShape(method, value);
    }

    static void validateTaskShape(ObjectNode task, boolean createResult) throws McpServiceException {
        McpResultSemantics.validateTaskState(task, createResult);
    }

    static void requireTaskTimestampOrder(Instant createdAt, Instant lastUpdatedAt) throws McpServiceException {
        if (lastUpdatedAt.isBefore(createdAt)) {
            throw new McpServiceException(-32603, "Upstream task lastUpdatedAt precedes createdAt");
        }
    }

    public static Instant parseTaskInstant(String value) throws McpServiceException {
        try {
            Instant instant = Instant.parse(value);
            // createdAt/TTL and the compatibility version column still use epoch milliseconds. Validate the shared
            // representable range while preserving the Instant's nanosecond fraction for ordering.
            instant.toEpochMilli();
            return instant;
        } catch (DateTimeParseException | ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:674", e);
            throw new McpServiceException(-32603, "Upstream task timestamp is not representable as epoch milliseconds");
        }
    }

    public static long parseTaskTimestamp(String value) throws McpServiceException {
        return parseTaskInstant(value).toEpochMilli();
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:694", e);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java:721", e);
            return JSON.createObjectNode();
        }
    }
}
