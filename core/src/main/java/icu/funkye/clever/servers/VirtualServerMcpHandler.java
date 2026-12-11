package icu.funkye.clever.servers;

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
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Stateless MCP endpoint exposing only the entities associated with one Virtual Server. */
public final class VirtualServerMcpHandler implements GatewayHandler {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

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
    private final McpSnapshotAccess snapshotAccess;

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
                dataPlaneAudit,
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
            DataPlaneAuditService dataPlaneAudit,
            McpSnapshotAccess snapshotAccess) {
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
        this.snapshotAccess = snapshotAccess;
    }

    @Override
    public GatewayResponse handle(GatewayRequest request) throws Exception {
        Principal principal;
        McpSnapshotAccess.View initialView = null;
        try {
            if (snapshotAccess == null) {
                principal = auth.authenticate(request);
            } else {
                initialView = snapshotAccess.current(request);
                principal = initialView.principal();
            }
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java:335", e);
            return unauthorized(e.getMessage());
        } catch (SnapshotUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java:339", e);
            return error(503, "MCP snapshot unavailable");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java:343", e);
            if (snapshotAccess == null) throw e;
            return error(503, "MCP snapshot unavailable");
        }
        if (authRequired && !principal.authenticated()) return unauthorized("Authentication required");

        String serverId = request.pathParam("id");
        ServerRecord server = serverId == null
                ? null
                : initialView == null
                        ? servers.get(serverId).orElse(null)
                        : initialView.snapshot().catalog().discovery().servers().get(serverId);
        if (server != null
                && server.enabled()
                && principal.authenticated()
                && !AccessPolicy.canSee(principal, server.visibility(), server.teamId(), server.ownerId())) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
        }
        if (server == null
                || !server.enabled()
                || !AccessPolicy.canSee(principal, server.visibility(), server.teamId(), server.ownerId())) {
            return error(404, "Server not found");
        }
        if (!workloadAllowsServer(principal, server.id())) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
            // Hide association existence so a workload credential cannot probe the platform's Server catalog.
            return error(404, "Server not found");
        }
        if (!PermissionPolicy.can(principal, "servers.use", server.visibility(), server.teamId(), server.ownerId())) {
            if (principal.authenticated())
                icu.funkye.clever.audit.SecurityAuditService.localDecision(
                        icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
            return principal.authenticated()
                    ? error(403, "Missing permission for Server scope")
                    : error(404, "Server not found");
        }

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
                plugins,
                false,
                false,
                null,
                snapshotAccess);
        if (dataPlaneAudit != null) service = new AuditedMcpGatewayService(service, dataPlaneAudit, server.id());
        McpSnapshotAccess.View selectedView = initialView;
        McpSnapshotAccess firstView = selectedView == null
                ? null
                : currentRequest -> {
                    // Recheck freshness and identity before executing any MCP plugin, while ensuring the
                    // Server scope and the handler both use the same original generation.
                    McpSnapshotAccess.View current = snapshotAccess.current(currentRequest);
                    if (selectedView.snapshot() != current.snapshot()
                            || !selectedView.principal().equals(current.principal()))
                        throw new SnapshotUnavailableException();
                    return selectedView;
                };
        McpGatewayHandler scoped =
                new McpGatewayHandler(service, null, false, subscriptions, server.id(), metrics, plugins, firstView);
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
