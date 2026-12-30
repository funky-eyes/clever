package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.llm.LlmGuardrailBindings;
import icu.funkye.clever.llm.LlmProtocolGuardrails;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.plugins.PluginExecutionException;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskProxyService;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Opt-in ContextForge-style Direct Proxy for root MCP Tools.
 * No cached Tool or Virtual Server mapping is consulted. The current upstream
 * definition is fetched for each invocation so input schemas and the
 * Mcp-Param header contract remain enforceable rather than trusting arbitrary
 * caller-supplied parameters.
 *
 * Task and input_required results require the separately enabled durable,
 * Gateway-scoped Task and interactive continuation lifecycles.
 */
public final class DirectProxyMcpDispatcher {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_PAGES = 8;
    private static final int MAX_TOOLS = 1_024;
    private final RegistryStore registry;
    private final McpUpstreamClient upstream;
    private final McpAppsPolicy mcpApps;
    private final boolean enabled;
    private final TaskProxyService tasks;
    private final DirectProxyMrtrCoordinator mrtr;
    private final McpSnapshotAccess snapshotAccess;
    private final PluginPipeline plugins;
    private final LlmGuardrailBindings contentBindings;

    public DirectProxyMcpDispatcher(
            RegistryStore registry, McpUpstreamClient upstream, McpAppsPolicy mcpApps, boolean enabled) {
        this(registry, upstream, mcpApps, enabled, null, null);
    }

    public DirectProxyMcpDispatcher(
            RegistryStore registry,
            McpUpstreamClient upstream,
            McpAppsPolicy mcpApps,
            boolean enabled,
            TaskProxyService tasks) {
        this(registry, upstream, mcpApps, enabled, tasks, null);
    }

    public DirectProxyMcpDispatcher(
            RegistryStore registry,
            McpUpstreamClient upstream,
            McpAppsPolicy mcpApps,
            boolean enabled,
            TaskProxyService tasks,
            DirectProxyMrtrCoordinator mrtr) {
        this(registry, upstream, mcpApps, enabled, tasks, mrtr, null);
    }

    public DirectProxyMcpDispatcher(
            RegistryStore registry,
            McpUpstreamClient upstream,
            McpAppsPolicy mcpApps,
            boolean enabled,
            TaskProxyService tasks,
            DirectProxyMrtrCoordinator mrtr,
            McpSnapshotAccess snapshotAccess) {
        this(registry, upstream, mcpApps, enabled, tasks, mrtr, snapshotAccess, PluginPipeline.disabled());
    }

    public DirectProxyMcpDispatcher(
            RegistryStore registry,
            McpUpstreamClient upstream,
            McpAppsPolicy mcpApps,
            boolean enabled,
            TaskProxyService tasks,
            DirectProxyMrtrCoordinator mrtr,
            McpSnapshotAccess snapshotAccess,
            PluginPipeline plugins) {
        this(
                registry,
                upstream,
                mcpApps,
                enabled,
                tasks,
                mrtr,
                snapshotAccess,
                plugins,
                LlmGuardrailBindings.fromSystem());
    }

    DirectProxyMcpDispatcher(
            RegistryStore registry,
            McpUpstreamClient upstream,
            McpAppsPolicy mcpApps,
            boolean enabled,
            TaskProxyService tasks,
            DirectProxyMrtrCoordinator mrtr,
            McpSnapshotAccess snapshotAccess,
            PluginPipeline plugins,
            LlmGuardrailBindings contentBindings) {
        this.registry = registry;
        this.contentBindings = Objects.requireNonNull(contentBindings);
        this.upstream = upstream;
        this.mcpApps = Objects.requireNonNull(mcpApps, "mcpApps");
        this.enabled = enabled;
        this.tasks = tasks;
        this.mrtr = mrtr;
        this.snapshotAccess = snapshotAccess;
        this.plugins = Objects.requireNonNull(plugins, "plugins");
    }

    public boolean tasksSupported() {
        return enabled && tasks != null;
    }

