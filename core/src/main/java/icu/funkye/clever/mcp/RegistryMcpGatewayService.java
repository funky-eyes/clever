package icu.funkye.clever.mcp;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AExecutor;
import icu.funkye.clever.a2a.A2AMcpToolDescriptor;
import icu.funkye.clever.a2a.A2ARegistrationFence;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcInvocationException;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.llm.LlmGuardrailBindings;
import icu.funkye.clever.llm.LlmProtocolGuardrails;
import icu.funkye.clever.localcatalog.BoundedJsonSchemaValidator;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolExecutor;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.mcpapps.AppBridgeScopedMcpService;
import icu.funkye.clever.mcpapps.McpAppsMetadataNormalizer;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.AgentInvocationInput;
import icu.funkye.clever.plugins.PluginExecutionException;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.ResourceFetchInput;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskCapability;
import icu.funkye.clever.tasks.TaskProxyService;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Aggregates federated and locally-authored entities into one stateless MCP data plane. */
public final class RegistryMcpGatewayService implements McpGatewayService, AppBridgeScopedMcpService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RegistryMcpGatewayService.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectReader STRICT_A2A_JSON = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final BoundedJsonSchemaValidator LOCAL_SCHEMA_VALIDATOR = new BoundedJsonSchemaValidator();
    private final RegistryStore store;
    private final McpUpstreamClient upstream;
    private final TaskProxyService tasks;
    private final boolean tasksAvailable;
    private final ServerStore serverStore;
    private final ServerRecord serverScope;
    private final LocalCatalogStore localCatalog;
    private final LocalToolExecutor localToolExecutor;
    private final A2AAgentStore a2aAgents;
    private final A2AExecutor a2aExecutor;
    private final GrpcMcpToolProvider grpcTools;
    private final McpAppsPolicy mcpApps;
    private final PluginPipeline plugins;
    private final DirectProxyMcpDispatcher directProxy;
    private final McpSnapshotAccess snapshotAccess;
    private final LlmGuardrailBindings contentBindings;

    public RegistryMcpGatewayService(RegistryStore store, McpUpstreamClient upstream, TaskStore taskStore) {
        this(store, upstream, taskStore, null, null, null, null, null, null);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope) {
        this(store, upstream, taskStore, serverStore, serverScope, null, null, null, null);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor) {
        this(store, upstream, taskStore, serverStore, serverScope, localCatalog, localToolExecutor, null, null);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                PlatformRuntimeMetrics.disabled());
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                null);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                new McpAppsPolicy(false));
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                PluginPipeline.disabled());
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                false);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            boolean directProxyEnabled) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                directProxyEnabled,
                false);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            boolean directProxyEnabled,
            boolean directProxyTasksEnabled) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                directProxyEnabled,
                directProxyTasksEnabled,
                null);
    }

    /**
     * The MRTR coordinator is injected only for an explicitly enabled,
     * encrypted durable store. Every other constructor preserves default-off
     * behavior, including Virtual Server and AppBridge routes.
     */
    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            boolean directProxyEnabled,
            boolean directProxyTasksEnabled,
            DirectProxyMrtrCoordinator mrtrCoordinator) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                directProxyEnabled,
                directProxyTasksEnabled,
                mrtrCoordinator,
                null);
    }

    public RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            boolean directProxyEnabled,
            boolean directProxyTasksEnabled,
            DirectProxyMrtrCoordinator mrtrCoordinator,
            McpSnapshotAccess snapshotAccess) {
        this(
                store,
                upstream,
                taskStore,
                serverStore,
                serverScope,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                directProxyEnabled,
                directProxyTasksEnabled,
                mrtrCoordinator,
                snapshotAccess,
                LlmGuardrailBindings.fromSystem());
    }

    RegistryMcpGatewayService(
            RegistryStore store,
            McpUpstreamClient upstream,
            TaskStore taskStore,
            ServerStore serverStore,
            ServerRecord serverScope,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            boolean directProxyEnabled,
            boolean directProxyTasksEnabled,
            DirectProxyMrtrCoordinator mrtrCoordinator,
            McpSnapshotAccess snapshotAccess,
            LlmGuardrailBindings contentBindings) {
        this.store = store;
        this.contentBindings = java.util.Objects.requireNonNull(contentBindings);
        this.snapshotAccess = snapshotAccess;
        this.upstream = upstream;
        this.tasks = new TaskProxyService(store, taskStore, upstream, serverStore, metrics);
        this.tasksAvailable = taskStore.available();
        this.serverStore = serverStore;
        this.serverScope = serverScope;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.grpcTools = grpcTools;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.directProxy = new DirectProxyMcpDispatcher(
                store,
                upstream,
                mcpApps,
                directProxyEnabled,
                directProxyTasksEnabled && tasksAvailable ? tasks : null,
                mrtrCoordinator,
                snapshotAccess,
                plugins,
                contentBindings);
    }

    @Override
    public void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        try {
            plugins.beforeMcp(method, notification, request.principal(), serverScopeId(), "app");
        } catch (PluginExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:401", failure);
            throw pluginFailure(failure);
        }
    }

    @Override
    public void validateAppResourceAccess(String uri, GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        requirePermission(request.principal(), "resources.read");
        resolveAppResource(uri, request);
        ResourceFetchInput input;
        try {
            input = plugins.beforeResource(uri, JSON.createObjectNode(), request.principal(), serverScopeId(), "app");
        } catch (PluginExecutionException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:416", failure);
            throw pluginFailure(failure);
        }
        if (!input.uri().equals(uri)) {
            // AppBridge sessions are bound to one exact ui:// identity. A transform is valid for ordinary MCP reads,
            // but allowing it here would silently move an already-authorized View/session to another resource.
            throw new McpServiceException(-32003, "AppBridge resource identity changed by plugin policy");
        }
    }

    @Override
    public ObjectNode capabilities() {
        ObjectNode capabilities = JSON.createObjectNode();
        if (serverScope == null
                || !serverScope.toolIds().isEmpty()
                || !serverScope.a2aAgentIds().isEmpty()
                || !serverScope.grpcServiceIds().isEmpty()) {
            capabilities.putObject("tools").put("listChanged", true);
        }
        // Tasks are a server-level protocol capability, not a property of the current tools catalog.
        // Actual task operations still re-authorize the bound Tool and Virtual Server on every request.
        if (tasksAvailable) {
            capabilities.withObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        }
        boolean resourceListChanges =
                serverScope == null || !serverScope.resourceIds().isEmpty();
        if (resourceListChanges || (mcpApps.enabled() && !serverScope.toolIds().isEmpty())) {
            // MCP Apps permits UI-only resources to be omitted from resources/list and discovered exclusively through
            // Tool _meta.ui.resourceUri. Such a Server supports resources/read, but its empty resources/list has no
            // catalog to invalidate, so listChanged is advertised only for an actual resource list.
            ObjectNode resources = capabilities.putObject("resources");
            if (resourceListChanges) resources.put("listChanged", true);
        }
        if (serverScope == null || !serverScope.promptIds().isEmpty()) {
            capabilities.putObject("prompts").put("listChanged", true);
        }
        return capabilities;
    }

    @Override
    public ObjectNode capabilities(GatewayRequest request) {
        // A selected Direct Proxy Gateway is a Tool-only protocol surface.
        // Never advertise local Tasks, prompts or resources for its selector.
        if (request != null
                && !request.headerValues(GatewayDirectProxySelector.HEADER).isEmpty()) {
            ObjectNode selected = JSON.createObjectNode();
            selected.putObject("tools").put("listChanged", true);
            if (serverScope == null && directProxy.tasksSupported()) {
                selected.withObject("extensions").putObject(TaskCapability.EXTENSION_ID);
            }
            return selected;
        }
        ObjectNode capabilities = capabilities();
        Principal principal = request == null ? null : request.principal();
        if (mcpApps.enabled()
                && principal != null
                && principal.authenticated()
                && principal.hasPermission("resources.read")) {
            capabilities.withObject("extensions").set(McpAppsPolicy.EXTENSION_ID, mcpApps.capability());
        }
        return capabilities;
    }

    @Override
    public ArrayNode listTools(GatewayRequest request) throws Exception {
        return listTools(request, null);
    }

    @Override
    public ArrayNode listTools(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (snapshotAccess != null && directProxy.selected(request)) {
            return directProxy.listTools(request, serverScope != null, checkedInitialView(request, initialView));
        }
        if (snapshotAccess != null) return listSnapshotTools(request, initialView);
        if (initialView != null) throw new IllegalStateException("Snapshot service is unavailable");
        ArrayNode result = JSON.createArrayNode();
        if (directProxy.selected(request)) {
            // Gateway-level RBAC can grant tools.read within one team even
            // when the caller has no global tools.read permission.
            return directProxy.listTools(request, serverScope != null);
        }
        requirePermission(request.principal(), "tools.read");
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        for (ToolRecord tool : store.listTools()) {
            if (!tool.enabled()) continue;
            if (!gatewayAllows(enabledGateways, tool.gatewayId(), request.principal(), "tools.read")) continue;
            if (!inServer(tool.id(), EntityKind.TOOL)) continue;
            if (!PermissionPolicy.can(
                    request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
            ObjectNode node = toolJson(tool);
            if (!modelVisible(node.path("extensionMetadata"))) continue;
            if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
        }
        if (localCatalog != null) {
            for (LocalToolRecord tool : localCatalog.listTools(false)) {
                if (!inServer(tool.id(), EntityKind.TOOL)) continue;
                if (!PermissionPolicy.can(
                        request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
                ObjectNode node = toolJson(tool);
                if (!modelVisible(node.path("extensionMetadata"))) continue;
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        if (a2aAgents != null && request.principal().hasPermission("a2a.read")) {
            for (A2AAgentRecord agent : a2aAgents.list(false)) {
                if (!inServer(agent.id(), EntityKind.A2A)) continue;
                if (!PermissionPolicy.can(
                        request.principal(), "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId())) continue;
                ObjectNode node = a2aToolJson(agent);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        if (grpcTools != null && request.principal().hasPermission("grpc.read")) {
            for (GrpcMcpToolProvider.Binding binding : grpcTools.list(request.principal())) {
                if (!inServer(binding.service().id(), EntityKind.GRPC)) continue;
                ObjectNode node = grpcTools.toolJson(binding);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        return withoutAmbiguous(result, "name");
    }

    private ArrayNode listSnapshotTools(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (directProxy.selected(request)) {
            throw new IllegalStateException("Direct Proxy snapshot dispatch is not implemented");
        }
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        Principal principal = view.principal();
        requirePermission(principal, "tools.read");
        var catalog = view.snapshot().catalog();
        var discovery = catalog.discovery();
        ServerRecord server = snapshotServer(view, principal);
        Map<String, GatewayRecord> gateways = new java.util.LinkedHashMap<>();
        for (GatewayRecord gateway : catalog.listGateways()) {
            if (gateway.enabled() && gateway.mode() == GatewayMode.CATALOG) gateways.put(gateway.id(), gateway);
        }
        ArrayNode result = JSON.createArrayNode();
        for (ToolRecord tool : catalog.listTools(false)) {
            if (!gatewayAllows(gateways, tool.gatewayId(), principal, "tools.read")) continue;
            if (server != null && !server.toolIds().contains(tool.id())) continue;
            if (!PermissionPolicy.can(principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId()))
                continue;
            ObjectNode node = toolJson(tool);
            if (modelVisible(node.path("extensionMetadata")) && McpHeaderCodec.validToolDefinition(node))
                result.add(node);
        }
        if (localCatalog != null) {
            for (var tool : discovery.localTools()) {
                if (server != null && !server.toolIds().contains(tool.id())) continue;
                if (!PermissionPolicy.can(principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId()))
                    continue;
                ObjectNode node = toolJson(tool);
                if (modelVisible(node.path("extensionMetadata")) && McpHeaderCodec.validToolDefinition(node))
                    result.add(node);
            }
        }
        if (a2aAgents != null && principal.hasPermission("a2a.read")) {
            for (A2AAgentRecord agent : discovery.agents()) {
                if (server != null && !server.a2aAgentIds().contains(agent.id())) continue;
                if (!PermissionPolicy.can(principal, "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId()))
                    continue;
                ObjectNode node = a2aToolJson(agent);
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        if (grpcTools != null && principal.hasPermission("grpc.read")) {
            var discoveries = discovery.discoveries();
            java.util.Set<String> names = new java.util.HashSet<>();
            int count = 0;
            for (var service : discovery.services()) {
                if (server != null && !server.grpcServiceIds().contains(service.id())) continue;
                if (!PermissionPolicy.can(
                        principal, "grpc.read", service.visibility(), service.teamId(), service.ownerId())) continue;
                var data = discoveries.get(service.id());
                if (data == null || !data.reachable() || data.configVersion() != service.version()) continue;
                for (var method : data.methods()) {
                    if (method.clientStreaming() || method.serverStreaming()) continue;
                    if (++count > 4096)
                        throw new IllegalStateException("gRPC MCP tool catalog exceeds the bounded method limit");
                    String name = GrpcMcpToolProvider.toolName(service, method);
                    if (!names.add(name)) throw new IllegalStateException("gRPC MCP tool name collision");
                    ObjectNode node = grpcTools.toolJson(new GrpcMcpToolProvider.Binding(service, data, method, name));
                    if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
                }
            }
        }
        // The list may be expensive to construct. Never return an expired or
        // superseded catalog/identity snapshot after a refresh or revocation.
        McpSnapshotAccess.View current = snapshotAccess.current(request);
        if (view.snapshot() != current.snapshot() || !principal.equals(current.principal())) {
            throw new McpServiceException(-32003, "Caller snapshot changed during request");
        }
        requirePermission(current.principal(), "tools.read");
        snapshotServer(current, current.principal());
        return withoutAmbiguous(result, "name");
    }

    private ServerRecord snapshotServer(McpSnapshotAccess.View view, Principal principal) throws McpServiceException {
        if (serverScope == null) {
            if (principal.workloadIdentity() != null
                    && !principal.workloadIdentity().unrestrictedServers())
                throw new McpServiceException(-32003, "Virtual Server access is required");
            return null;
        }
        ServerRecord current = view.snapshot().catalog().discovery().servers().get(serverScope.id());
        if (current != null
                && current.enabled()
                && principal.authenticated()
                && (!PermissionPolicy.can(
                                principal, "servers.use", current.visibility(), current.teamId(), current.ownerId())
                        || (principal.workloadIdentity() != null
                                && !principal.workloadIdentity().allowsServer(current.id())))) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
        }
        if (current == null
                || !current.enabled()
                || !PermissionPolicy.can(
                        principal, "servers.use", current.visibility(), current.teamId(), current.ownerId())
                || (principal.workloadIdentity() != null
                        && !principal.workloadIdentity().allowsServer(current.id()))) {
            throw new McpServiceException(-32003, "Virtual Server is unavailable");
        }
        return current;
    }

    @Override
    public ArrayNode listAppTools(GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        ArrayNode result = JSON.createArrayNode();
        requirePermission(request.principal(), "tools.read");
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        for (ToolRecord tool : store.listTools()) {
            if (!tool.enabled()) continue;
            if (!gatewayAllows(enabledGateways, tool.gatewayId(), request.principal(), "tools.read")
                    || !gatewayAllows(enabledGateways, tool.gatewayId(), request.principal(), "tools.execute"))
                continue;
            if (!inServer(tool.id(), EntityKind.TOOL)) continue;
            if (!PermissionPolicy.can(
                    request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
            if (!PermissionPolicy.can(
                    request.principal(), "tools.execute", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
            ObjectNode node = toolJson(tool);
            if (!audienceVisible(ToolAudience.APP, node.path("extensionMetadata"))) continue;
            if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
        }
        if (localCatalog != null) {
            for (LocalToolRecord tool : localCatalog.listTools(false)) {
                if (!inServer(tool.id(), EntityKind.TOOL)) continue;
                if (!PermissionPolicy.can(
                        request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
                if (!PermissionPolicy.can(
                        request.principal(), "tools.execute", tool.visibility(), tool.teamId(), tool.ownerId()))
                    continue;
                ObjectNode node = toolJson(tool);
                if (!audienceVisible(ToolAudience.APP, node.path("extensionMetadata"))) continue;
                if (McpHeaderCodec.validToolDefinition(node)) result.add(node);
            }
        }
        return withoutAmbiguous(result, "name");
    }

    @Override
    public ArrayNode listResources(GatewayRequest request) throws Exception {
        if (snapshotAccess != null) throw new IllegalStateException("Resource snapshot view is required");
        ArrayNode result = JSON.createArrayNode();
        requirePermission(request.principal(), "resources.read");
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        for (ResourceRecord resource : store.listResources()) {
            if (!resource.enabled()) continue;
            if (!gatewayAllows(enabledGateways, resource.gatewayId(), request.principal(), "resources.read")) continue;
            if (!inServer(resource.id(), EntityKind.RESOURCE)) continue;
            if (PermissionPolicy.can(
                    request.principal(),
                    "resources.read",
                    resource.visibility(),
                    resource.teamId(),
                    resource.ownerId())) {
                result.add(resourceJson(resource));
            }
        }
        if (localCatalog != null) {
            for (LocalResourceRecord resource : localCatalog.listResources(false)) {
                if (!inServer(resource.id(), EntityKind.RESOURCE)) continue;
                if (PermissionPolicy.can(
                        request.principal(),
                        "resources.read",
                        resource.visibility(),
                        resource.teamId(),
                        resource.ownerId())) {
                    result.add(resourceJson(resource));
                }
            }
        }
        return withoutAmbiguous(result, "uri");
    }

    @Override
    public ArrayNode listResources(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView == null) {
            if (snapshotAccess != null) throw new IllegalStateException("Resource snapshot view is required");
            return listResources(request);
        }
        if (snapshotAccess == null || directProxy.selected(request)) {
            throw new IllegalStateException("Resource snapshot service is unavailable");
        }
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        Principal principal = view.principal();
        requirePermission(principal, "resources.read");
        ServerRecord server = snapshotServer(view, principal);
        var catalog = view.snapshot().resourcesAndPrompts();
        if (catalog == null || catalog.hasLocalCatalog() != (localCatalog != null)) {
            throw new IllegalStateException("Resource snapshot capability is unavailable");
        }
        ArrayNode result = JSON.createArrayNode();
        for (ResourceRecord resource : catalog.listResources(false)) {
            if (!gatewayAllowsForView(view, Map.of(), resource.gatewayId(), principal, "resources.read")) continue;
            if (server != null && !server.resourceIds().contains(resource.id())) continue;
            if (PermissionPolicy.can(
                    principal, "resources.read", resource.visibility(), resource.teamId(), resource.ownerId())) {
                result.add(resourceJson(resource));
            }
        }
        if (localCatalog != null) {
            for (LocalResourceRecord resource : catalog.listLocalResources(false)) {
                if (server != null && !server.resourceIds().contains(resource.id())) continue;
                if (PermissionPolicy.can(
                        principal, "resources.read", resource.visibility(), resource.teamId(), resource.ownerId())) {
                    result.add(resourceJson(resource));
                }
            }
        }
        ArrayNode visible = withoutAmbiguous(result, "uri");
        checkSnapshotListCompletion(request, view, "resources.read");
        return visible;
    }

    @Override
    public ArrayNode listPrompts(GatewayRequest request) throws Exception {
        if (snapshotAccess != null) throw new IllegalStateException("Prompt snapshot view is required");
        ArrayNode result = JSON.createArrayNode();
        requirePermission(request.principal(), "prompts.read");
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        for (PromptRecord prompt : store.listPrompts()) {
            if (!prompt.enabled()) continue;
            if (!gatewayAllows(enabledGateways, prompt.gatewayId(), request.principal(), "prompts.read")) continue;
            if (!inServer(prompt.id(), EntityKind.PROMPT)) continue;
            if (PermissionPolicy.can(
                    request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                result.add(promptJson(prompt));
            }
        }
        if (localCatalog != null) {
            for (LocalPromptRecord prompt : localCatalog.listPrompts(false)) {
                if (!inServer(prompt.id(), EntityKind.PROMPT)) continue;
                if (PermissionPolicy.can(
                        request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                    result.add(promptJson(prompt));
                }
            }
        }
        return withoutAmbiguous(result, "name");
    }

    @Override
    public ArrayNode listPrompts(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView == null) {
            if (snapshotAccess != null) throw new IllegalStateException("Prompt snapshot view is required");
            return listPrompts(request);
        }
        if (snapshotAccess == null || directProxy.selected(request)) {
            throw new IllegalStateException("Prompt snapshot service is unavailable");
        }
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        Principal principal = view.principal();
        requirePermission(principal, "prompts.read");
        ServerRecord server = snapshotServer(view, principal);
        var catalog = view.snapshot().resourcesAndPrompts();
        if (catalog == null || catalog.hasLocalCatalog() != (localCatalog != null)) {
            throw new IllegalStateException("Prompt snapshot capability is unavailable");
        }
        ArrayNode result = JSON.createArrayNode();
        for (PromptRecord prompt : catalog.listPrompts(false)) {
            if (!gatewayAllowsForView(view, Map.of(), prompt.gatewayId(), principal, "prompts.read")) continue;
            if (server != null && !server.promptIds().contains(prompt.id())) continue;
            if (PermissionPolicy.can(
                    principal, "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                result.add(promptJson(prompt));
            }
        }
        if (localCatalog != null) {
            for (LocalPromptRecord prompt : catalog.listLocalPrompts(false)) {
                if (server != null && !server.promptIds().contains(prompt.id())) continue;
                if (PermissionPolicy.can(
                        principal, "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                    result.add(promptJson(prompt));
                }
            }
        }
        ArrayNode visible = withoutAmbiguous(result, "name");
        checkSnapshotListCompletion(request, view, "prompts.read");
        return visible;
    }

    private void checkSnapshotListCompletion(GatewayRequest request, McpSnapshotAccess.View view, String permission)
            throws Exception {
        McpSnapshotAccess.View current = snapshotAccess.current(request);
        if (view.snapshot() != current.snapshot() || !view.principal().equals(current.principal())) {
            throw new McpServiceException(-32003, "Caller snapshot changed during request");
        }
        requirePermission(current.principal(), permission);
        snapshotServer(current, current.principal());
    }

    @Override
    public ArrayNode listResourceTemplates(GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (snapshotAccess == null) return McpGatewayService.super.listResourceTemplates(request, initialView);
        if (initialView == null) throw new IllegalStateException("Resource template snapshot view is required");
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        requirePermission(view.principal(), "resources.read");
        snapshotServer(view, view.principal());
        ArrayNode result = McpGatewayService.super.listResourceTemplates(request);
        checkSnapshotListCompletion(request, view, "resources.read");
        return result;
    }

    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        return callToolForAudience(name, params, request, ToolAudience.MODEL);
    }

    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView == null) return callTool(name, params, request);
        if (snapshotAccess == null) throw new IllegalStateException("Snapshot service is unavailable");
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        return callToolForAudience(name, params, request, ToolAudience.MODEL, view);
    }

    private McpSnapshotAccess.View checkedInitialView(GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        McpSnapshotAccess.View current = snapshotAccess.current(request, initialView);
        if (initialView == null) return current;
        // Reject a generation change rather than mixing authorization used by the handler's
        // plugin hooks with different catalog data. Calling current also rejects expired views.
        if (initialView.snapshot() != current.snapshot()
                || !initialView.principal().equals(current.principal())
                || !request.principal().equals(initialView.principal())) {
            throw new McpServiceException(-32003, "Caller snapshot changed during request");
        }
        return initialView;
    }

    @Override
    public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        return callToolForAudience(name, params, request, ToolAudience.APP);
    }

    private JsonNode callToolForAudience(String name, JsonNode params, GatewayRequest request, ToolAudience audience)
            throws Exception {
        McpSnapshotAccess.View view = snapshotAccess == null ? null : snapshotAccess.current(request);
        GatewayRequest authenticated = view == null ? request : request.withPrincipal(view.principal());
        return callToolForAudience(name, params, authenticated, audience, view);
    }

    private JsonNode callToolForAudience(
            String name, JsonNode params, GatewayRequest request, ToolAudience audience, McpSnapshotAccess.View view)
            throws Exception {
        // A selected Gateway has no persistent Tool snapshot: resolve and
        // validate its current upstream schema, then invoke with a fresh
        // version-bound permission fence at each HTTP send/retry.
        if (directProxy.selected(request)) {
            if (audience != ToolAudience.MODEL) {
                throw new McpServiceException(-32601, "Direct Proxy is unavailable to MCP Apps");
            }
            return directProxy.callTool(name, params, request, serverScope != null, view);
        }
        requirePermission(request.principal(), "tools.execute");
        if (audience == ToolAudience.APP) requirePermission(request.principal(), "tools.read");
        ServerRecord activeServer = view == null ? serverScope : snapshotServer(view, request.principal());
        Map<String, GatewayRecord> enabledGateways = view == null ? enabledGateways() : Map.of();
        List<ToolRecord> federated = (view == null
                        ? store.findToolsByName(name)
                        : view.snapshot().catalog().findToolsByName(name))
                .stream()
                        .filter(ToolRecord::enabled)
                        .filter(value -> gatewayAllowsForView(
                                view, enabledGateways, value.gatewayId(), request.principal(), "tools.execute"))
                        .filter(value -> audience != ToolAudience.APP
                                || gatewayAllowsForView(
                                        view, enabledGateways, value.gatewayId(), request.principal(), "tools.read"))
                        .filter(value ->
                                activeServer == null || activeServer.toolIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                request.principal(),
                                "tools.execute",
                                value.visibility(),
                                value.teamId(),
                                value.ownerId()))
                        .filter(value -> audience != ToolAudience.APP
                                || PermissionPolicy.can(
                                        request.principal(),
                                        "tools.read",
                                        value.visibility(),
                                        value.teamId(),
                                        value.ownerId()))
                        .filter(value -> audienceVisible(audience, federatedExtensionMetadata(value)))
                        .toList();
        Optional<LocalToolRecord> local = localCatalog == null
                ? Optional.empty()
                : (view == null
                                ? localCatalog.findToolByName(name)
                                : view.snapshot().catalog().discovery().localToolsNamed(name).stream()
                                        .findFirst())
                        .filter(LocalToolRecord::enabled)
                        .filter(value ->
                                activeServer == null || activeServer.toolIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                request.principal(),
                                "tools.execute",
                                value.visibility(),
                                value.teamId(),
                                value.ownerId()))
                        .filter(value -> audience != ToolAudience.APP
                                || PermissionPolicy.can(
                                        request.principal(),
                                        "tools.read",
                                        value.visibility(),
                                        value.teamId(),
                                        value.ownerId()))
                        .filter(value -> audienceVisible(audience, value.extensionMetadata()));
        Optional<A2AAgentRecord> a2a = Optional.empty();
        if (audience == ToolAudience.MODEL
                && a2aAgents != null
                && name != null
                && name.startsWith("a2a_")
                && request.principal().hasPermission("a2a.invoke")) {
            String agentName = name.substring("a2a_".length());
            a2a = (view == null
                            ? a2aAgents.findByName(agentName)
                            : view.snapshot().catalog().discovery().agentsNamed(agentName).stream()
                                    .findFirst())
                    .filter(A2AAgentRecord::enabled)
                    .filter(value ->
                            activeServer == null || activeServer.a2aAgentIds().contains(value.id()))
                    .filter(value -> PermissionPolicy.can(
                            request.principal(), "a2a.invoke", value.visibility(), value.teamId(), value.ownerId()));
        }
        List<GrpcMcpToolProvider.Binding> grpcCandidates = audience != ToolAudience.MODEL || grpcTools == null
                ? List.of()
                : (view == null
                                ? grpcTools.findForInvoke(name, request.principal()).stream()
                                        .toList()
                                : snapshotGrpcMatches(view, name, request.principal()))
                        .stream()
                                .filter(value -> activeServer == null
                                        || activeServer
                                                .grpcServiceIds()
                                                .contains(value.service().id()))
                                .toList();
        Optional<GrpcMcpToolProvider.Binding> grpc = grpcCandidates.stream().findFirst();
        requireExactlyOne(
                federated.size() + (local.isPresent() ? 1 : 0) + (a2a.isPresent() ? 1 : 0) + grpcCandidates.size(),
                "tool",
                name);
        // Capture the Gateway version from the same authorized registry snapshot
        // used for target selection; the execution method receives it explicitly.
        GatewayRecord authorizedGateway = federated.isEmpty()
                ? null
                : view == null
                        ? enabledGateways.get(federated.getFirst().gatewayId())
                        : view.snapshot()
                                .catalog()
                                .getGateway(federated.getFirst().gatewayId())
                                .orElse(null);
        // MCP allows omitting arguments, but any explicitly supplied arguments must be
        // an object. Enforce this at the shared service boundary as well as the HTTP
        // parser: AppBridge and internal callers do not use McpRequestValidator.
        if (params == null || !params.isObject()) {
            throw new McpServiceException(-32602, "tools/call params must be an object");
        }
        JsonNode arguments = params.get("arguments");
        if (arguments == null) {
            arguments = JSON.createObjectNode();
        } else if (!arguments.isObject()) {
            throw new McpServiceException(-32602, "tools/call arguments must be an object");
        }
        if (audience == ToolAudience.MODEL) {
            ObjectNode definition = grpc.isPresent()
                    ? grpcTools.toolJson(grpc.get())
                    : a2a.isPresent()
                            ? a2aToolJson(a2a.get())
                            : local.isPresent() ? toolJson(local.get()) : toolJson(federated.getFirst());
            // Validate the wire pair before TOOL_PRE_INVOKE. Policy is allowed to transform arguments, but it must
            // not turn an originally inconsistent client body/header pair into an apparently trusted request.
            McpHeaderCodec.validateToolCall(definition, arguments, request);
        }
        String audienceName = audience.name().toLowerCase(java.util.Locale.ROOT);
        String activeTeamId = toolBindingTeamId(federated, local, a2a, grpc);
        var contentGuard = LlmProtocolGuardrails.mcp(
                contentBindings,
                authorizedGateway == null ? null : authorizedGateway.id(),
                activeServer == null ? null : activeServer.id(),
                activeTeamId,
                request.principal());
        var initialPluginPolicy = pluginPolicy(view);
        try {
            arguments = plugins.beforeTool(
                    name,
                    arguments,
                    request.principal(),
                    serverScopeId(),
                    audienceName,
                    activeTeamId,
                    initialPluginPolicy);
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1020", e);
            throw pluginFailure(e);
        }

        final JsonNode effectiveArguments = arguments;
        final Optional<A2AAgentRecord> resolvedA2a = a2a;
        final boolean[] previousAttemptCompleted = {false};
        JsonNode result;
        try {
            result = ToolRetryExecutor.execute(
                    () -> {
                        if (snapshotAccess != null && previousAttemptCompleted[0]) {
                            try {
                                requireCurrentToolForResult(
                                        name,
                                        request,
                                        audienceName,
                                        grpc,
                                        resolvedA2a,
                                        local,
                                        federated,
                                        authorizedGateway,
                                        activeServer,
                                        initialPluginPolicy,
                                        view);
                            } catch (Exception failure) {
                                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1047",
                                        failure);
                                throw previousToolAttemptWithheld(!federated.isEmpty(), false);
                            }
                        }
                        try {
                            JsonNode attempt = invokeToolAttempt(
                                    name,
                                    params,
                                    effectiveArguments,
                                    request,
                                    audienceName,
                                    grpc,
                                    resolvedA2a,
                                    local,
                                    federated,
                                    authorizedGateway,
                                    activeServer,
                                    initialPluginPolicy,
                                    view,
                                    contentGuard);
                            previousAttemptCompleted[0] = true;
                            return attempt;
                        } catch (Exception failure) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1071",
                                    failure);
                            if (snapshotAccess != null && previousAttemptCompleted[0]) {
                                // A previous result was observed; the current attempt may already have sent bytes.
                                throw previousToolAttemptWithheld(!federated.isEmpty(), true);
                            }
                            throw failure;
                        }
                    },
                    (attemptResult, retriesPerformed) -> {
                        try {
                            if (snapshotAccess != null) {
                                requireCurrentToolForResult(
                                        name,
                                        request,
                                        audienceName,
                                        grpc,
                                        resolvedA2a,
                                        local,
                                        federated,
                                        authorizedGateway,
                                        activeServer,
                                        initialPluginPolicy,
                                        view);
                            }
                            return plugins.retryAfterTool(
                                    name,
                                    effectiveArguments,
                                    attemptResult,
                                    request.principal(),
                                    serverScopeId(),
                                    audienceName,
                                    activeTeamId,
                                    retriesPerformed,
                                    currentPluginPolicy(request, initialPluginPolicy, view));
                        } catch (Exception failure) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1108",
                                    failure);
                            if (snapshotAccess != null) throw completedToolResultWithheld(!federated.isEmpty());
                            if (failure instanceof PluginExecutionException pluginFailure)
                                throw pluginFailure(pluginFailure);
                            throw failure;
                        }
                    });
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1118", failure);
            if (snapshotAccess != null && previousAttemptCompleted[0]) {
                if (failure instanceof McpServiceException mcp
                        && mcp.data() != null
                        && mcp.data().path("retryable").isBoolean()
                        && !mcp.data().path("retryable").asBoolean()) throw mcp;
                // Retry delay interruption and invalid retry directives occur after an
                // observed attempt but before another invocation. ToolRetryExecutor
                // restores the interrupt flag before it propagates InterruptedException.
                throw previousToolAttemptWithheld(!federated.isEmpty(), false);
            }
            throw failure;
        }
        if (!federated.isEmpty()) {
            try {
                result = tasks.bindToolResultIfTask(federated.getFirst(), result, request, serverScopeId());
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1136", failure);
                if (snapshotAccess != null) throw taskBindingOutcomeUnknown();
                throw failure;
            }
        }
        try {
            JsonNode finalResult = plugins.afterTool(
                    name,
                    arguments,
                    result,
                    request.principal(),
                    serverScopeId(),
                    audienceName,
                    activeTeamId,
                    currentPluginPolicy(request, initialPluginPolicy, view));
            if (grpc.isPresent()) {
                validateGeneratedToolOutput(grpc.get().method().outputSchema(), finalResult, "gRPC");
            } else if (local.isPresent()) {
                validateLocalToolOutput(local.get(), finalResult);
            } else if (!federated.isEmpty()) {
                validateFederatedToolOutput(federated.getFirst(), result, finalResult);
            }
            // A federated CreateTaskResult is durably bound before post-invoke policy so plugins only ever see the
            // Clever-owned opaque task id. Validate the complete wire-visible result before returning from the
            // service; otherwise the outer handler could reject a malformed plugin transform after persistence,
            // leaving a task binding that the client never successfully received.
            McpResultSemantics.validateResultMeta(finalResult);
            McpResultSemantics.validateMethodResultShape("tools/call", finalResult);
            contentGuard.mcpOutput(finalResult);
            if (snapshotAccess != null) {
                requireCurrentToolForResult(
                        name,
                        request,
                        audienceName,
                        grpc,
                        resolvedA2a,
                        local,
                        federated,
                        authorizedGateway,
                        activeServer,
                        initialPluginPolicy,
                        view);
            }
            return finalResult;
        } catch (Exception | Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1181", failure);
            try {
                tasks.discardBoundTaskIfPresent(result, request);
            } catch (Exception cleanupFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1186", cleanupFailure);
                failure.addSuppressed(cleanupFailure);
            }
            if (failure instanceof McpServiceException rejected
                    && rejected.data() != null
                    && "output".equals(rejected.data().path("phase").asString(""))
                    && Set.of("guardrail_blocked", "guardrail_unavailable")
                            .contains(rejected.data().path("code").asString(""))) throw rejected;
            if (failure instanceof Exception && snapshotAccess != null) {
                throw completedToolResultWithheld(!federated.isEmpty());
            }
            if (failure instanceof PluginExecutionException pluginFailure) {
                throw pluginFailure(pluginFailure);
            }
            if (failure instanceof Exception exception) {
                throw exception;
            }
            throw failure;
        }
    }

    private void requireCurrentToolForResult(
            String name,
            GatewayRequest request,
            String audienceName,
            Optional<GrpcMcpToolProvider.Binding> grpc,
            Optional<A2AAgentRecord> a2a,
            Optional<LocalToolRecord> local,
            List<ToolRecord> federated,
            GatewayRecord authorizedGateway,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy,
            McpSnapshotAccess.View initialView)
            throws Exception {
        // The checks below describe one result boundary and must use one coherent,
        // freshly authenticated generation. Dispatch still has its own fresh fence.
        var current = snapshotAccess.current(request, initialView);
        requireSnapshotInvocation(
                current, name, request, audienceName, grpc, a2a, local, authorizedServer, initialPluginPolicy);
        if (!federated.isEmpty()) {
            requireCurrentFederatedToolSnapshot(
                    current,
                    federated.getFirst(),
                    authorizedGateway,
                    request,
                    audienceName,
                    authorizedServer,
                    initialPluginPolicy);
        }
    }

    private static McpServiceException completedToolResultWithheld(boolean federated) {
        ObjectNode data = JSON.createObjectNode();
        data.put("attempt_completed", true);
        if (federated) {
            data.put("dispatched", true);
            data.put("response_received", true);
        }
        data.put("result_withheld", true);
        data.put("retryable", false);
        return new McpServiceException(
                -32003, "Tool result withheld after invocation. Do not retry automatically.", data);
    }

    private static McpServiceException previousToolAttemptWithheld(boolean federated, boolean latestUnknown) {
        ObjectNode data = JSON.createObjectNode();
        data.put("prior_attempt_completed", true);
        if (federated) {
            data.put("dispatched", true);
            data.put("prior_response_received", true);
        }
        data.put("latest_attempt_outcome", latestUnknown ? "unknown" : "not_dispatched");
        data.put("result_withheld", true);
        data.put("retryable", false);
        return new McpServiceException(-32003, "An earlier Tool attempt completed. Do not retry automatically.", data);
    }

    private static McpServiceException taskBindingOutcomeUnknown() {
        ObjectNode data = JSON.createObjectNode();
        data.put("dispatched", true);
        data.put("response_received", true);
        data.put("task_binding_outcome", "unknown");
        data.put("result_withheld", true);
        data.put("retryable", false);
        return new McpServiceException(
                -32003, "Tool response received; Task binding outcome unknown. Do not retry automatically.", data);
    }

    private JsonNode invokeToolAttempt(
            String name,
            JsonNode params,
            JsonNode arguments,
            GatewayRequest request,
            String audienceName,
            Optional<GrpcMcpToolProvider.Binding> grpc,
            Optional<A2AAgentRecord> a2a,
            Optional<LocalToolRecord> local,
            List<ToolRecord> federated,
            GatewayRecord authorizedGateway,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy,
            McpSnapshotAccess.View initialView,
            LlmProtocolGuardrails contentGuard)
            throws Exception {
        if (snapshotAccess != null) {
            requireSnapshotInvocation(
                    name, request, audienceName, grpc, a2a, local, authorizedServer, initialPluginPolicy, initialView);
        }
        if (grpc.isPresent()) {
            ObjectNode definition = grpcTools.toolJson(grpc.get());
            validateToolCallForAudience(definition, arguments, request, audienceName);
            validateGeneratedToolArguments(definition, arguments, "gRPC");
            contentGuard.mcpInput(arguments);
            try {
                return grpcToolResult(
                        snapshotAccess == null
                                ? grpcTools.invoke(grpc.get(), arguments)
                                : grpcTools.invoke(
                                        grpc.get(),
                                        arguments,
                                        () -> requireSnapshotInvocation(
                                                name,
                                                request,
                                                audienceName,
                                                grpc,
                                                a2a,
                                                local,
                                                authorizedServer,
                                                initialPluginPolicy,
                                                initialView)));
            } catch (GrpcInvocationException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1311", failure);
                return grpcToolFailure(failure.statusCode());
            } catch (IllegalArgumentException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1315", failure);
                throw new McpServiceException(-32602, "Invalid gRPC tool arguments");
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1319", unavailable);
                throw unavailable;
            } catch (IllegalStateException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1323", failure);
                throw new McpServiceException(-32603, "gRPC tool metadata is unavailable");
            }
        }
        if (a2a.isPresent()) {
            if (a2aExecutor == null) throw new McpServiceException(-32603, "A2A runtime is unavailable");
            A2AAgentRecord agent = a2a.get();
            ObjectNode definition = a2aToolJson(agent);
            validateToolCallForAudience(definition, arguments, request, audienceName);
            validateGeneratedToolArguments(definition, arguments, "A2A");
            // JSON-RPC 2.0 supports both by-name object params and positional
            // array params. The plugin boundary must see the original shape:
            // replacing arrays with {} silently discards invocation data.
            JsonNode rawAgentParams = arguments.get("params");
            JsonNode agentParams = rawAgentParams == null ? JSON.createObjectNode() : rawAgentParams.deepCopy();
            ObjectNode pluginHeaders =
                    pluginHeaderJson(icu.funkye.clever.a2a.A2AExecutor.safePluginHeaders(agent, request));
            AgentInvocationInput agentInput;
            var agentPolicy = currentPluginPolicy(request, initialPluginPolicy, initialView);
            try {
                agentInput = plugins.beforeAgent(
                        agent.id(),
                        agent.name(),
                        agent.teamId(),
                        agentParams,
                        pluginHeaders,
                        request.principal(),
                        serverScopeId(),
                        audienceName,
                        agentPolicy);
            } catch (PluginExecutionException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1355", e);
                throw pluginFailure(e);
            }
            ObjectNode effectiveArguments = (ObjectNode) arguments.deepCopy();
            effectiveArguments.set("params", agentInput.parameters().deepCopy());
            contentGuard.mcpInput(effectiveArguments);
            Map<String, List<String>> effectiveHeaders = pluginHeaderMap(agentInput.headers());
            JsonNode agentResult = null;
            boolean agentSuccess = false;
            try {
                // The transport prepares auth and validates the destination
                // after hooks/retry. Recheck the authoritative Agent and
                // Virtual Server at the transport's final pre-dispatch fence,
                // not before DNS and bearer-header preparation.
                agentResult = invokeA2ATool(
                        agent,
                        effectiveArguments,
                        request,
                        effectiveHeaders,
                        () -> requireCurrentA2ARegistration(agent, request, authorizedServer, initialPluginPolicy));
                agentSuccess = !agentResult.path("isError").asBoolean(false);
                return agentResult;
            } finally {
                JsonNode observed = agentResult == null ? null : agentResult.get("structuredContent");
                observeAgentPostSafely(agent, observed, agentSuccess, request, audienceName, initialPluginPolicy);
            }
        }
        if (local.isPresent()) {
            if (localToolExecutor == null) throw new McpServiceException(-32603, "Local Tool runtime is unavailable");
            ObjectNode definition = toolJson(local.get());
            validateToolCallForAudience(definition, arguments, request, audienceName);
            contentGuard.mcpInput(arguments);
            return snapshotAccess == null
                    ? localToolExecutor.execute(local.get(), arguments)
                    : localToolExecutor.execute(
                            local.get(),
                            arguments,
                            () -> requireSnapshotInvocation(
                                    name,
                                    request,
                                    audienceName,
                                    grpc,
                                    a2a,
                                    local,
                                    authorizedServer,
                                    initialPluginPolicy,
                                    initialView));
        }
        ToolRecord tool = federated.getFirst();
        ObjectNode definition = toolJson(tool);
        GatewayRequest toolRequest = validateToolCallForAudience(definition, arguments, request, audienceName);
        // Enforce the registered upstream inputSchema on the *effective* arguments after TOOL_PRE_INVOKE.
        // Header/body consistency alone cannot reject missing required fields, wrong JSON types, or
        // unsafe external $ref. Fail closed before any federated MCP network call or retry.
        validateGeneratedToolArguments(definition, arguments, "Federated");
        contentGuard.mcpInput(arguments);
        var forwarded = McpUpstreamClient.prepareFederatedToolCall(params, arguments);
        // The pre-invoke policy, identity preparation and retry delays can
        // outlive a Tool/Gateway/Server mutation. Revalidate once before
        // reading credential-bearing Gateway fields, then at the HTTP send
        // boundary (and before any OAuth 401 retry).
        requireCurrentFederatedToolRegistration(
                tool, authorizedGateway, toolRequest, audienceName, authorizedServer, initialPluginPolicy, initialView);
        GatewayRecord dispatchGateway = snapshotAccess == null ? gateway(tool.gatewayId()) : authorizedGateway;
        icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot initialGovernance =
                snapshotAccess == null ? null : currentGovernancePolicy(toolRequest, initialView);
        boolean replicaGovernance = upstream.governanceService() != null
                && upstream.governanceService().localEnabled();
        if (snapshotAccess != null
                && (initialGovernance == null
                        || !initialGovernance.available()
                        || (!initialGovernance.globallyEmpty() && !replicaGovernance))) {
            // A newly added rule after router classification must not bypass policy
            // or silently fall back to synchronous JDBC on the snapshot path.
            throw new McpServiceException(-32003, "Gateway governance policy changed during invocation");
        }
        McpUpstreamClient.GovernanceFastPath governanceFastPath = initialGovernance != null
                ? new McpUpstreamClient.GovernanceFastPath(
                        initialGovernance, () -> currentGovernancePolicy(toolRequest, initialView), replicaGovernance)
                : null;
        return upstream.invokePreparedFederatedTool(
                dispatchGateway,
                name,
                forwarded,
                toolRequest,
                () -> requireCurrentFederatedToolRegistration(
                        tool,
                        authorizedGateway,
                        toolRequest,
                        audienceName,
                        authorizedServer,
                        initialPluginPolicy,
                        initialView),
                governanceFastPath);
    }

    private void requireSnapshotInvocation(
            String name,
            GatewayRequest request,
            String audienceName,
            Optional<GrpcMcpToolProvider.Binding> grpc,
            Optional<A2AAgentRecord> a2a,
            Optional<LocalToolRecord> local,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy,
            McpSnapshotAccess.View initialView)
            throws Exception {
        requireSnapshotInvocation(
                snapshotAccess.current(request, initialView),
                name,
                request,
                audienceName,
                grpc,
                a2a,
                local,
                authorizedServer,
                initialPluginPolicy);
    }

    private void requireSnapshotInvocation(
            McpSnapshotAccess.View view,
            String name,
            GatewayRequest request,
            String audienceName,
            Optional<GrpcMcpToolProvider.Binding> grpc,
            Optional<A2AAgentRecord> a2a,
            Optional<LocalToolRecord> local,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy)
            throws Exception {
        requireSamePluginPolicy(view, initialPluginPolicy);
        var principal = view.principal();
        if (!principal.equals(request.principal()))
            throw new McpServiceException(-32003, "Caller authorization changed during invocation");
        requirePermission(principal, "tools.execute");
        if ("app".equals(audienceName)) requirePermission(principal, "tools.read");
        ServerRecord server = snapshotServer(view, principal);
        requireSameSnapshotServer(server, authorizedServer);
        var discovery = view.snapshot().catalog().discovery();
        if (local.isPresent()) {
            var current = discovery.localToolById(local.get().id());
            if (current.isEmpty()
                    || !current.get().equals(local.get())
                    || (server != null && !server.toolIds().contains(local.get().id()))
                    || !PermissionPolicy.can(
                            principal,
                            "tools.execute",
                            current.get().visibility(),
                            current.get().teamId(),
                            current.get().ownerId())
                    || ("app".equals(audienceName)
                            && !PermissionPolicy.can(
                                    principal,
                                    "tools.read",
                                    current.get().visibility(),
                                    current.get().teamId(),
                                    current.get().ownerId())))
                throw new McpServiceException(-32003, "Local Tool registration changed during invocation");
        }
        if (grpc.isPresent()) {
            var current = snapshotGrpcMatches(view, name, principal).stream()
                    .filter(value -> server == null
                            || server.grpcServiceIds().contains(value.service().id()))
                    .toList();
            if (current.size() != 1 || !current.getFirst().equals(grpc.get()))
                throw new McpServiceException(-32003, "gRPC Tool registration changed during invocation");
        }
        if (a2a.isPresent()) requireCurrentA2ASnapshot(view, a2a.get(), principal, server);
        if (snapshotMatchingToolCount(view, name, principal, server, audienceName) != 1)
            throw new McpServiceException(-32003, "Tool registration changed during invocation");
    }

    private void requireCurrentFederatedToolRegistration(
            ToolRecord resolved,
            GatewayRecord initiallyAuthorizedGateway,
            GatewayRequest request,
            String audienceName,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy,
            McpSnapshotAccess.View initialView)
            throws Exception {
        if (snapshotAccess != null) {
            requireCurrentFederatedToolSnapshot(
                    snapshotAccess.current(request, initialView),
                    resolved,
                    initiallyAuthorizedGateway,
                    request,
                    audienceName,
                    authorizedServer,
                    initialPluginPolicy);
            return;
        }
        // Compare immutable registration identities and versions, not a
        // caller-supplied Tool name or cache snapshot. A revoked/retargeted
        // Tool must never be executed through stale permissions.
        requireCurrentFederatedToolJdbc(resolved, initiallyAuthorizedGateway, request, audienceName, authorizedServer);
    }

    private void requireCurrentFederatedToolSnapshot(
            McpSnapshotAccess.View view,
            ToolRecord resolved,
            GatewayRecord initiallyAuthorizedGateway,
            GatewayRequest request,
            String audienceName,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy)
            throws Exception {
        requireSamePluginPolicy(view, initialPluginPolicy);
        Principal principal = view.principal();
        if (!principal.equals(request.principal()))
            throw new McpServiceException(-32003, "Caller authorization changed during invocation");
        requirePermission(principal, "tools.execute");
        if ("app".equals(audienceName)) requirePermission(principal, "tools.read");
        var catalog = view.snapshot().catalog();
        var tool = catalog.matchingToolAccess(resolved);
        var gateway = catalog.getGateway(resolved.gatewayId()).orElse(null);
        ServerRecord server = snapshotServer(view, principal);
        requireSameSnapshotServer(server, authorizedServer);
        if (snapshotMatchingToolCount(view, resolved.name(), principal, server, audienceName) != 1
                || tool == null
                || !resolved.enabled()
                || gateway == null
                || !gateway.equals(initiallyAuthorizedGateway)
                || !gateway.enabled()
                || gateway.mode() != GatewayMode.CATALOG
                || (server != null && !server.toolIds().contains(tool.id()))
                || !PermissionPolicy.can(principal, "tools.execute", tool.visibility(), tool.teamId(), tool.ownerId())
                || !PermissionPolicy.can(
                        principal, "tools.execute", gateway.visibility(), gateway.teamId(), gateway.ownerId())
                || ("app".equals(audienceName)
                        && (!PermissionPolicy.can(
                                        principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())
                                || !PermissionPolicy.can(
                                        principal,
                                        "tools.read",
                                        gateway.visibility(),
                                        gateway.teamId(),
                                        gateway.ownerId())))
                || ("app".equals(audienceName)
                        ? !mcpApps.enabled() || !tool.appVisible()
                        : mcpApps.enabled() && !tool.modelVisible())) {
            throw new McpServiceException(-32003, "Federated Tool registration changed during invocation");
        }
    }

    private void requireCurrentFederatedToolJdbc(
            ToolRecord resolved,
            GatewayRecord initiallyAuthorizedGateway,
            GatewayRequest request,
            String audienceName,
            ServerRecord authorizedServer)
            throws Exception {
        ToolRecord currentTool = store.getTool(resolved.id()).orElse(null);
        GatewayPreviewMetadata currentGateway =
                store.getGatewayPreviewMetadata(resolved.gatewayId()).orElse(null);
        boolean app = "app".equals(audienceName);
        Principal principal = request.principal();
        if (initiallyAuthorizedGateway == null
                || currentTool == null
                || !currentTool.enabled()
                || !java.util.Objects.equals(currentTool.gatewayId(), resolved.gatewayId())
                || !java.util.Objects.equals(currentTool.name(), resolved.name())
                || currentTool.version() != resolved.version()
                || currentGateway == null
                || !currentGateway.enabled()
                || currentGateway.mode() != GatewayMode.CATALOG
                || currentGateway.version() != initiallyAuthorizedGateway.version()
                || !PermissionPolicy.can(
                        principal,
                        "tools.execute",
                        currentTool.visibility(),
                        currentTool.teamId(),
                        currentTool.ownerId())
                || !PermissionPolicy.can(
                        principal,
                        "tools.execute",
                        currentGateway.visibility(),
                        currentGateway.teamId(),
                        currentGateway.ownerId())
                || (app
                        && (!PermissionPolicy.can(
                                        principal,
                                        "tools.read",
                                        currentTool.visibility(),
                                        currentTool.teamId(),
                                        currentTool.ownerId())
                                || !PermissionPolicy.can(
                                        principal,
                                        "tools.read",
                                        currentGateway.visibility(),
                                        currentGateway.teamId(),
                                        currentGateway.ownerId())))
                || !audienceVisible(
                        app ? ToolAudience.APP : ToolAudience.MODEL, federatedExtensionMetadata(currentTool))) {
            throw new McpServiceException(-32003, "Federated Tool registration changed during invocation");
        }
        if (serverScope == null) {
            if (principal.workloadIdentity() != null
                    && !principal.workloadIdentity().unrestrictedServers()) {
                throw new McpServiceException(-32003, "Federated Tool registration changed during invocation");
            }
            return;
        }
        // Scoped requests must never use a stale Server association after
        // TOOL_PRE_INVOKE or while an upstream token is prepared.
        ServerRecord currentServer =
                serverStore == null ? null : serverStore.get(serverScope.id()).orElse(null);
        if (currentServer == null
                || !currentServer.enabled()
                || currentServer.version() != serverScope.version()
                || !currentServer.toolIds().contains(resolved.id())
                || !PermissionPolicy.can(
                        principal,
                        "servers.use",
                        currentServer.visibility(),
                        currentServer.teamId(),
                        currentServer.ownerId())
                || (principal.workloadIdentity() != null
                        && !principal.workloadIdentity().allowsServer(currentServer.id()))) {
            throw new McpServiceException(-32003, "Federated Tool registration changed during invocation");
        }
    }

    private void requireCurrentA2ARegistration(
            A2AAgentRecord resolved,
            GatewayRequest request,
            ServerRecord authorizedServer,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPluginPolicy)
            throws Exception {
        if (snapshotAccess != null) {
            var view = snapshotAccess.current(request);
            requireSamePluginPolicy(view, initialPluginPolicy);
            if (!view.principal().equals(request.principal()))
                throw new McpServiceException(-32003, "Caller authorization changed during invocation");
            ServerRecord server = snapshotServer(view, view.principal());
            requireSameSnapshotServer(server, authorizedServer);
            requireCurrentA2ASnapshot(view, resolved, view.principal(), server);
            // The operator-selected freshness bound applies to the complete
            // Agent, Server and caller generation before every attempt.
            return;
        }
        if (!A2ARegistrationFence.matches(a2aAgents, resolved, request.principal())
                || !inServer(resolved.id(), EntityKind.A2A)) {
            throw new McpServiceException(-32003, "A2A agent changed during invocation");
        }
        if (serverScope == null) return;

        // VirtualServerMcpHandler loads the Server at request entry. A plugin
        // or retry delay can outlive a concurrent association/scope update.
        // Revalidate the authoritative Server before dispatch, just like the
        // Agent registration. Scoped A2A must not fall back to a stale snapshot
        // when its ServerStore is unavailable.
        ServerRecord current =
                serverStore == null ? null : serverStore.get(serverScope.id()).orElse(null);
        if (current == null
                || !current.enabled()
                || current.version() != serverScope.version()
                || !current.a2aAgentIds().contains(resolved.id())
                || !PermissionPolicy.can(
                        request.principal(), "servers.use", current.visibility(), current.teamId(), current.ownerId())
                || (request.principal().workloadIdentity() != null
                        && !request.principal().workloadIdentity().allowsServer(current.id()))) {
            throw new McpServiceException(-32003, "A2A agent changed during invocation");
        }
    }

    private static void requireSameSnapshotServer(ServerRecord current, ServerRecord authorized)
            throws McpServiceException {
        if (!java.util.Objects.equals(current, authorized))
            throw new McpServiceException(-32003, "Virtual Server changed during invocation");
    }

    private void requireCurrentA2ASnapshot(
            McpSnapshotAccess.View view, A2AAgentRecord resolved, Principal principal, ServerRecord server)
            throws McpServiceException {
        var current =
                view.snapshot().catalog().discovery().agentById(resolved.id()).orElse(null);
        if (snapshotMatchingToolCount(view, "a2a_" + resolved.name(), principal, server, "model") != 1
                || current == null
                || !current.equals(resolved)
                || !current.enabled()
                || !principal.hasPermission("tools.execute")
                || !principal.hasPermission("a2a.invoke")
                || !PermissionPolicy.can(
                        principal, "a2a.invoke", current.visibility(), current.teamId(), current.ownerId())
                || (server != null && !server.a2aAgentIds().contains(current.id()))) {
            throw new McpServiceException(-32003, "A2A agent changed during invocation");
        }
    }

    private icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot pluginPolicy(
            McpSnapshotAccess.View view) {
        if (view == null) return null;
        var policy = view.snapshot().pluginPolicy();
        if (policy == null && plugins.hasInstalledPlugins()) {
            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        }
        return policy;
    }

    void observeAgentPostSafely(
            A2AAgentRecord agent,
            JsonNode observed,
            boolean success,
            GatewayRequest request,
            String audience,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initialPolicy) {
        try {
            var policy = currentPluginPolicy(request, initialPolicy);
            plugins.observeAgentPost(
                    agent.id(),
                    agent.name(),
                    agent.teamId(),
                    observed,
                    success,
                    request.principal(),
                    serverScopeId(),
                    audience,
                    policy);
        } catch (Exception unavailable) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1773", unavailable);
            // Agent post hooks are observational: never overturn a completed response
            // or run the hook with a stale policy after expiry or a mode change.
            LOG.warn(
                    "A2A post-invoke snapshot unavailable; preserving result; causeType={}",
                    unavailable.getClass().getName());
        }
    }

    private icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot currentPluginPolicy(
            GatewayRequest request, icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initial)
            throws Exception {
        return currentPluginPolicy(request, initial, null);
    }

    private icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot currentPluginPolicy(
            GatewayRequest request,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initial,
            McpSnapshotAccess.View initialView)
            throws Exception {
        if (snapshotAccess == null) return null;
        McpSnapshotAccess.View current = snapshotAccess.current(request, initialView);
        if (!request.principal().equals(current.principal())) {
            throw new McpServiceException(-32003, "Caller snapshot changed during request");
        }
        requireSamePluginPolicy(current, initial);
        return initial;
    }

    private void requireSamePluginPolicy(
            McpSnapshotAccess.View current,
            icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot initial)
            throws Exception {
        var policy = pluginPolicy(current);
        if (!java.util.Objects.equals(initial, policy)) {
            throw new McpServiceException(-32003, "Plugin policy changed during invocation");
        }
        if (policy != null) {
            try {
                policy.requireProductionSafeExecution();
            } catch (IllegalStateException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1815", unavailable);
                throw new McpServiceException(-32003, "Plugin policy changed during invocation");
            }
        }
    }

    private icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot currentGovernancePolicy(
            GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        McpSnapshotAccess.View current = snapshotAccess.current(request, initialView);
        if (!request.principal().equals(current.principal())) {
            throw new McpServiceException(-32003, "Caller snapshot changed during request");
        }
        return current.snapshot().governancePolicy();
    }

    private static GatewayRequest validateToolCallForAudience(
            ObjectNode definition, JsonNode arguments, GatewayRequest request, String audienceName)
            throws McpServiceException {
        if ("app".equals(audienceName)) {
            return McpHeaderCodec.prepareAppToolCall(definition, arguments, request);
        }
        return McpHeaderCodec.prepareModelToolCall(definition, arguments, request);
    }

    private static void validateResourcePluginMetadata(JsonNode original, JsonNode transformed)
            throws McpServiceException {
        if (!McpMetadataSemantics.validMetaObject(transformed)) {
            throw new McpServiceException(-32602, "Resource plugin produced invalid MCP _meta");
        }
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        original.propertyNames().iterator().forEachRemaining(keys::add);
        transformed.propertyNames().iterator().forEachRemaining(keys::add);
        for (String key : keys) {
            if (McpMetadataSemantics.protocolReservedKey(key)
                    && !java.util.Objects.equals(original.get(key), transformed.get(key))) {
                throw new McpServiceException(-32602, "Resource plugin must not modify MCP-reserved _meta key: " + key);
            }
        }
    }

    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        if (snapshotAccess != null) throw new IllegalStateException("Resource snapshot view is required");
        return readResourceForAudience(uri, params, request, "model");
    }

    @Override
    public JsonNode readResource(
            String uri, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView == null) {
            if (snapshotAccess != null) throw new IllegalStateException("Resource snapshot view is required");
            return readResource(uri, params, request);
        }
        if (snapshotAccess == null || directProxy.selected(request)) {
            throw new IllegalStateException("Resource snapshot service is unavailable");
        }
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        Principal principal = view.principal();
        requirePermission(principal, "resources.read");
        var policy = pluginPolicy(view);
        requireSamePluginPolicy(view, policy);
        ResolvedResource original = resolveSnapshotResource(uri, view);
        JsonNode rawMetadata = params == null ? null : params.get("_meta");
        if (rawMetadata != null && !rawMetadata.isNull() && !rawMetadata.isObject()) {
            throw new McpServiceException(-32602, "Resource _meta must be an object");
        }
        ObjectNode metadata = rawMetadata != null && rawMetadata.isObject()
                ? (ObjectNode) rawMetadata.deepCopy()
                : JSON.createObjectNode();
        ObjectNode originalMetadata = metadata.deepCopy();
        ResourceFetchInput input;
        try {
            input = plugins.beforeResource(uri, metadata, principal, serverScopeId(), "model", policy);
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1890", e);
            throw pluginFailure(e);
        }
        validateResourcePluginMetadata(originalMetadata, input.metadata());
        ResolvedResource effective = input.uri().equals(uri) ? original : resolveSnapshotResource(input.uri(), view);
        // Federated resource invocation is intentionally unavailable until credential and
        // governance providers can prove that every dispatch and settlement is JDBC-free.
        if (effective.local() == null) {
            throw new McpServiceException(-32003, "Federated Resource snapshot dispatch is unavailable");
        }
        checkedInitialView(request, view);
        requirePermission(view.principal(), "resources.read");
        snapshotServer(view, view.principal());
        JsonNode result = readLocalResource(effective.local());
        JsonNode originalResult = result == null ? null : result.deepCopy();
        try {
            JsonNode finalResult =
                    plugins.afterResource(input.uri(), result, principal, serverScopeId(), "model", policy);
            // Post hooks can enforce policy or transform content. Never return data after
            // a changed or expired view, including when a hook ran for a long time.
            checkedInitialView(request, view);
            requirePermission(view.principal(), "resources.read");
            snapshotServer(view, view.principal());
            return privateCacheIfTransformed(
                    finalResult,
                    !input.uri().equals(uri)
                            || !input.metadata().equals(originalMetadata)
                            || !java.util.Objects.equals(originalResult, finalResult));
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1920", e);
            throw pluginFailure(e);
        }
    }

    private ResolvedResource resolveSnapshotResource(String uri, McpSnapshotAccess.View view) throws Exception {
        var catalog = view.snapshot().resourcesAndPrompts();
        if (catalog == null || catalog.hasLocalCatalog() != (localCatalog != null)) {
            throw new IllegalStateException("Resource snapshot capability is unavailable");
        }
        Principal principal = view.principal();
        ServerRecord server = snapshotServer(view, principal);
        boolean localOnly = catalog.supportsLocalOnlyResourceRead(uri);
        List<ResourceRecord> federated = (localOnly
                        ? List.<ResourceRecord>of()
                        : catalog.findResourcesByUri(uri, false))
                .stream()
                        .filter(value ->
                                gatewayAllowsForView(view, Map.of(), value.gatewayId(), principal, "resources.read"))
                        .filter(value -> server == null || server.resourceIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                principal, "resources.read", value.visibility(), value.teamId(), value.ownerId()))
                        .toList();
        Optional<LocalResourceRecord> local = localCatalog == null
                ? Optional.empty()
                : (localOnly ? catalog.findLocalOnlyResourceByUri(uri) : catalog.findLocalResourceByUri(uri))
                        .filter(LocalResourceRecord::enabled)
                        .filter(value -> server == null || server.resourceIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                principal, "resources.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "resource", uri);
        return new ResolvedResource(federated.isEmpty() ? null : federated.getFirst(), local.orElse(null));
    }

    @Override
    public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        if (!mcpApps.enabled()) throw new McpServiceException(-32601, "MCP Apps support is disabled");
        return readResourceForAudience(uri, params, request, "app");
    }

    private JsonNode readResourceForAudience(String uri, JsonNode params, GatewayRequest request, String audience)
            throws Exception {
        requirePermission(request.principal(), "resources.read");
        AppResourceRoute appRoute = "app".equals(audience) ? resolveAppResource(uri, request) : null;
        ResolvedResource original = appRoute == null ? resolveResource(uri, request) : appRoute.resource();
        JsonNode rawMetadata = params == null ? null : params.get("_meta");
        if (rawMetadata != null && !rawMetadata.isNull() && !rawMetadata.isObject()) {
            throw new McpServiceException(-32602, "Resource _meta must be an object");
        }
        ObjectNode metadata = rawMetadata != null && rawMetadata.isObject()
                ? (ObjectNode) rawMetadata.deepCopy()
                : JSON.createObjectNode();
        ObjectNode originalMetadata = metadata.deepCopy();
        ResourceFetchInput input;
        try {
            input = plugins.beforeResource(uri, metadata, request.principal(), serverScopeId(), audience);
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:1973", e);
            throw pluginFailure(e);
        }

        validateResourcePluginMetadata(originalMetadata, input.metadata());

        if ("app".equals(audience) && !input.uri().equals(uri)) {
            // The View/app session is authorized for the exact resource URI that minted it. Rebinding a read here
            // would make discovery/session validation and content execution disagree about the resource identity.
            throw new McpServiceException(-32003, "AppBridge resource identity changed by plugin policy");
        }
        // Model-facing MCP reads may rewrite the URI, but never the authorization decision: a changed URI is resolved
        // again through the same Layer-1 visibility and server-scope policy before any local/upstream content is read.
        ResolvedResource effective = input.uri().equals(uri) ? original : resolveResource(input.uri(), request);
        ObjectNode forwarded =
                params != null && params.isObject() ? (ObjectNode) params.deepCopy() : JSON.createObjectNode();
        forwarded.put("uri", input.uri());
        forwarded.set("_meta", input.metadata().deepCopy());
        JsonNode result;
        if (appRoute != null && appRoute.linkedGateway() != null) {
            result = upstream.invoke(appRoute.linkedGateway(), "resources/read", input.uri(), forwarded, request);
        } else {
            result = effective.local() != null
                    ? readLocalResource(effective.local())
                    : upstream.invoke(
                            gateway(effective.federated().gatewayId()),
                            "resources/read",
                            input.uri(),
                            forwarded,
                            request);
        }
        JsonNode upstreamOrLocal = result == null ? null : result.deepCopy();
        try {
            JsonNode finalResult =
                    plugins.afterResource(input.uri(), result, request.principal(), serverScopeId(), audience);
            boolean requestTransformed =
                    !input.uri().equals(uri) || !input.metadata().equals(originalMetadata);
            boolean resultTransformed = !java.util.Objects.equals(upstreamOrLocal, finalResult);
            return privateCacheIfTransformed(
                    finalResult, requestTransformed || resultTransformed || "app".equals(audience));
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2015", e);
            throw pluginFailure(e);
        }
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
        if (snapshotAccess != null) throw new IllegalStateException("Prompt snapshot view is required");
        requirePermission(request.principal(), "prompts.read");
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        List<PromptRecord> federated = store.findPromptsByName(name).stream()
                .filter(PromptRecord::enabled)
                .filter(value -> gatewayAllows(enabledGateways, value.gatewayId(), request.principal(), "prompts.read"))
                .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                .filter(value -> PermissionPolicy.can(
                        request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalPromptRecord> local = localCatalog == null
                ? Optional.empty()
                : localCatalog
                        .findPromptByName(name)
                        .filter(LocalPromptRecord::enabled)
                        .filter(value -> inServer(value.id(), EntityKind.PROMPT))
                        .filter(value -> PermissionPolicy.can(
                                request.principal(),
                                "prompts.read",
                                value.visibility(),
                                value.teamId(),
                                value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "prompt", name);
        JsonNode rawArguments = params == null ? null : params.get("arguments");
        if (rawArguments != null && !rawArguments.isNull() && !rawArguments.isObject()) {
            throw new McpServiceException(-32602, "Prompt arguments must be an object");
        }
        JsonNode arguments = rawArguments != null && rawArguments.isObject() ? rawArguments : JSON.createObjectNode();
        JsonNode promptArguments = local.isPresent()
                ? local.get().arguments()
                : federated.getFirst().arguments();
        validatePromptInvocationArguments(
                arguments, promptArguments, -32602, "Prompt arguments do not satisfy the advertised prompt definition");
        try {
            arguments = plugins.beforePrompt(name, arguments, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2059", e);
            throw pluginFailure(e);
        }
        validatePromptInvocationArguments(
                arguments,
                promptArguments,
                -32603,
                "Prompt plugin produced arguments that violate the advertised prompt definition");
        ObjectNode forwarded =
                params != null && params.isObject() ? (ObjectNode) params.deepCopy() : JSON.createObjectNode();
        forwarded.put("name", name);
        forwarded.set("arguments", arguments.deepCopy());
        JsonNode result = local.isPresent()
                ? renderLocalPrompt(local.get(), arguments)
                : upstream.invoke(gateway(federated.getFirst().gatewayId()), "prompts/get", name, forwarded, request);
        try {
            return plugins.afterPrompt(name, arguments, result, request.principal(), serverScopeId(), "model");
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2078", e);
            throw pluginFailure(e);
        }
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView == null) {
            if (snapshotAccess != null) throw new IllegalStateException("Prompt snapshot view is required");
            return getPrompt(name, params, request);
        }
        if (snapshotAccess == null || directProxy.selected(request)) {
            throw new IllegalStateException("Prompt snapshot service is unavailable");
        }
        McpSnapshotAccess.View view = checkedInitialView(request, initialView);
        Principal principal = view.principal();
        requirePermission(principal, "prompts.read");
        ServerRecord server = snapshotServer(view, principal);
        var catalog = view.snapshot().resourcesAndPrompts();
        if (catalog == null || catalog.hasLocalCatalog() != (localCatalog != null)) {
            throw new IllegalStateException("Prompt snapshot capability is unavailable");
        }
        var policy = pluginPolicy(view);
        requireSamePluginPolicy(view, policy);
        boolean localOnly = catalog.supportsLocalOnlyPromptGet(name);
        List<PromptRecord> federated = (localOnly ? List.<PromptRecord>of() : catalog.findPromptsByName(name))
                .stream()
                        .filter(value ->
                                gatewayAllowsForView(view, Map.of(), value.gatewayId(), principal, "prompts.read"))
                        .filter(value -> server == null || server.promptIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                principal, "prompts.read", value.visibility(), value.teamId(), value.ownerId()))
                        .toList();
        Optional<LocalPromptRecord> local = localCatalog == null
                ? Optional.empty()
                : (localOnly ? catalog.findLocalOnlyPromptByName(name) : catalog.findLocalPromptByName(name))
                        .filter(LocalPromptRecord::enabled)
                        .filter(value -> server == null || server.promptIds().contains(value.id()))
                        .filter(value -> PermissionPolicy.can(
                                principal, "prompts.read", value.visibility(), value.teamId(), value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "prompt", name);
        if (local.isEmpty()) {
            // Federated calls require credential, retry and governance providers with a proven JDBC-free contract.
            throw new McpServiceException(-32003, "Federated Prompt snapshot dispatch is unavailable");
        }
        JsonNode rawArguments = params == null ? null : params.get("arguments");
        if (rawArguments != null && !rawArguments.isNull() && !rawArguments.isObject()) {
            throw new McpServiceException(-32602, "Prompt arguments must be an object");
        }
        JsonNode arguments = rawArguments != null && rawArguments.isObject() ? rawArguments : JSON.createObjectNode();
        JsonNode promptArguments = local.get().arguments();
        validatePromptInvocationArguments(
                arguments, promptArguments, -32602, "Prompt arguments do not satisfy the advertised prompt definition");
        try {
            arguments = plugins.beforePrompt(name, arguments, principal, serverScopeId(), "model", policy);
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2133", e);
            throw pluginFailure(e);
        }
        validatePromptInvocationArguments(
                arguments,
                promptArguments,
                -32603,
                "Prompt plugin produced arguments that violate the advertised prompt definition");
        checkedInitialView(request, view);
        requirePermission(view.principal(), "prompts.read");
        snapshotServer(view, view.principal());
        JsonNode result = renderLocalPrompt(local.get(), arguments);
        try {
            JsonNode finalResult =
                    plugins.afterPrompt(name, arguments, result, principal, serverScopeId(), "model", policy);
            checkedInitialView(request, view);
            requirePermission(view.principal(), "prompts.read");
            snapshotServer(view, view.principal());
            return finalResult;
        } catch (PluginExecutionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2154", e);
            throw pluginFailure(e);
        }
    }

    static void validatePromptInvocationArguments(
            JsonNode arguments, JsonNode promptArguments, int errorCode, String prefix) throws McpServiceException {
        if (arguments == null || !arguments.isObject()) {
            throw new McpServiceException(errorCode, prefix + ": arguments must be an object");
        }
        Iterator<Map.Entry<String, JsonNode>> values = arguments.properties().iterator();
        while (values.hasNext()) {
            Map.Entry<String, JsonNode> entry = values.next();
            if (!entry.getValue().isTextual()) {
                throw new McpServiceException(errorCode, prefix + ": argument " + entry.getKey() + " must be a string");
            }
        }
        if (promptArguments == null || !promptArguments.isArray()) return;
        for (JsonNode definition : promptArguments) {
            if (definition == null
                    || !definition.isObject()
                    || !definition.path("required").asBoolean(false)) continue;
            String requiredName = definition.path("name").asText("");
            if (!requiredName.isEmpty() && !arguments.has(requiredName)) {
                throw new McpServiceException(errorCode, prefix + ": missing required argument " + requiredName);
            }
        }
    }

    static JsonNode privateCacheIfTransformed(JsonNode result, boolean transformed) {
        if (!transformed
                || !(result instanceof ObjectNode object)
                || !"complete".equals(object.path("resultType").asText("complete"))
                || !"public".equals(object.path("cacheScope").asText())) {
            return result;
        }
        ObjectNode copy = object.deepCopy();
        copy.put("cacheScope", "private");
        return copy;
    }

    private AppResourceRoute resolveAppResource(String uri, GatewayRequest request) throws Exception {
        ResolvedResource explicit = null;
        try {
            explicit = resolveResource(uri, request);
        } catch (McpServiceException missing) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2201", missing);
            if (missing.code() != -32602) throw missing;
        }

        // Tool linkage is only a compatibility route for resources genuinely omitted from that Gateway's catalog.
        // If a Gateway has any ResourceRecord for this URI (including disabled/inactive rows), normal explicit
        // resource/server association remains authoritative and the Tool must not bypass it.
        java.util.HashSet<String> cataloguedGatewayIds = new java.util.HashSet<>();
        for (ResourceRecord known : store.findResourcesByUri(uri, true)) {
            cataloguedGatewayIds.add(known.gatewayId());
        }

        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        java.util.LinkedHashSet<String> candidateGatewayIds = new java.util.LinkedHashSet<>();
        for (ToolRecord tool : appResourceLinkTools()) {
            if (!tool.enabled()
                    || !gatewayAllows(enabledGateways, tool.gatewayId(), request.principal(), "resources.read"))
                continue;
            if (cataloguedGatewayIds.contains(tool.gatewayId())) continue;
            if (!inServer(tool.id(), EntityKind.TOOL)) continue;
            if (!PermissionPolicy.can(
                    request.principal(), "resources.read", tool.visibility(), tool.teamId(), tool.ownerId())) continue;
            ObjectNode extensionMetadata = federatedExtensionMetadata(tool);
            try {
                mcpApps.validateToolExtensionMetadata(extensionMetadata);
            } catch (IllegalArgumentException malformed) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2228", malformed);
                continue;
            }
            JsonNode ui = extensionMetadata.get(McpAppsPolicy.EXTENSION_ID);
            if (ui == null || !ui.isObject()) continue;
            JsonNode resourceUri = ui.get("resourceUri");
            if (resourceUri == null || !resourceUri.isTextual() || !uri.equals(resourceUri.asText())) continue;
            candidateGatewayIds.add(tool.gatewayId());
        }

        java.util.LinkedHashMap<String, GatewayRecord> linkedGateways = new java.util.LinkedHashMap<>();
        for (String gatewayId : candidateGatewayIds) {
            GatewayRecord candidate = gateway(gatewayId);
            if (PermissionPolicy.can(
                    request.principal(),
                    "resources.read",
                    candidate.visibility(),
                    candidate.teamId(),
                    candidate.ownerId())) {
                linkedGateways.put(gatewayId, candidate);
            }
        }

        if (explicit != null) {
            requireExactlyOne(1 + linkedGateways.size(), "resource", uri);
            return new AppResourceRoute(explicit, null);
        }
        requireExactlyOne(linkedGateways.size(), "resource", uri);
        return new AppResourceRoute(null, linkedGateways.values().iterator().next());
    }

    private Iterable<ToolRecord> appResourceLinkTools() throws Exception {
        if (serverScope == null) return store.listTools();
        java.util.ArrayList<ToolRecord> result =
                new java.util.ArrayList<>(serverScope.toolIds().size());
        for (String toolId : serverScope.toolIds()) {
            store.getTool(toolId).ifPresent(result::add);
        }
        return result;
    }

    private ResolvedResource resolveResource(String uri, GatewayRequest request) throws Exception {
        Map<String, GatewayRecord> enabledGateways = enabledGateways();
        List<ResourceRecord> federated = store.findResourcesByUri(uri).stream()
                .filter(ResourceRecord::enabled)
                .filter(value ->
                        gatewayAllows(enabledGateways, value.gatewayId(), request.principal(), "resources.read"))
                .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                .filter(value -> PermissionPolicy.can(
                        request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId()))
                .toList();
        Optional<LocalResourceRecord> local = localCatalog == null
                ? Optional.empty()
                : localCatalog
                        .findResourceByUri(uri)
                        .filter(LocalResourceRecord::enabled)
                        .filter(value -> inServer(value.id(), EntityKind.RESOURCE))
                        .filter(value -> PermissionPolicy.can(
                                request.principal(),
                                "resources.read",
                                value.visibility(),
                                value.teamId(),
                                value.ownerId()));
        requireExactlyOne(federated.size() + (local.isPresent() ? 1 : 0), "resource", uri);
        return new ResolvedResource(federated.isEmpty() ? null : federated.getFirst(), local.orElse(null));
    }

    @Override
    public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
        if (directProxy.selected(request))
            return directProxy.getTask("tasks/get", params, request, serverScope != null);
        requireTasksAvailable();
        return tasks.get(params, request, serverScopeId());
    }

    @Override
    public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
        if (directProxy.selected(request))
            return directProxy.getTask("tasks/update", params, request, serverScope != null);
        requireTasksAvailable();
        return tasks.update(params, request, serverScopeId());
    }

    @Override
    public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
        if (directProxy.selected(request))
            return directProxy.getTask("tasks/cancel", params, request, serverScope != null);
        requireTasksAvailable();
        return tasks.cancel(params, request, serverScopeId());
    }

    private JsonNode readLocalResource(LocalResourceRecord resource) {
        ObjectNode result = JSON.createObjectNode();
        ObjectNode content = result.putArray("contents").addObject();
        content.put("uri", resource.uri());
        if (resource.mimeType() != null) content.put("mimeType", resource.mimeType());
        content.put("text", resource.content() == null ? "" : resource.content());
        ObjectNode extensionMetadata = McpAppsMetadataNormalizer.normalize(resource.extensionMetadata(), null);
        JsonNode ui = extensionMetadata.get(McpAppsPolicy.EXTENSION_ID);
        if (ui != null && ui.isObject()) content.putObject("_meta").set("ui", ui.deepCopy());
        return result;
    }

    private JsonNode renderLocalPrompt(LocalPromptRecord prompt, JsonNode rawArguments) throws McpServiceException {
        ObjectNode arguments =
                rawArguments != null && rawArguments.isObject() ? (ObjectNode) rawArguments : JSON.createObjectNode();
        if (prompt.arguments() != null && prompt.arguments().isArray()) {
            for (JsonNode argument : prompt.arguments()) {
                String key = argument.path("name").asText("");
                if (key.isBlank()) continue;
                if (argument.path("required").asBoolean(false) && !arguments.has(key)) {
                    throw new McpServiceException(-32602, "Missing required prompt argument: " + key);
                }
            }
        }
        String rendered = prompt.template();
        var fields = arguments.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            String value = entry.getValue().isValueNode()
                    ? entry.getValue().asText()
                    : entry.getValue().toString();
            rendered = rendered.replace("{{" + entry.getKey() + "}}", value).replace("{" + entry.getKey() + "}", value);
        }
        ObjectNode result = JSON.createObjectNode();
        if (prompt.description() != null) result.put("description", prompt.description());
        ObjectNode message = result.putArray("messages").addObject();
        message.put("role", "user");
        ObjectNode content = message.putObject("content");
        content.put("type", "text");
        content.put("text", rendered);
        return result;
    }

    private String toolBindingTeamId(
            List<ToolRecord> federated,
            Optional<LocalToolRecord> local,
            Optional<A2AAgentRecord> a2a,
            Optional<GrpcMcpToolProvider.Binding> grpc) {
        if (serverScope != null
                && serverScope.teamId() != null
                && !serverScope.teamId().isBlank()) {
            return serverScope.teamId();
        }
        if (!federated.isEmpty()) return federated.getFirst().teamId();
        if (local.isPresent()) return local.get().teamId();
        if (a2a.isPresent()) return a2a.get().teamId();
        if (grpc.isPresent()) return grpc.get().service().teamId();
        return null;
    }

    private boolean inServer(String id, EntityKind kind) {
        if (serverScope == null) return true;
        return switch (kind) {
            case TOOL -> serverScope.toolIds().contains(id);
            case RESOURCE -> serverScope.resourceIds().contains(id);
            case PROMPT -> serverScope.promptIds().contains(id);
            case A2A -> serverScope.a2aAgentIds().contains(id);
            case GRPC -> serverScope.grpcServiceIds().contains(id);
        };
    }

    private boolean modelVisible(JsonNode extensionMetadata) {
        return !mcpApps.enabled() || mcpApps.modelVisible(extensionMetadata);
    }

    private boolean audienceVisible(ToolAudience audience, JsonNode extensionMetadata) {
        return switch (audience) {
            case MODEL -> modelVisible(extensionMetadata);
            case APP -> mcpApps.enabled() && mcpApps.appVisible(extensionMetadata);
        };
    }

    private void requireTasksAvailable() {
        if (!tasksAvailable)
            throw new UnsupportedOperationException(
                    "Tasks extension is disabled until CLEVER_ENCRYPTION_KEY is configured");
    }

    private String serverScopeId() {
        return serverScope == null ? null : serverScope.id();
    }

    private Map<String, GatewayRecord> enabledGateways() throws Exception {
        java.util.LinkedHashMap<String, GatewayRecord> result = new java.util.LinkedHashMap<>();
        for (GatewayRecord gateway : store.listGateways()) {
            if (gateway.enabled() && gateway.mode() == GatewayMode.CATALOG) {
                result.put(gateway.id(), gateway);
            }
        }
        return Map.copyOf(result);
    }

    private static boolean gatewayAllowsForView(
            McpSnapshotAccess.View view,
            Map<String, GatewayRecord> liveGateways,
            String gatewayId,
            Principal principal,
            String permission) {
        if (view == null) return gatewayAllows(liveGateways, gatewayId, principal, permission);
        GatewayRecord gateway = view.snapshot().catalog().getGateway(gatewayId).orElse(null);
        return gateway != null
                && gateway.enabled()
                && gateway.mode() == GatewayMode.CATALOG
                && PermissionPolicy.can(
                        principal, permission, gateway.visibility(), gateway.teamId(), gateway.ownerId());
    }

    private List<GrpcMcpToolProvider.Binding> snapshotGrpcMatches(
            McpSnapshotAccess.View view, String name, Principal principal) {
        if (name == null || name.isBlank() || !principal.hasPermission("grpc.invoke")) return List.of();
        var discovery = view.snapshot().catalog().discovery();
        for (var binding : discovery.grpcBindingsNamed(name)) {
            var service = binding.service();
            if (!PermissionPolicy.can(
                    principal, "grpc.invoke", service.visibility(), service.teamId(), service.ownerId())) continue;
            // Match findForInvoke: select the first globally eligible binding before
            // applying any virtual-server restriction at the caller.
            return List.of(binding);
        }
        return List.of();
    }

    private int snapshotMatchingToolCount(
            McpSnapshotAccess.View view, String name, Principal principal, ServerRecord server, String audienceName) {
        boolean app = "app".equals(audienceName);
        ToolAudience audience = app ? ToolAudience.APP : ToolAudience.MODEL;
        var catalog = view.snapshot().catalog();
        int count = 0;
        for (var tool : catalog.findToolAccessByName(name)) {
            if ((server == null || server.toolIds().contains(tool.id()))
                    && gatewayAllowsForView(view, Map.of(), tool.gatewayId(), principal, "tools.execute")
                    && (!app || gatewayAllowsForView(view, Map.of(), tool.gatewayId(), principal, "tools.read"))
                    && PermissionPolicy.can(
                            principal, "tools.execute", tool.visibility(), tool.teamId(), tool.ownerId())
                    && (!app
                            || PermissionPolicy.can(
                                    principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId()))
                    && (app ? mcpApps.enabled() && tool.appVisible() : !mcpApps.enabled() || tool.modelVisible()))
                count++;
        }
        var discovery = catalog.discovery();
        if (localCatalog != null) {
            for (var tool : discovery.localToolsNamed(name)) {
                if ((server == null || server.toolIds().contains(tool.id()))
                        && PermissionPolicy.can(
                                principal, "tools.execute", tool.visibility(), tool.teamId(), tool.ownerId())
                        && (!app
                                || PermissionPolicy.can(
                                        principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId()))
                        && audienceVisible(audience, tool.extensionMetadata())) {
                    count++;
                    break;
                }
            }
        }
        if (!app
                && a2aAgents != null
                && name != null
                && name.startsWith("a2a_")
                && principal.hasPermission("a2a.invoke")) {
            for (var agent : discovery.agentsNamed(name.substring(4))) {
                if ((server == null || server.a2aAgentIds().contains(agent.id()))
                        && PermissionPolicy.can(
                                principal, "a2a.invoke", agent.visibility(), agent.teamId(), agent.ownerId())) {
                    count++;
                    break;
                }
            }
        }
        if (!app && grpcTools != null) {
            count += (int) snapshotGrpcMatches(view, name, principal).stream()
                    .filter(value -> server == null
                            || server.grpcServiceIds().contains(value.service().id()))
                    .count();
        }
        return count;
    }

    static boolean gatewayAllows(
            Map<String, GatewayRecord> enabledGateways, String gatewayId, Principal principal, String permission) {
        GatewayRecord gateway = enabledGateways == null ? null : enabledGateways.get(gatewayId);
        return gateway != null
                && PermissionPolicy.can(
                        principal, permission, gateway.visibility(), gateway.teamId(), gateway.ownerId());
    }

    private GatewayRecord gateway(String gatewayId) throws Exception {
        GatewayRecord gateway = store.getGateway(gatewayId)
                .orElseThrow(() -> new McpServiceException(-32603, "Registered backend no longer exists"));
        if (!gateway.enabled() || gateway.mode() != GatewayMode.CATALOG) {
            throw new McpServiceException(-32601, "Backend gateway is disabled or not a catalog");
        }
        return gateway;
    }

    static ArrayNode withoutAmbiguous(ArrayNode candidates, String key) {
        java.util.HashMap<String, Integer> counts = new java.util.HashMap<>();
        for (JsonNode candidate : candidates) {
            JsonNode value = candidate == null ? null : candidate.get(key);
            if (value != null && value.isTextual()) counts.merge(value.asText(), 1, Integer::sum);
        }
        ArrayNode result = JSON.createArrayNode();
        for (JsonNode candidate : candidates) {
            JsonNode value = candidate == null ? null : candidate.get(key);
            if (value != null && value.isTextual() && counts.getOrDefault(value.asText(), 0) == 1) {
                result.add(candidate.deepCopy());
            }
        }
        return result;
    }

    static void validateGeneratedToolArguments(ObjectNode definition, JsonNode arguments, String provider)
            throws McpServiceException {
        JsonNode schema = definition == null ? null : definition.get("inputSchema");
        BoundedJsonSchemaValidator.Validation validation = LOCAL_SCHEMA_VALIDATOR.validate(schema, arguments);
        if (!validation.valid()) {
            throw new McpServiceException(
                    -32602, provider + " tool arguments do not satisfy inputSchema: " + validation.summary());
        }
    }

    static void validateFederatedToolOutput(ToolRecord tool, JsonNode upstreamResult, JsonNode finalResult)
            throws McpServiceException {
        JsonNode schema = tool == null ? null : tool.outputSchema();
        if (schema == null || schema.isNull()) return;
        if (finalResult == null || !finalResult.isObject()) {
            throw new McpServiceException(-32603, "Federated Tool result must be an object");
        }
        String resultType = finalResult.path("resultType").asText("complete");
        if (!"complete".equals(resultType) || finalResult.path("isError").asBoolean(false)) return;

        JsonNode structured = finalResult.get("structuredContent");
        if (structured == null) {
            throw new McpServiceException(
                    -32603, "Federated Tool result with outputSchema must contain structuredContent");
        }

        BoundedJsonSchemaValidator.Validation schemaSupport = LOCAL_SCHEMA_VALIDATOR.validateSchema(schema);
        if (!schemaSupport.valid()) {
            JsonNode original = upstreamResult == null ? null : upstreamResult.get("structuredContent");
            if (!java.util.Objects.equals(original, structured)) {
                throw new McpServiceException(
                        -32603,
                        "Plugin transformed federated structuredContent but Clever cannot safely validate the "
                                + "declared outputSchema: " + schemaSupport.summary());
            }
            return;
        }

        BoundedJsonSchemaValidator.Validation validation = LOCAL_SCHEMA_VALIDATOR.validate(schema, structured);
        if (!validation.valid()) {
            throw new McpServiceException(
                    -32603, "Federated Tool result violates outputSchema: " + validation.summary());
        }
    }

    static void validateLocalToolOutput(LocalToolRecord tool, JsonNode result) throws McpServiceException {
        JsonNode schema = tool == null ? null : tool.outputSchema();
        validateGeneratedToolOutput(schema, result, "Local");
    }

    static void validateGeneratedToolOutput(JsonNode schema, JsonNode result, String provider)
            throws McpServiceException {
        if (schema == null || schema.isNull()) return;
        if (result == null || !result.isObject()) {
            throw new McpServiceException(-32603, provider + " Tool result must be an object");
        }
        if (result.path("isError").asBoolean(false)) return;
        if (!result.has("structuredContent")) {
            throw new McpServiceException(
                    -32603, provider + " Tool result with outputSchema must contain structuredContent");
        }
        BoundedJsonSchemaValidator.Validation validation =
                LOCAL_SCHEMA_VALIDATOR.validate(schema, result.get("structuredContent"));
        if (!validation.valid()) {
            throw new McpServiceException(
                    -32603, provider + " Tool result violates outputSchema: " + validation.summary());
        }
    }

    private static void requirePermission(Principal principal, String permission) throws McpServiceException {
        if (principal.authenticated() && !principal.hasPermission(permission)) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
            throw new McpServiceException(-32003, "Missing permission: " + permission);
        }
    }

    private static void requireExactlyOne(int count, String type, String key) throws McpServiceException {
        if (count == 0) throw new McpServiceException(-32602, "Unknown " + type + ": " + key);
        if (count > 1)
            throw new McpServiceException(-32002, "Ambiguous " + type + " across multiple catalog providers: " + key);
    }

    private static ObjectNode toolJson(ToolRecord tool) {
        ObjectNode node = descriptorBase(tool.descriptor());
        node.put("name", tool.name());
        putOrRemoveText(node, "description", tool.description());
        node.set("inputSchema", tool.inputSchema().deepCopy());
        setOrRemove(node, "outputSchema", tool.outputSchema());
        setOrRemove(node, "annotations", tool.annotations());
        setOrRemove(node, "_meta", tool.meta());
        setExtensionMetadata(node, node.get("extensionMetadata"), tool.meta());
        return node;
    }

    private static ObjectNode grpcToolResult(JsonNode payload) {
        JsonNode value = payload == null ? JSON.nullNode() : payload;
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        String text = value.isTextual() ? value.asText() : value.toString();
        content.put("text", text.length() <= 65_536 ? text : "gRPC response is available in structuredContent");
        result.set("structuredContent", value.deepCopy());
        result.put("isError", false);
        return result;
    }

    private static ObjectNode grpcToolFailure(String statusCode) {
        String status = statusCode == null || statusCode.isBlank() ? "UNKNOWN" : statusCode;
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        content.put("text", "gRPC call failed with status " + status);
        result.putObject("structuredContent").put("grpcStatus", status);
        result.put("isError", true);
        return result;
    }

    private JsonNode invokeA2ATool(
            A2AAgentRecord agent,
            JsonNode arguments,
            GatewayRequest request,
            Map<String, List<String>> pluginHeaders,
            A2AExecutor.BeforeDispatch beforeDispatch)
            throws Exception {
        ObjectNode jsonrpc = JSON.createObjectNode();
        jsonrpc.put("jsonrpc", "2.0");
        String requestedMethod = arguments.path("method").asText("");
        // MCP-exposed A2A Tools must use the same per-agent method dialect as
        // the direct A2A API: 0.x accepts message/send; 1.x uses SendMessage.
        jsonrpc.put(
                "method",
                A2AExecutor.normalizeMethod(
                        requestedMethod.isBlank() ? "SendMessage" : requestedMethod, agent.protocolVersion()));
        JsonNode rawParams = arguments.get("params");
        jsonrpc.set("params", rawParams == null || rawParams.isNull() ? JSON.createObjectNode() : rawParams.deepCopy());
        jsonrpc.put("id", java.util.UUID.randomUUID().toString());
        icu.funkye.clever.routing.GatewayResponse response =
                a2aExecutor.invokeJsonRpc(agent, jsonrpc, request, pluginHeaders, beforeDispatch);
        // A successful JSON-RPC message is UTF-8. String(byte[], UTF_8)
        // silently replaces malformed byte sequences with U+FFFD, which can
        // turn a corrupt upstream response into a seemingly valid Tool result.
        // Non-2xx responses remain textual Tool errors; the direct A2A proxy
        // continues to preserve the original response bytes.
        boolean success = response.status() >= 200 && response.status() < 300;
        String raw;
        if (success) {
            try {
                raw = StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(response.body()))
                        .toString();
            } catch (CharacterCodingException malformed) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2693", malformed);
                throw new McpServiceException(-32603, "A2A upstream returned invalid JSON-RPC response");
            }
        } else {
            raw = new String(response.body(), StandardCharsets.UTF_8);
        }
        JsonNode parsed;
        try {
            parsed = raw.isBlank() ? JSON.nullNode() : STRICT_A2A_JSON.readValue(raw);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java:2704", e);
            parsed = JSON.getNodeFactory().textNode(raw);
        }
        // An HTTP 2xx response is not proof of a successful A2A JSON-RPC exchange.
        // Do not mark a different request's response, HTML, or malformed JSON-RPC
        // as a successful MCP Tool invocation. HTTP error bodies remain Tool errors.
        if (success
                && (!JsonContentType.matches(response.headers().get("content-type"))
                        || !validA2AJsonRpcReply(parsed, jsonrpc.get("id")))) {
            throw new McpServiceException(-32603, "A2A upstream returned invalid JSON-RPC response");
        }
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        content.put("text", parsed.isTextual() ? parsed.asText() : parsed.toString());
        result.set("structuredContent", parsed.deepCopy());
        boolean failed =
                response.status() < 200 || response.status() >= 300 || (parsed.isObject() && parsed.has("error"));
        result.put("isError", failed);
        return result;
    }

    private static boolean validA2AJsonRpcReply(JsonNode reply, JsonNode requestId) {
        if (reply == null || !reply.isObject()) return false;
        JsonNode version = reply.get("jsonrpc");
        if (version == null || !version.isTextual() || !"2.0".equals(version.textValue())) return false;
        if (requestId == null || !requestId.equals(reply.get("id"))) return false;
        boolean hasResult = reply.has("result");
        boolean hasError = reply.has("error");
        if (hasResult == hasError) return false;
        if (!hasError) return true;
        JsonNode error = reply.get("error");
        return error != null
                && error.isObject()
                && error.path("code").isIntegralNumber()
                && error.path("message").isTextual();
    }

    private static ObjectNode pluginHeaderJson(Map<String, List<String>> headers) {
        ObjectNode out = JSON.createObjectNode();
        headers.forEach((name, values) -> {
            if (values == null) return;
            List<String> forwarded = values.stream()
                    .filter(value -> value != null && !value.isBlank())
                    .toList();
            if (forwarded.size() == 1) {
                // Preserve the existing singleton Plugin contract.
                out.put(name, forwarded.getFirst());
            } else if (forwarded.size() > 1) {
                // Do not discard repeated allowlisted values before AGENT_PRE_INVOKE.
                out.set(name, JSON.valueToTree(forwarded));
            }
        });
        return out;
    }

    private static Map<String, List<String>> pluginHeaderMap(JsonNode headers) throws McpServiceException {
        if (headers == null || !headers.isObject())
            throw new McpServiceException(-32603, "Agent plugin headers are invalid");
        java.util.LinkedHashMap<String, List<String>> out = new java.util.LinkedHashMap<>();
        var fields = headers.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            JsonNode value = entry.getValue();
            if (entry.getKey() == null || entry.getKey().isBlank() || value == null) {
                throw new McpServiceException(
                        -32603, "Agent plugin headers must contain string or string-array values");
            }
            java.util.ArrayList<String> forwarded = new java.util.ArrayList<>();
            if (value.isTextual()) {
                if (!value.textValue().isBlank()) forwarded.add(value.textValue());
            } else if (value.isArray()) {
                for (JsonNode item : value) {
                    if (item == null || !item.isTextual()) {
                        throw new McpServiceException(
                                -32603, "Agent plugin headers must contain string or string-array values");
                    }
                    if (!item.textValue().isBlank()) forwarded.add(item.textValue());
                }
            } else {
                throw new McpServiceException(
                        -32603, "Agent plugin headers must contain string or string-array values");
            }
            if (!forwarded.isEmpty()) out.put(entry.getKey(), List.copyOf(forwarded));
        }
        return Map.copyOf(out);
    }

    private static ObjectNode a2aToolJson(A2AAgentRecord agent) {
        return A2AMcpToolDescriptor.describe(agent);
    }

    private static ObjectNode toolJson(LocalToolRecord tool) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", tool.name());
        if (tool.description() != null) node.put("description", tool.description());
        node.set(
                "inputSchema",
                tool.inputSchema() == null ? JSON.createObjectNode().put("type", "object") : tool.inputSchema());
        if (tool.outputSchema() != null) node.set("outputSchema", tool.outputSchema());
        if (tool.annotations() != null) node.set("annotations", tool.annotations());
        setExtensionMetadata(node, tool.extensionMetadata(), null);
        return node;
    }

    private static ObjectNode resourceJson(ResourceRecord resource) {
        ObjectNode node = descriptorBase(resource.descriptor());
        node.put("uri", resource.uri());
        node.put("name", resource.name() == null ? resource.uri() : resource.name());
        putOrRemoveText(node, "description", resource.description());
        putOrRemoveText(node, "mimeType", resource.mimeType());
        setOrRemove(node, "_meta", resource.meta());
        setExtensionMetadata(node, node.get("extensionMetadata"), resource.meta());
        return node;
    }

    private static ObjectNode resourceJson(LocalResourceRecord resource) {
        ObjectNode node = JSON.createObjectNode();
        node.put("uri", resource.uri());
        node.put("name", resource.name() == null ? resource.uri() : resource.name());
        if (resource.description() != null) node.put("description", resource.description());
        if (resource.mimeType() != null) node.put("mimeType", resource.mimeType());
        setExtensionMetadata(node, resource.extensionMetadata(), null);
        return node;
    }

    private static ObjectNode federatedExtensionMetadata(ToolRecord tool) {
        JsonNode existing =
                tool != null && tool.descriptor() instanceof ObjectNode object ? object.get("extensionMetadata") : null;
        return McpAppsMetadataNormalizer.normalize(existing, tool == null ? null : tool.meta());
    }

    private static ObjectNode descriptorBase(JsonNode descriptor) {
        return descriptor instanceof ObjectNode object ? object.deepCopy() : JSON.createObjectNode();
    }

    private static void setOrRemove(ObjectNode object, String field, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) object.remove(field);
        else object.set(field, value.deepCopy());
    }

    private static void putOrRemoveText(ObjectNode object, String field, String value) {
        if (value == null) object.remove(field);
        else object.put(field, value);
    }

    private static void setExtensionMetadata(ObjectNode descriptor, JsonNode existing, JsonNode meta) {
        ObjectNode normalized = McpAppsMetadataNormalizer.normalize(existing, meta);
        if (!normalized.isEmpty()) descriptor.set("extensionMetadata", normalized);
    }

    private static ObjectNode promptJson(PromptRecord prompt) {
        ObjectNode node = descriptorBase(prompt.descriptor());
        node.put("name", prompt.name());
        putOrRemoveText(node, "description", prompt.description());
        if (prompt.arguments() != null && prompt.arguments().isArray()) {
            node.set("arguments", prompt.arguments().deepCopy());
        } else {
            node.remove("arguments");
        }
        setOrRemove(node, "_meta", prompt.meta());
        return node;
    }

    private static ObjectNode promptJson(LocalPromptRecord prompt) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", prompt.name());
        if (prompt.description() != null) node.put("description", prompt.description());
        node.set("arguments", prompt.arguments() == null ? JSON.createArrayNode() : prompt.arguments());
        return node;
    }

    static McpServiceException pluginFailure(PluginExecutionException failure) {
        return switch (failure.kind()) {
            case DENIED -> new McpServiceException(-32003, failure.getMessage());
            case TIMEOUT -> new McpServiceException(-32004, "Plugin policy timed out");
            case FAILURE, INVALID_TRANSFORM -> new McpServiceException(-32603, "Plugin policy unavailable");
        };
    }

    private record ResolvedResource(ResourceRecord federated, LocalResourceRecord local) {}

    private record AppResourceRoute(ResolvedResource resource, GatewayRecord linkedGateway) {}

    private enum ToolAudience {
        MODEL,
        APP
    }

    private enum EntityKind {
        TOOL,
        RESOURCE,
        PROMPT,
        A2A,
        GRPC
    }
}
