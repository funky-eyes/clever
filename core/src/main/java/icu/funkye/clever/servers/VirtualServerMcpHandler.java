package icu.funkye.clever.servers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AExecutor;
import icu.funkye.clever.audit.AuditedMcpGatewayService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalToolExecutor;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpGatewayService;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.McpUpstreamClient;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Stateless MCP endpoint exposing only the entities associated with one Virtual Server. */
public final class VirtualServerMcpHandler implements GatewayHandler {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ServerStore servers;
    private final RegistryStore registry;
    private final McpUpstreamClient upstream;
    private final TaskStore tasks;
    private final AuthService auth;
    private final boolean authRequired;
    private final SubscriptionService subscriptions;
    private final LocalCatalogStore localCatalog;
    private final LocalToolExecutor localToolExecutor;
    private final A2AAgentStore a2aAgents;
    private final A2AExecutor a2aExecutor;
    private final PlatformRuntimeMetrics metrics;
    private final GrpcMcpToolProvider grpcTools;
    private final McpAppsPolicy mcpApps;
    private final PluginPipeline plugins;
    private final DataPlaneAuditService dataPlaneAudit;

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions) {
        this(servers, registry, upstream, tasks, auth, authRequired, subscriptions, null, null, null, null);
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                null,
                null);
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                PlatformRuntimeMetrics.disabled());
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                null);
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                new McpAppsPolicy(false));
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                PluginPipeline.disabled());
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins) {
        this(
                servers,
                registry,
                upstream,
                tasks,
                auth,
                authRequired,
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins,
                null);
    }

    public VirtualServerMcpHandler(
            ServerStore servers,
            RegistryStore registry,
            McpUpstreamClient upstream,
            TaskStore tasks,
            AuthService auth,
            boolean authRequired,
            SubscriptionService subscriptions,
            LocalCatalogStore localCatalog,
            LocalToolExecutor localToolExecutor,
            A2AAgentStore a2aAgents,
            A2AExecutor a2aExecutor,
            PlatformRuntimeMetrics metrics,
            GrpcMcpToolProvider grpcTools,
            McpAppsPolicy mcpApps,
            PluginPipeline plugins,
            DataPlaneAuditService dataPlaneAudit) {
        this.servers = servers;
        this.registry = registry;
        this.upstream = upstream;
        this.tasks = tasks;
        this.auth = auth;
        this.authRequired = authRequired;
        this.subscriptions = subscriptions;
        this.localCatalog = localCatalog;
        this.localToolExecutor = localToolExecutor;
        this.a2aAgents = a2aAgents;
        this.a2aExecutor = a2aExecutor;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.grpcTools = grpcTools;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.dataPlaneAudit = dataPlaneAudit;
    }

    @Override
    public GatewayResponse handle(GatewayRequest request) throws Exception {
        Principal principal;
        try {
            principal = auth.authenticate(request);
        } catch (AuthenticationException e) {
            return unauthorized(e.getMessage());
        }
        if (authRequired && !principal.authenticated()) return unauthorized("Authentication required");

        String serverId = request.pathParam("id");
        ServerRecord server = serverId == null ? null : servers.get(serverId).orElse(null);
        if (server == null
                || !server.enabled()
                || !AccessPolicy.canSee(principal, server.visibility(), server.teamId(), server.ownerId())) {
            return error(404, "Server not found");
        }
        if (!workloadAllowsServer(principal, server.id())) {
            // Hide association existence so a workload credential cannot probe the platform's Server catalog.
            return error(404, "Server not found");
        }
        if (!PermissionPolicy.can(principal, "servers.use", server.visibility(), server.teamId(), server.ownerId())) {
            return principal.authenticated()
                    ? error(403, "Missing permission for Server scope")
                    : error(404, "Server not found");
        }

        // The Server row is loaded on every request, so disabling it, changing its team/owner, or removing
        // associations takes effect immediately without connection-affinity or in-memory session state.
        McpGatewayService service = new RegistryMcpGatewayService(
                registry,
                upstream,
                tasks,
                servers,
                server,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                metrics,
                grpcTools,
                mcpApps,
                plugins);
        if (dataPlaneAudit != null) service = new AuditedMcpGatewayService(service, dataPlaneAudit, server.id());
        McpGatewayHandler scoped =
                new McpGatewayHandler(service, null, false, subscriptions, server.id(), metrics, plugins);
        return scoped.handle(request.withPrincipal(principal));
    }

    static boolean workloadAllowsServer(Principal principal, String serverId) {
        return principal == null
                || principal.workloadIdentity() == null
                || principal.workloadIdentity().allowsServer(serverId);
    }

    private static GatewayResponse error(int status, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "error" : message);
        return GatewayResponse.json(status, body.toString());
    }

    private static GatewayResponse unauthorized(String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "Unauthorized" : message);
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "www-authenticate", "Bearer realm=\"clever-mcp\""),
                body.toString().getBytes(StandardCharsets.UTF_8));
    }
}