    public boolean selected(GatewayRequest request) throws McpServiceException {
        try {
            return request != null && GatewayDirectProxySelector.selectorId(request) != null;
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:116", invalid);
            throw new McpServiceException(-32602, "Invalid direct-proxy Gateway selector");
        }
    }

    public ArrayNode listTools(GatewayRequest request, boolean scoped) throws Exception {
        return listTools(request, scoped, null);
    }

    public ArrayNode listTools(GatewayRequest request, boolean scoped, McpSnapshotAccess.View view) throws Exception {
        Target target = resolve(request, "tools.read", scoped, view, true);
        return fetchTools(target, request, "tools.read");
    }

    public JsonNode callTool(String name, JsonNode params, GatewayRequest request, boolean scoped) throws Exception {
        return callTool(name, params, request, scoped, null);
    }

    public JsonNode callTool(
            String name, JsonNode params, GatewayRequest request, boolean scoped, McpSnapshotAccess.View view)
            throws Exception {
        if (name == null || name.isBlank() || params == null || !params.isObject()) {
            throw new McpServiceException(-32602, "Direct-proxy tools/call params are invalid");
        }
        JsonNode rawArguments = params.get("arguments");
        if (rawArguments != null && !rawArguments.isObject()) {
            throw new McpServiceException(-32602, "tools/call arguments must be an object");
        }
        // An upstream MRTR requestState is an opaque bearer for an existing interactive
        // round trip. Clever has not bound that state to an authenticated subject,
        // workload, Gateway version and original Tool invocation. Do not forward
        // user-supplied retries (including null or empty fields) until a durable,
        // single-use replay fence exists. Otherwise an attacker could resume an
        // upstream interaction initiated through a different identity or Gateway.
        boolean interactiveRetry = params.has("requestState") || params.has("inputResponses");
        if (interactiveRetry && mrtr == null) {
            throw new McpServiceException(-32601, "Direct-proxy interactive Tool retries are not enabled");
        }
        if (interactiveRetry
                && (!params.path("requestState").isTextual()
                        || !params.path("inputResponses").isObject())) {
            throw new McpServiceException(-32602, "Interactive continuation is unavailable");
        }

        JsonNode extensions = params.path("_meta")
                .path("io.modelcontextprotocol/clientCapabilities")
                .path("extensions");
        if (extensions.isObject() && extensions.has(TaskCapability.EXTENSION_ID)) {
            TaskCapability.require(params);
            if (!tasksSupported()) {
                throw new McpServiceException(-32601, "Direct-proxy asynchronous Tasks are not enabled");
            }
        }

        // Preserve the pre-opt-in tools/call error contract for existing MCP
        // clients while still refusing to dispatch to any cached Tool.
        if (!enabled) {
            throw new McpServiceException(-32601, "Direct-proxy tools/call is not enabled in this release");
        }
        Target target = resolve(request, "tools.execute", scoped, view);
        var contentGuard = LlmProtocolGuardrails.mcp(
                contentBindings, target.metadata().id(), null, target.metadata().teamId(), request.principal());
        JsonNode arguments = rawArguments == null ? JSON.createObjectNode() : rawArguments;
        // A Direct Proxy normally reads the live catalog first. Screen the caller's text
        // before that network operation, and recheck the plugin's exact effective arguments below.
        contentGuard.mcpInput(arguments);
        if (interactiveRetry) contentGuard.mcpInput(params.path("inputResponses"));
        ArrayNode definitions = fetchTools(target, request, "tools.execute");
        ObjectNode definition = null;
        for (JsonNode entry : definitions) {
            if (name.equals(entry.path("name").asText())) {
                definition = (ObjectNode) entry;
                break;
            }
        }
        if (definition == null) throw new McpServiceException(-32601, "Unknown Tool");
        McpHeaderCodec.validateToolCall(definition, arguments, request);
        ObjectNode forwarded = ((ObjectNode) params).deepCopy();
        forwarded.put("name", name);
        forwarded.set("arguments", arguments.deepCopy());
        var policy = view == null ? null : view.snapshot().pluginPolicy();
        if (view != null && policy == null && plugins.hasInstalledPlugins()) {
            throw new SnapshotUnavailableException();
        }
        try {
            arguments = plugins.beforeTool(
                    name,
                    arguments,
                    request.principal(),
                    "",
                    "model",
                    target.metadata().teamId(),
                    policy);
        } catch (PluginExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:205", failure);
            throw RegistryMcpGatewayService.pluginFailure(failure);
        }
        RegistryMcpGatewayService.validateGeneratedToolArguments(definition, arguments, "Direct-proxy");
        if (!arguments.equals(forwarded.path("arguments"))) contentGuard.mcpInput(arguments);
        GatewayRequest trustedHeaders = McpHeaderCodec.prepareModelToolCall(definition, arguments, request);

        check(target, trustedHeaders, "tools.execute");
        if (interactiveRetry) {
            // The original argument hash, owner, credential, Workload, Gateway
            // version and issued input-response methods are all checked
            // before the private upstream state is reconstructed. A consumed
            // state cannot be replayed after an ambiguous network failure.
            forwarded = mrtr.prepareRetry(
                    forwarded,
                    trustedHeaders.principal(),
                    target.metadata().id(),
                    target.metadata().version(),
                    name,
                    System.currentTimeMillis());
        }
        // Continuation ownership is bound to the original client arguments;
        // only apply the current policy transform after that check succeeds.
        forwarded.set("arguments", arguments.deepCopy());
        McpUpstreamClient.PreDispatchAuthorizationCheck beforeAttempt =
                () -> check(target, trustedHeaders, "tools.execute");
        // Never apply the standard OAuth exchange-401 automatic resend to an
        // already-consumed, one-use interactive continuation.
        JsonNode result;
        if (interactiveRetry) {
            ObjectNode continuation = forwarded;
            result = invokeInteractiveAttempt(
                    beforeAttempt,
                    checked -> upstream.invokeSingleAttempt(
                            target.gateway(),
                            "tools/call",
                            name,
                            continuation,
                            trustedHeaders,
                            target.metadata().teamId(),
                            checked));
        } else {
            result = upstream.invoke(
                    target.gateway(),
                    "tools/call",
                    name,
                    forwarded,
                    trustedHeaders,
                    target.metadata().teamId(),
                    beforeAttempt,
                    governanceFastPath(target, trustedHeaders));
        }
        if ("task".equals(result.path("resultType").asString(""))) {
            if (tasksSupported() && TaskCapability.declared(params)) {
                check(target, trustedHeaders, "tools.execute");
                JsonNode bound;
                try {
                    bound = tasks.bindDirectGatewayToolTask(target.gateway(), name, result, params, trustedHeaders);
                } catch (Exception | Error bindFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:264", bindFailure);
                    // A remote task exists but local persistence failed. The
                    // user must never receive its unbound upstream taskId.
                    cancelUnboundTaskBestEffort(target, trustedHeaders, result);
                    throw bindFailure;
                }
                try {
                    // Revoke racing with persistence must remove the local
                    // capability handle before it can ever reach the client.
                    check(target, trustedHeaders, "tools.execute");
                    JsonNode finalResult = plugins.afterTool(
                            name,
                            arguments,
                            bound,
                            request.principal(),
                            "",
                            "model",
                            target.metadata().teamId(),
                            policy);
                    McpResultSemantics.validateResultMeta(finalResult);
                    McpResultSemantics.validateMethodResultShape("tools/call", finalResult);
                    contentGuard.mcpOutput(finalResult);
                    check(target, trustedHeaders, "tools.execute");
                    return finalResult;
                } catch (Exception | Error failed) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:289", failed);
                    try {
                        tasks.discardBoundTaskIfPresent(bound);
                    } catch (Exception ignored) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:294", ignored);
                        // Never mask the authorization failure with cleanup details.
                    }
                    cancelUnboundTaskBestEffort(target, trustedHeaders, result);
                    if (failed instanceof PluginExecutionException pluginFailure) {
                        throw RegistryMcpGatewayService.pluginFailure(pluginFailure);
                    }
                    throw failed;
                }
            }
            // Never return a taskId that the Clever Tasks API cannot resolve.
            cancelUnboundTaskBestEffort(target, trustedHeaders, result);
            throw new McpServiceException(-32603, "Direct-proxy asynchronous Tasks are not enabled");
        }
        // If access was revoked while upstream executed, the side effect
        // cannot be undone, but the result must not cross Clever's boundary.
        check(target, trustedHeaders, "tools.execute");
        if (McpResultSemantics.isInputRequired(result) && mrtr != null) {
            contentGuard.mcpOutput(result);
            ObjectNode publicResult = mrtr.bindInputRequired(
                    result,
                    params,
                    trustedHeaders.principal(),
                    target.metadata().id(),
                    target.metadata().version(),
                    name,
                    System.currentTimeMillis());
            // Never release a freshly bound token if authorization was
            // revoked between upstream response and durable persistence.
            check(target, trustedHeaders, "tools.execute");
            return publicResult;
        }
        if (!"complete".equals(result.path("resultType").asString(""))) {
            throw new McpServiceException(-32603, "Direct-proxy interactive Tool results are not enabled");
        }
        try {
            JsonNode finalResult = plugins.afterTool(
                    name,
                    arguments,
                    result,
                    request.principal(),
                    "",
                    "model",
                    target.metadata().teamId(),
                    policy);
            // A transform cannot create a continuation that bypasses the owner-bound MRTR handle.
            if (!"complete".equals(finalResult.path("resultType").asString(""))) {
                throw new McpServiceException(-32603, "Invalid direct-proxy Tool result transformation");
            }
            McpResultSemantics.validateResultMeta(finalResult);
            McpResultSemantics.validateMethodResultShape("tools/call", finalResult);
            contentGuard.mcpOutput(finalResult);
            check(target, trustedHeaders, "tools.execute");
            return finalResult;
        } catch (PluginExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:348", failure);
            throw RegistryMcpGatewayService.pluginFailure(failure);
        }
    }

    @FunctionalInterface
    interface InteractiveAttempt {
        JsonNode invoke(McpUpstreamClient.PreDispatchAuthorizationCheck check) throws Exception;
    }

    /** Redact remote failures; preserve only known rejections from this attempt's own fence. */
    static JsonNode invokeInteractiveAttempt(
            McpUpstreamClient.PreDispatchAuthorizationCheck check, InteractiveAttempt attempt) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Exception> fenceRejection =
                new java.util.concurrent.atomic.AtomicReference<>();
        McpUpstreamClient.PreDispatchAuthorizationCheck tracked = () -> {
            try {
                check.check();
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:368", failure);
                if (failure instanceof SnapshotUnavailableException
                        || failure instanceof AuthenticationException
                        || (failure instanceof McpServiceException mcp && mcp.code() == -32003)) {
                    fenceRejection.set(failure);
                }
                throw failure;
            }
        };
        try {
            return attempt.invoke(tracked);
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:381", failure);
            if (failure == fenceRejection.get()) throw failure;
            // Upstream error details may include the consumed private requestState.
            throw new McpServiceException(-32001, "Direct-proxy interactive upstream attempt failed");
        }
    }

    private void cancelUnboundTaskBestEffort(Target target, GatewayRequest request, JsonNode result) {
        JsonNode upstreamId = result == null ? null : result.get("taskId");
        if (upstreamId == null || !upstreamId.isTextual() || upstreamId.asText().isBlank()) return;
        try {
            check(target, request, "tools.execute");
            ObjectNode params = JSON.createObjectNode().put("taskId", upstreamId.asText());
            params.putObject("_meta")
                    .putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions")
                    .putObject(TaskCapability.EXTENSION_ID);
            upstream.invoke(
                    target.gateway(),
                    "tasks/cancel",
                    null,
                    params,
                    request,
                    target.metadata().teamId(),
                    () -> check(target, request, "tools.execute"),
                    governanceFastPath(target, request));
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/DirectProxyMcpDispatcher.java:409", ignored);
            // Cleanup must never reveal secrets, task IDs or credentials.
        }
    }

    /**
     * Operate only on locally bound Tasks from this selected Gateway. Exact
     * binding owner, workload, selector and Gateway version are rechecked by
     * TaskProxyService before each remote attempt and after its response.
     */
    public JsonNode getTask(String method, JsonNode params, GatewayRequest request, boolean scoped) throws Exception {
        if (!tasksSupported() || scoped) {
            throw new McpServiceException(-32601, "Direct-proxy Tasks are not enabled");
        }
        TaskCapability.require(params);
        Target target = resolve(request, "tools.execute", scoped);
        TaskBinding binding = tasks.requireAuthorized(params, request, null);
        if (!binding.gatewayId().equals(target.metadata().id())
                || binding.sourceEntityId() != null
                || binding.sourceEntityVersion() == null
                || binding.sourceEntityVersion() != target.metadata().version()) {
            throw new McpServiceException(-32602, "Task not found");
        }
        return switch (method) {
            case "tasks/get" -> tasks.get(params, request, null);
            case "tasks/update" -> tasks.update(params, request, null);
            case "tasks/cancel" -> tasks.cancel(params, request, null);
            default -> throw new McpServiceException(-32601, "Unknown Task method");
        };
    }

    private ArrayNode fetchTools(Target target, GatewayRequest request, String permission) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        DirectProxyCatalogBudget budget = new DirectProxyCatalogBudget();
        Set<String> names = new HashSet<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        for (int pageNumber = 0; pageNumber < MAX_PAGES; pageNumber++) {
            ObjectNode params = JSON.createObjectNode();
            if (cursor != null) params.put("cursor", cursor);
            check(target, request, permission);
            JsonNode response = upstream.invoke(
                    target.gateway(),
                    "tools/list",
                    null,
                    params,
                    request,
                    target.metadata().teamId(),
                    () -> check(target, request, permission),
                    governanceFastPath(target, request));
            // The current registration must still be authorized after remote
            // discovery; never disclose a catalog obtained before revocation.
            check(target, request, permission);
            if (!"complete".equals(response.path("resultType").asString(""))
                    || !response.path("tools").isArray()) {
                throw new McpServiceException(-32603, "Invalid direct-proxy Tool listing");
            }
            for (JsonNode tool : response.path("tools")) {
                if (!tool.isObject()
                        || !tool.path("name").isTextual()
                        || tool.path("name").asText().isBlank()
                        || !tool.path("inputSchema").isObject()
                        || !McpHeaderCodec.validToolDefinition(tool)
                        || !names.add(tool.path("name").asText())) {
                    throw new McpServiceException(-32603, "Invalid or ambiguous direct-proxy Tool definition");
                }
                if (names.size() > MAX_TOOLS) {
                    throw new McpServiceException(-32001, "Direct-proxy Tool catalog exceeds per-request limit");
                }
                budget.include(tool);
                JsonNode extension =
                        McpAppsMetadataNormalizer.normalize(tool.get("extensionMetadata"), tool.get("_meta"));
                if (!mcpApps.enabled() || mcpApps.modelVisible(extension)) {
                    result.add(tool.deepCopy());
                }
            }
            JsonNode next = response.get("nextCursor");
            if (next == null || next.isNull()) return result;
            cursor = DirectProxyCatalogBudget.cursor(next);
            if (!cursors.add(cursor)) {
                throw new McpServiceException(-32603, "Invalid direct-proxy Tool cursor");
            }
        }
        throw new McpServiceException(-32001, "Direct-proxy Tool catalog exceeds per-request pagination limit");
    }

    private Target resolve(GatewayRequest request, String permission, boolean scoped) throws Exception {
        return resolve(request, permission, scoped, null);
    }

    private Target resolve(GatewayRequest request, String permission, boolean scoped, McpSnapshotAccess.View view)
            throws Exception {
        return resolve(request, permission, scoped, view, false);
    }

    private Target resolve(
            GatewayRequest request, String permission, boolean scoped, McpSnapshotAccess.View view, boolean listOnly)
            throws Exception {
        if (!enabled || upstream == null || registry == null) {
            throw new McpServiceException(-32601, "Direct Proxy is disabled");
        }
        if (snapshotAccess != null && view == null) {
            throw new IllegalStateException("Direct-proxy snapshot view is required");
        }
        if (view != null) {
            if (snapshotAccess == null || (!listOnly && (tasks != null || mrtr != null))) {
                throw new McpServiceException(-32003, "Direct-proxy snapshot is unavailable");
            }
            var current = snapshotAccess.current(request, view);
            if (view.snapshot() != current.snapshot()
                    || !view.principal().equals(current.principal())
                    || !view.principal().equals(request.principal())) {
                throw new McpServiceException(-32003, "Direct-proxy authorization changed during invocation");
            }
            String id = GatewayDirectProxySelector.selectorId(request);
            GatewayRecord gateway =
                    id == null ? null : view.snapshot().catalog().getGateway(id).orElse(null);
            GatewayPreviewMetadata metadata = GatewayDirectProxySelector.authorizedSnapshot(
                            request, view.principal(), permission, scoped, gateway)
                    .orElseThrow(() -> new McpServiceException(-32601, "Unknown Tool Gateway"));
            if (!upstream.supportsDirectSnapshotAuthentication(gateway)
                    || view.snapshot().governancePolicy() == null
                    || !view.snapshot().governancePolicy().available()
                    || (!view.snapshot().governancePolicy().globallyEmpty()
                            && (upstream.governanceService() == null
                                    || !upstream.governanceService().localEnabled()))) {
                throw new McpServiceException(-32003, "Direct-proxy snapshot is unavailable");
            }
            return new Target(metadata, gateway, view);
        }
        GatewayPreviewMetadata metadata = GatewayDirectProxySelector.authorized(
                        registry, request, request.principal(), permission, scoped)
                .orElseThrow(() -> new McpServiceException(-32601, "Unknown Tool Gateway"));
        GatewayRecord gateway = registry.getGateway(metadata.id()).orElse(null);
        if (gateway == null || !metadata.equals(GatewayPreviewMetadata.from(gateway))) {
            throw new McpServiceException(-32003, "Direct-proxy Gateway changed during invocation");
        }
        return new Target(metadata, gateway, null);
    }

    private void check(Target target, GatewayRequest request, String permission) throws Exception {
        if (target.view() != null) {
            var current = snapshotAccess.current(request, target.view());
            if (target.view().snapshot() != current.snapshot()
                    || !target.view().principal().equals(current.principal())
                    || !target.view().principal().equals(request.principal())
                    || GatewayDirectProxySelector.authorizedSnapshot(
                                    request, current.principal(), permission, false, target.gateway())
                            .isEmpty()) {
                throw new McpServiceException(-32003, "Direct-proxy Gateway changed during invocation");
            }
            return;
        }
        GatewayPreviewMetadata current =
                registry.getGatewayPreviewMetadata(target.metadata().id()).orElse(null);
        Principal principal = request.principal();
        if (current == null
                || !current.equals(target.metadata())
                || !current.enabled()
                || current.mode() != GatewayMode.DIRECT_PROXY
                || !principal.authenticated()
                || !principal.hasPermission(permission)
                || !PermissionPolicy.can(
                        principal, permission, current.visibility(), current.teamId(), current.ownerId())
                || (principal.workloadIdentity() != null
                        && !principal.workloadIdentity().unrestrictedServers())) {
            throw new McpServiceException(-32003, "Direct-proxy Gateway changed during invocation");
        }
    }

    private McpUpstreamClient.GovernanceFastPath governanceFastPath(Target target, GatewayRequest request) {
        if (target.view() == null) return null;
        return new McpUpstreamClient.GovernanceFastPath(
                target.view().snapshot().governancePolicy(),
                () -> {
                    var current = snapshotAccess.current(request, target.view());
                    if (target.view().snapshot() != current.snapshot()
                            || !target.view().principal().equals(current.principal())) {
                        throw new McpServiceException(-32003, "Direct-proxy authorization changed during invocation");
                    }
                    return current.snapshot().governancePolicy();
                },
                upstream.governanceService() != null
                        && upstream.governanceService().localEnabled());
    }

    private record Target(GatewayPreviewMetadata metadata, GatewayRecord gateway, McpSnapshotAccess.View view) {}
}
