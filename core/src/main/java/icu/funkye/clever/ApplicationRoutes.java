package icu.funkye.clever;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AExecutor;
import icu.funkye.clever.a2a.A2AManagementApi;
import icu.funkye.clever.audit.AuditApi;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.audit.AuditedAppBridgeScopedMcpService;
import icu.funkye.clever.audit.AuditedMcpGatewayService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthApi;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityAdminApi;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.LoginProtectionSettings;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.PasswordApi;
import icu.funkye.clever.auth.PasswordPolicy;
import icu.funkye.clever.auth.PasswordResetApi;
import icu.funkye.clever.auth.PasswordResetService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadManagementApi;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.catalog.CatalogApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.configuration.ConfigurationApi;
import icu.funkye.clever.configuration.ConfigurationExportService;
import icu.funkye.clever.configuration.ConfigurationImportService;
import icu.funkye.clever.configuration.ImportStatusStore;
import icu.funkye.clever.governance.GatewayGovernanceApi;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.grpc.GrpcManagementApi;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcReflectionClient;
import icu.funkye.clever.grpc.GrpcReflectionService;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.llm.LlmAsyncUsageStore;
import icu.funkye.clever.llm.LlmBackgroundHealth;
import icu.funkye.clever.llm.LlmBudgetNotifier;
import icu.funkye.clever.llm.LlmCallerAccess;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmChatGuardrails;
import icu.funkye.clever.llm.LlmDatadogUsageExporter;
import icu.funkye.clever.llm.LlmExternalChatInspector;
import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.llm.LlmGuardrailBindings;
import icu.funkye.clever.llm.LlmJdbcChatCache;
import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.llm.LlmManagementApi;
import icu.funkye.clever.llm.LlmObjectUsageExporter;
import icu.funkye.clever.llm.LlmPriceSnapshot;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRealtime;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRequestExplanationCleanup;
import icu.funkye.clever.llm.LlmS3UsageExporter;
import icu.funkye.clever.llm.LlmSharedChatCache;
import icu.funkye.clever.llm.LlmSlsUsageExporter;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.llm.LlmUsageWriteQueue;
import icu.funkye.clever.llm.OpenAiApi;
import icu.funkye.clever.llm.OpenAiChatAdapter;
import icu.funkye.clever.localcatalog.LocalCatalogManagementApi;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalToolExecutor;
import icu.funkye.clever.localcatalog.LocalToolPreviewApi;
import icu.funkye.clever.localcatalog.OpenApiSchemaCompatibilityService;
import icu.funkye.clever.management.ManagementApi;
import icu.funkye.clever.mcp.DirectProxyMrtrCleanupService;
import icu.funkye.clever.mcp.DirectProxyMrtrCoordinator;
import icu.funkye.clever.mcp.DirectProxyMrtrStore;
import icu.funkye.clever.mcp.DirectProxySettings;
import icu.funkye.clever.mcp.McpGatewayHandler;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.mcp.McpWarmup;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.AppBridgeApi;
import icu.funkye.clever.mcpapps.AppBridgeSessionService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.oauth.GatewayOAuthApi;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.observability.MetricsApi;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotStoreDomain;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcPluginSnapshotStoreDomain;
import icu.funkye.clever.plugins.A2AAgentPluginBindingApi;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginApi;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingApi;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.registry.GatewayDirectProxySelector;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.roots.RootApi;
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.search.SearchApi;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerManagementApi;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.servers.VirtualServerMcpHandler;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings.Delegation;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Registers the public routes in their original order using explicitly assembled services. */
final class ApplicationRoutes {
    private static final Logger LOG = LoggerFactory.getLogger(CleverApplication.class);
    private static final java.util.Set<String> MCP_HTTP_NON_CANDIDATE_HEADERS = java.util.Set.of(
            "tools/call",
            "tools/list",
            "server/discover",
            "resources/list",
            "resources/templates/list",
            "prompts/list");

    record Routes(
            Router router,
            DirectProxyMrtrCleanupService directMrtrCleanup,
            LlmBudgetNotifier budgetNotifier,
            LlmBackgroundHealth backgroundHealth,
            LlmRequestExplanationCleanup explanationCleanup,
            WebSocketEndpoint realtime) {}

    private ApplicationRoutes() {}

    static Routes create(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle)
            throws Exception {
        return create(core, identity, gateway, plugins, lifecycle, DirectProxySettings.fromSystem());
    }

    static Routes create(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle,
            DirectProxySettings directProxySettings)
            throws Exception {
        return create(
                core,
                identity,
                gateway,
                plugins,
                lifecycle,
                directProxySettings,
                SecurityAuditService.fromSystem(gateway.dataPlaneAudit()));
    }

    static Routes create(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle,
            DirectProxySettings directProxySettings,
            SecurityAuditService securityAudit)
            throws Exception {
        return create(
                core,
                identity,
                gateway,
                plugins,
                lifecycle,
                directProxySettings,
                securityAudit,
                ProductionSnapshotSettings.fromSystem());
    }

    static Routes create(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle,
            DirectProxySettings directProxySettings,
            SecurityAuditService securityAudit,
            ProductionSnapshotSettings mcpSettings)
            throws Exception {
        CleverConfig config = core.config();
        SecretCipher secretCipher = core.secretCipher();
        PlatformRuntimeMetrics platformMetrics = core.platformMetrics();
        StoreRegistry stores = core.stores();
        RegistryStore store = core.store();
        ServerStore serverStore = core.serverStore();
        LocalCatalogStore localCatalog = core.localCatalog();
        A2AAgentStore a2aAgents = core.a2aAgents();
        TaskStore taskStore = core.taskStore();
        AuthService auth = identity.auth();
        TelemetryTracer telemetry = identity.telemetry();
        McpUpstreamClient upstream = gateway.upstream();
        SubscriptionService subscriptions = gateway.subscriptions();
        LocalToolExecutor localToolExecutor = gateway.localToolExecutor();
        A2AExecutor a2aExecutor = gateway.a2aExecutor();
        GrpcMcpToolProvider grpcTools = gateway.grpcTools();
        DataPlaneAuditService dataPlaneAudit = gateway.dataPlaneAudit();
        PluginPipeline pluginPipeline = plugins.pluginPipeline();
        McpAppsPolicy mcpAppsPolicy = plugins.mcpAppsPolicy();
        var warmup = lifecycle.own(
                ApplicationLifecycle.Resource.MCP_WARMUP,
                McpWarmup.fromSystem(config, upstream, taskStore, platformMetrics, core.apacheHttp()));
        if (directProxySettings.mrtrEnabled() && !secretCipher.configured()) {
            throw new IllegalStateException(
                    "CLEVER_DIRECT_PROXY_MRTR_ENABLED requires CLEVER_ENCRYPTION_KEY and durable JDBC storage");
        }
        // The feature flag alone never authorizes a continuation. Each
        // request still passes current Gateway/Tool/Workload scope checks and
        // the store's identity/version/single-use SQL claim.
        DirectProxyMrtrStore directMrtrStore =
                directProxySettings.mrtrEnabled() ? stores.require(DirectProxyMrtrStore.class) : null;
        DirectProxyMrtrCoordinator directMrtr = directMrtrStore == null
                ? null
                : new DirectProxyMrtrCoordinator(directMrtrStore, java.time.Duration.ofMinutes(2));
        DirectProxyMrtrCleanupService directMrtrCleanup = directMrtrStore == null
                ? null
                : lifecycle.own(
                        ApplicationLifecycle.Resource.DIRECT_PROXY_CLEANUP,
                        new DirectProxyMrtrCleanupService(directMrtrStore));
        ProductionSnapshot productionSnapshot = openProductionSnapshot(core, auth, lifecycle, mcpSettings);
        McpSnapshotAccess snapshotAccess =
                productionSnapshot == null ? null : SnapshotMcpRouter.bindPromptView(productionSnapshot.access());
        Router router = new Router(
                platformMetrics,
                telemetry,
                pluginPipeline,
                warmup::isInternalHttpRequest,
                productionSnapshot == null || a2aAgents == null
                        ? null
                        : () -> productionSnapshot
                                .snapshot()
                                .get()
                                .pluginPolicy()
                                .runtime());
        router.mcpSnapshotCredentialRejected(() -> securityAudit.record(Operation.MCP, Outcome.CREDENTIAL_REJECTED));
        router.get("/health", request -> {
            warmup.awaitCompletion();
            return GatewayResponse.json(200, "{\"status\":\"UP\",\"name\":\"clever\",\"protocol\":\"2026-07-28\"}");
        });
        router.post(McpWarmup.UPSTREAM_PATH, warmup::mockUpstream);
        router.get("/", request -> GatewayResponse.redirect("/console/"));
        router.getPrefix("/console/", request -> GatewayResponse.classpathAsset(request.path(), "/static/"));
        GatewayHandler rootLegacy = new McpGatewayHandler(
                new AuditedMcpGatewayService(
                        new RegistryMcpGatewayService(
                                store,
                                upstream,
                                taskStore,
                                serverStore,
                                null,
                                localCatalog,
                                localToolExecutor,
                                a2aAgents,
                                a2aExecutor,
                                platformMetrics,
                                grpcTools,
                                mcpAppsPolicy,
                                pluginPipeline,
                                directProxySettings.enabled(),
                                directProxySettings.tasksEnabled(),
                                directMrtr),
                        dataPlaneAudit,
                        null),
                auth,
                config.authRequired(),
                subscriptions,
                null,
                platformMetrics,
                pluginPipeline);
        GatewayHandler virtualLegacy = new VirtualServerMcpHandler(
                serverStore,
                store,
                upstream,
                taskStore,
                auth,
                config.authRequired(),
                subscriptions,
                localCatalog,
                localToolExecutor,
                a2aAgents,
                a2aExecutor,
                platformMetrics,
                grpcTools,
                mcpAppsPolicy,
                pluginPipeline,
                dataPlaneAudit);
        if (snapshotAccess == null) {
            router.post(
                    "/mcp",
                    securityAudit.authentication(Operation.MCP, request -> warmup.handleMcp(request, rootLegacy)));
            router.post("/servers/{id}/mcp", securityAudit.authentication(Operation.MCP, virtualLegacy));
        } else {
            GatewayHandler rootSnapshot = new McpGatewayHandler(
                    new AuditedMcpGatewayService(
                            new RegistryMcpGatewayService(
                                    store,
                                    upstream,
                                    taskStore,
                                    serverStore,
                                    null,
                                    localCatalog,
                                    localToolExecutor,
                                    a2aAgents,
                                    a2aExecutor,
                                    platformMetrics,
                                    grpcTools,
                                    mcpAppsPolicy,
                                    pluginPipeline,
                                    directProxySettings.enabled(),
                                    directProxySettings.tasksEnabled(),
                                    directMrtr,
                                    snapshotAccess),
                            dataPlaneAudit,
                            null),
                    auth,
                    config.authRequired(),
                    subscriptions,
                    null,
                    platformMetrics,
                    pluginPipeline,
                    snapshotAccess);
            GatewayHandler virtualSnapshot = new VirtualServerMcpHandler(
                    serverStore,
                    store,
                    upstream,
                    taskStore,
                    auth,
                    config.authRequired(),
                    subscriptions,
                    localCatalog,
                    localToolExecutor,
                    a2aAgents,
                    a2aExecutor,
                    platformMetrics,
                    grpcTools,
                    mcpAppsPolicy,
                    pluginPipeline,
                    dataPlaneAudit,
                    snapshotAccess);
            java.util.function.BooleanSupplier bindingSafe = () -> {
                var generation = productionSnapshot.snapshot().get();
                var policy = java.util.Objects.requireNonNull(generation.pluginPolicy());
                var governance = java.util.Objects.requireNonNull(generation.governancePolicy());
                try {
                    policy.requireProductionSafeExecution();
                    return governance.globallyEmpty()
                            || (governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled());
                } catch (IllegalStateException unsupported) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:281", unsupported);
                    return false;
                }
            };
            java.util.function.BooleanSupplier bindingIndependentPolicySafe = () -> {
                var generation = productionSnapshot.snapshot().get();
                var policy = java.util.Objects.requireNonNull(generation.pluginPolicy());
                var governance = java.util.Objects.requireNonNull(generation.governancePolicy());
                try {
                    policy.requireProductionSafeMcpMethod("tools/list");
                    return governance.globallyEmpty()
                            || (governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled());
                } catch (IllegalStateException unsupported) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:297", unsupported);
                    return false;
                }
            };
            java.util.function.Predicate<GatewayRequest> directSafe = request -> {
                if (!directProxySettings.enabled()
                        || ((directProxySettings.tasksEnabled() || directProxySettings.mrtrEnabled())
                                && !"tools/list".equals(request.header("mcp-method")))) {
                    return false;
                }
                final String id;
                try {
                    id = GatewayDirectProxySelector.selectorId(request);
                } catch (IllegalArgumentException invalid) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:312", invalid);
                    return false;
                }
                if (id == null) return false;
                var generation = productionSnapshot.snapshot().get();
                // The Task/MRTR exception above only admits listings. Preserve the live route in database mode.
                if (mcpSettings.delegation() == Delegation.DATABASE
                        && (directProxySettings.tasksEnabled() || directProxySettings.mrtrEnabled())) {
                    try {
                        if (snapshotAccess.current(request).principal().credentialType()
                                == icu.funkye.clever.auth.CredentialType.API_TOKEN) return false;
                    } catch (icu.funkye.clever.auth.AuthenticationException invalidOrUnseen) {
                        return false;
                    } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        throw unavailable;
                    } catch (Exception unavailable) {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    }
                }
                var target = generation.catalog().getGateway(id);
                // Remote Tool names are dynamic. Use the snapshot only when this team's
                // complete lack of bindings was proved using the database's equality rules.
                var policy = generation.pluginPolicy();
                if ("tools/call".equals(request.header("mcp-method"))
                        && policy != null
                        && target.isPresent()
                        && !policy.noToolBindingsForTeam(target.orElseThrow().teamId())
                        && (policy.runtime() == null
                                || !Boolean.FALSE.equals(policy.runtime().globallyEnabled()))) {
                    return false;
                }
                return target.isEmpty()
                        || gateway.upstream().supportsDirectSnapshotAuthentication(target.orElseThrow());
            };
            java.util.function.Predicate<GatewayRequest> oidcSafe = request -> {
                if (request.headerValues("authorization").size() != 1) return false;
                var generation = productionSnapshot.snapshot().get();
                try {
                    var view = snapshotAccess.current(request);
                    if (view.snapshot() != generation
                            || productionSnapshot.snapshot().get() != generation)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    return view.principal().credentialType() == icu.funkye.clever.auth.CredentialType.OIDC;
                } catch (icu.funkye.clever.auth.AuthenticationException invalidOrPending) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:339", invalidOrPending);
                    if (productionSnapshot.snapshot().get() != generation)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    // Only a verified provisioning/invitation transition may use the durable route.
                    if (invalidOrPending.isOidcSnapshotTransition()) return false;
                    throw new Router.McpHttpAuthenticationRejected();
                } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:345", unavailable);
                    throw unavailable;
                } catch (Exception unavailable) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:349", unavailable);
                    throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                }
            };
            java.util.function.Predicate<McpSnapshotAccess.View> notificationSafe = view -> {
                var policy = view.snapshot().pluginPolicy();
                var governance = view.snapshot().governancePolicy();
                if (policy == null || governance == null) return false;
                if (pluginPipeline.hasInstalledPlugins()
                        && (!policy.capabilities().runtime()
                                || policy.runtime() == null
                                || (pluginPipeline.globallyEnabled(policy.runtime())
                                        && pluginPipeline.hasInstalledHttpHooks()))) return false;
                try {
                    policy.requireProductionSafeExecution();
                    return governance.globallyEmpty()
                            || (governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled());
                } catch (IllegalStateException unsupported) {
                    return false;
                }
            };
            SnapshotMcpRouter rootToolRouter = new SnapshotMcpRouter(
                    rootSnapshot,
                    rootLegacy,
                    identity.jwt(),
                    config.oidcIssuer().isPresent(),
                    config.managementBootstrapToken(),
                    bindingSafe,
                    bindingIndependentPolicySafe,
                    false,
                    directSafe,
                    oidcSafe,
                    productionSnapshot.access(),
                    ignored -> false,
                    ignored -> false,
                    notificationSafe);
            SnapshotMcpRouter virtualToolRouter = new SnapshotMcpRouter(
                    virtualSnapshot,
                    virtualLegacy,
                    identity.jwt(),
                    config.oidcIssuer().isPresent(),
                    config.managementBootstrapToken(),
                    bindingSafe,
                    bindingIndependentPolicySafe,
                    false,
                    ignored -> false,
                    oidcSafe,
                    productionSnapshot.access(),
                    ignored -> false,
                    ignored -> false,
                    notificationSafe);
            ProductionSnapshot listSnapshot = openResourceListSnapshot(core, auth, lifecycle, mcpSettings);
            McpSnapshotAccess listAccess = SnapshotMcpRouter.bindPromptView(listSnapshot.access());
            GatewayHandler rootList = new McpGatewayHandler(
                    new AuditedMcpGatewayService(
                            new RegistryMcpGatewayService(
                                    store,
                                    upstream,
                                    taskStore,
                                    serverStore,
                                    null,
                                    localCatalog,
                                    localToolExecutor,
                                    a2aAgents,
                                    a2aExecutor,
                                    platformMetrics,
                                    grpcTools,
                                    mcpAppsPolicy,
                                    pluginPipeline,
                                    directProxySettings.enabled(),
                                    directProxySettings.tasksEnabled(),
                                    directMrtr,
                                    listAccess),
                            dataPlaneAudit,
                            null),
                    auth,
                    config.authRequired(),
                    subscriptions,
                    null,
                    platformMetrics,
                    pluginPipeline,
                    listAccess);
            GatewayHandler virtualList = new VirtualServerMcpHandler(
                    serverStore,
                    store,
                    upstream,
                    taskStore,
                    auth,
                    config.authRequired(),
                    subscriptions,
                    localCatalog,
                    localToolExecutor,
                    a2aAgents,
                    a2aExecutor,
                    platformMetrics,
                    grpcTools,
                    mcpAppsPolicy,
                    pluginPipeline,
                    dataPlaneAudit,
                    listAccess);
            java.util.function.BooleanSupplier listPolicySafe = () -> {
                var generation = listSnapshot.snapshot().get();
                var policy = java.util.Objects.requireNonNull(generation.pluginPolicy());
                var governance = java.util.Objects.requireNonNull(generation.governancePolicy());
                try {
                    policy.requireProductionSafeMcpMethod("resources/list");
                    return governance.globallyEmpty()
                            || (governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled());
                } catch (IllegalStateException unsupported) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:436", unsupported);
                    return false;
                }
            };
            java.util.function.BiPredicate<McpSnapshotAccess.View, String> localExactSafe = (view, method) -> {
                var generation = view.snapshot();
                var catalog = generation.resourcesAndPrompts();
                var policy = generation.pluginPolicy();
                var governance = generation.governancePolicy();
                boolean catalogSafe = catalog != null
                        && ("prompts/get".equals(method)
                                ? catalog.supportsLocalOnlyPromptGet()
                                : "resources/read".equals(method) && catalog.supportsLocalOnlyResourceRead());
                if (!catalogSafe || policy == null || governance == null) return false;
                // All HTTP, MCP and fetch hooks must resolve against this same generation.
                if (pluginPipeline.hasInstalledPlugins()
                        && (!policy.capabilities().runtime() || policy.runtime() == null)) return false;
                try {
                    policy.requireProductionSafeMcpMethod(method);
                    return governance.globallyEmpty()
                            || (governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled());
                } catch (IllegalStateException unsupported) {
                    return false;
                }
            };
            java.util.function.BiPredicate<McpSnapshotAccess.View, GatewayRequest> requestExactSafe =
                    (view, request) -> {
                        String method = request.header("mcp-method");
                        if (localExactSafe.test(view, method)) return true;
                        var generation = view.snapshot();
                        var catalog = generation.resourcesAndPrompts();
                        var policy = generation.pluginPolicy();
                        var governance = generation.governancePolicy();
                        if (catalog == null || policy == null || governance == null) return false;
                        // Prompt plugins can transform arguments, but not the name. Resource
                        // pre-fetch plugins may change the URI after the target proof.
                        if (pluginPipeline.hasInstalledPlugins()
                                && (!policy.capabilities().runtime()
                                        || policy.runtime() == null
                                        || ("resources/read".equals(method)
                                                && pluginPipeline.globallyEnabled(policy.runtime())))) return false;
                        var target = McpGatewayHandler.validatedLocalFetchTarget(request, method);
                        if (target.isEmpty()) return false;
                        boolean local = "prompts/get".equals(method)
                                ? catalog.supportsLocalOnlyPromptGet(target.get())
                                : "resources/read".equals(method)
                                        && catalog.supportsLocalOnlyResourceRead(target.get());
                        if (!local) return false;
                        try {
                            policy.requireProductionSafeMcpMethod(method);
                            return governance.globallyEmpty()
                                    || (governance.available()
                                            && gateway.upstream().governanceService() != null
                                            && gateway.upstream()
                                                    .governanceService()
                                                    .localEnabled());
                        } catch (IllegalStateException unsupported) {
                            return false;
                        }
                    };
            java.util.function.Predicate<GatewayRequest> localFetchOidcSafe = request -> {
                String method = request.header("mcp-method");
                if (!("prompts/get".equals(method) || "resources/read".equals(method))) return false;
                try {
                    return listSnapshot.access().current(request).principal().credentialType()
                            == icu.funkye.clever.auth.CredentialType.OIDC;
                } catch (icu.funkye.clever.auth.AuthenticationException invalidOrTransition) {
                    if (invalidOrTransition.isOidcSnapshotTransition()) return false;
                    throw new SnapshotMcpRouter.AuthenticationRejected(invalidOrTransition);
                } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                    throw unavailable;
                } catch (Exception unavailable) {
                    throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                }
            };
            GatewayHandler rootListRouter = new SnapshotMcpRouter(
                    rootList,
                    rootLegacy,
                    identity.jwt(),
                    config.oidcIssuer().isPresent(),
                    config.managementBootstrapToken(),
                    listPolicySafe,
                    listPolicySafe,
                    true,
                    ignored -> false,
                    localFetchOidcSafe,
                    listSnapshot.access(),
                    null, // requestExactSafe handles both local fetch methods.
                    null,
                    ignored -> false,
                    requestExactSafe);
            GatewayHandler virtualListRouter = new SnapshotMcpRouter(
                    virtualList,
                    virtualLegacy,
                    identity.jwt(),
                    config.oidcIssuer().isPresent(),
                    config.managementBootstrapToken(),
                    listPolicySafe,
                    listPolicySafe,
                    true,
                    ignored -> false,
                    localFetchOidcSafe,
                    listSnapshot.access(),
                    null, // requestExactSafe handles both local fetch methods.
                    null,
                    ignored -> false,
                    requestExactSafe);
            router.configureMcpHttpSnapshot((request, rejected) -> {
                if (!pluginPipeline.hasInstalledPlugins() || !Router.isMcpHttpEndpoint(request)) return null;
                if (rejected) {
                    var generation = productionSnapshot.snapshot().get();
                    var policy = generation.pluginPolicy();
                    if (policy == null || !policy.capabilities().runtime() || policy.runtime() == null)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    return new Router.McpHttpSelection(
                            new Router.McpHttpSnapshot(
                                    generation,
                                    productionSnapshot.snapshot()::get,
                                    pluginPipeline.globallyEnabled(policy.runtime()) ? policy.runtime() : null),
                            null);
                }
                // Root and Virtual Server Tool requests use the same policy generation as their
                // business dispatcher. Unsupported requests pin both stages to the legacy route.
                String toolMethod = request.header("mcp-method");
                if (request.headerValues("mcp-method").size() == 1
                        && ("tools/list".equals(toolMethod) || "tools/call".equals(toolMethod))) {
                    boolean rootPath = Router.isRootMcpHttpEndpoint(request);
                    SnapshotMcpRouter selectedRouter = rootPath ? rootToolRouter : virtualToolRouter;
                    var generation = productionSnapshot.snapshot().get();
                    java.util.function.Supplier<Router.McpHttpSelection> rejectedSelection = () -> {
                        if (productionSnapshot.snapshot().get() != generation)
                            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                        var policy = generation.pluginPolicy();
                        if (policy == null || !policy.capabilities().runtime() || policy.runtime() == null)
                            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                        return new Router.McpHttpSelection(
                                new Router.McpHttpSnapshot(
                                        generation,
                                        productionSnapshot.snapshot()::get,
                                        pluginPipeline.globallyEnabled(policy.runtime()) ? policy.runtime() : null),
                                Router.McpMessageKind.SNAPSHOT_AUTH_REJECTED);
                    };
                    boolean snapshotEligible;
                    try {
                        snapshotEligible = selectedRouter.useSnapshot(request);
                    } catch (Router.McpHttpAuthenticationRejected invalid) {
                        return rejectedSelection.get();
                    }
                    if (productionSnapshot.snapshot().get() != generation)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    if (!snapshotEligible)
                        return new Router.McpHttpSelection(null, Router.McpMessageKind.DIRECT_LEGACY);
                    final McpSnapshotAccess.View caller;
                    try {
                        caller = snapshotAccess.current(request);
                    } catch (icu.funkye.clever.auth.AuthenticationException invalidOrPending) {
                        if (productionSnapshot.snapshot().get() != generation)
                            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                        if (invalidOrPending.isOidcSnapshotTransition())
                            return new Router.McpHttpSelection(null, Router.McpMessageKind.DIRECT_LEGACY);
                        return rejectedSelection.get();
                    } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        throw unavailable;
                    } catch (Exception unavailable) {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    }
                    // Keep HTTP hooks and business dispatch on the same authorization path.
                    if (mcpSettings.delegation() == Delegation.DATABASE
                            && caller.principal().credentialType() == icu.funkye.clever.auth.CredentialType.API_TOKEN
                            && !"bootstrap".equals(caller.principal().subject()))
                        return new Router.McpHttpSelection(null, Router.McpMessageKind.DIRECT_LEGACY);
                    if (caller.snapshot() != generation
                            || productionSnapshot.snapshot().get() != generation)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    var policy = generation.pluginPolicy();
                    if (policy == null || !policy.capabilities().runtime() || policy.runtime() == null)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    if (!("tools/call".equals(toolMethod)
                            ? bindingSafe.getAsBoolean()
                            : bindingIndependentPolicySafe.getAsBoolean()))
                        return new Router.McpHttpSelection(null, Router.McpMessageKind.DIRECT_LEGACY);
                    if (productionSnapshot.snapshot().get() != generation)
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    return Router.McpHttpSelection.forTool(
                            new Router.McpHttpSnapshot(
                                    generation,
                                    productionSnapshot.snapshot()::get,
                                    pluginPipeline.globallyEnabled(policy.runtime()) ? policy.runtime() : null),
                            "tools/call".equals(toolMethod)
                                    ? Router.McpMessageKind.DIRECT_TOOL_CALL
                                    : Router.McpMessageKind.OTHER,
                            mcpSettings.delegation() == Delegation.MEMORY ? caller.verified() : null);
                }
                if (request.headerValues("mcp-method").size() > 1) return null;
                boolean externalOidc = config.oidcIssuer().isPresent() && !rootToolRouter.usesLocalCredential(request);
                var kind = classifyHttpCandidate(request, McpGatewayHandler::classifyHttpCandidate);
                if (kind == null) return null;
                var legacy = new Router.McpHttpSelection(null, kind);
                boolean extension = kind == Router.McpMessageKind.EXTENSION;
                String method = request.header("mcp-method");
                boolean localFetchHeader =
                        isResourceList(request) && ("prompts/get".equals(method) || "resources/read".equals(method));
                boolean localFetch = (kind == Router.McpMessageKind.LOCAL_READ || kind == Router.McpMessageKind.OTHER)
                        && localFetchHeader;
                if (externalOidc && !localFetchHeader) return null;
                if (localFetchHeader) legacy = new Router.McpHttpSelection(null, Router.McpMessageKind.LOCAL_LEGACY);
                // An invalid request can advertise a local-fetch header while its body fails
                // validation. Run the same snapshot-backed HTTP hooks, then let MCP reject it.
                if (!extension
                        && kind != Router.McpMessageKind.LOCAL_READ
                        && !(localFetch && kind == Router.McpMessageKind.OTHER)) return legacy;
                var selected = isResourceList(request) ? listSnapshot : productionSnapshot;
                var generation = selected.snapshot().get();
                if (externalOidc) {
                    try {
                        var caller = listSnapshot.access().current(request);
                        if (caller.principal().credentialType() != icu.funkye.clever.auth.CredentialType.OIDC)
                            return legacy;
                        if (caller.snapshot() != generation
                                || selected.snapshot().get() != generation)
                            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    } catch (icu.funkye.clever.auth.AuthenticationException invalidOrTransition) {
                        if (invalidOrTransition.isOidcSnapshotTransition()) return legacy;
                        var policy = generation.pluginPolicy();
                        if (policy == null || !policy.capabilities().runtime() || policy.runtime() == null)
                            throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                        return new Router.McpHttpSelection(
                                new Router.McpHttpSnapshot(
                                        generation,
                                        selected.snapshot()::get,
                                        pluginPipeline.globallyEnabled(policy.runtime()) ? policy.runtime() : null),
                                Router.McpMessageKind.SNAPSHOT_AUTH_REJECTED);
                    } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                        throw unavailable;
                    } catch (Exception unavailable) {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    }
                    // A forged local-fetch header on a notification is pinned to legacy only
                    // after authentication; it must never change the business route later.
                    if (!localFetch) return new Router.McpHttpSelection(null, Router.McpMessageKind.LOCAL_LEGACY);
                }
                var policy = generation.pluginPolicy();
                var governance = generation.governancePolicy();
                if (policy == null
                        || !policy.capabilities().runtime()
                        || policy.runtime() == null
                        || (!localFetch && pluginPipeline.globallyEnabled(policy.runtime()))
                        || governance == null) return legacy;
                if (localFetch
                        && !requestExactSafe.test(
                                new McpSnapshotAccess.View(generation, icu.funkye.clever.auth.Principal.bootstrap()),
                                request)) return legacy;
                try {
                    if (extension) policy.requireProductionSafeExecution();
                    else policy.requireProductionSafeMcpMethod(method);
                    if (!governance.globallyEmpty()
                            && !(governance.available()
                                    && gateway.upstream().governanceService() != null
                                    && gateway.upstream().governanceService().localEnabled())) return legacy;
                } catch (IllegalStateException unsupported) {
                    return legacy;
                }
                return new Router.McpHttpSelection(
                        new Router.McpHttpSnapshot(
                                generation,
                                selected.snapshot()::get,
                                localFetch && pluginPipeline.globallyEnabled(policy.runtime())
                                        ? policy.runtime()
                                        : null),
                        kind);
            });
            router.post(
                    "/mcp",
                    securityAudit.authentication(
                            Operation.MCP,
                            request -> warmup.handleMcp(
                                    request, isResourceList(request) ? rootListRouter : rootToolRouter)));
            router.post(
                    "/servers/{id}/mcp",
                    securityAudit.authentication(
                            Operation.MCP,
                            request -> isResourceList(request)
                                    ? virtualListRouter.handle(request)
                                    : virtualToolRouter.handle(request)));
        }
        LlmBudgetNotifier budgetNotifier = null;
        LlmBackgroundHealth backgroundHealth = null;
        LlmRequestExplanationCleanup explanationCleanup = null;
        WebSocketEndpoint realtime = null;
        LlmCallerAccess managementLlmCallers = null;
        LlmCallerStore llm = stores.find(LlmCallerStore.class).orElse(null);
        if (llm != null) {
            var oidcCallers = LlmOidcCallers.fromSystem(config, core.apacheHttp());
            var targets = new UpstreamTargetPolicy(
                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
            var client = lifecycle.own(
                    ApplicationLifecycle.Resource.LLM_HTTP,
                    new ApacheLlmTransport(core.apacheHttp(), config.upstreamConnectTimeout()));
            var llmSnapshot = openLlmSnapshot(stores, lifecycle);
            if (llmSnapshot != null && pluginPipeline.hasInstalledPlugins()) {
                icu.funkye.clever.llm.LlmHttpPluginSnapshot.configure(router, pluginPipeline, llmSnapshot::get);
            }
            var durableUsage = stores.require(LlmUsageStore.class);
            LlmUsageStore usage = durableUsage;
            if (durableUsage instanceof JdbcLlmUsageStore jdbcUsage) {
                if (llmSnapshot != null) {
                    var queue = lifecycle.own(
                            ApplicationLifecycle.Resource.LLM_USAGE_QUEUE, new LlmUsageWriteQueue(platformMetrics));
                    var prices = lifecycle.own(
                            ApplicationLifecycle.Resource.LLM_PRICE_SNAPSHOT, new LlmPriceSnapshot(jdbcUsage));
                    usage = lifecycle.own(
                            ApplicationLifecycle.Resource.LLM_EXPLANATION_LOOKUP,
                            LlmAsyncUsageStore.fromSystem(jdbcUsage, queue, prices, config, platformMetrics));
                }
                var datadog = LlmDatadogUsageExporter.fromSystem(client, jdbcUsage, platformMetrics);
                if (datadog != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_DATADOG_USAGE, datadog);
                var sls = LlmSlsUsageExporter.fromSystem(client, jdbcUsage, platformMetrics);
                if (sls != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_SLS_USAGE, sls);
                var s3 = LlmS3UsageExporter.fromSystem(client, jdbcUsage, platformMetrics);
                if (s3 != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_S3_USAGE, s3);
                var compatible =
                        LlmObjectUsageExporter.compatibleFromSystem(client, jdbcUsage, platformMetrics, targets);
                if (compatible != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_S3_COMPAT_USAGE, compatible);
                var gcs = LlmObjectUsageExporter.gcsFromSystem(client, jdbcUsage, platformMetrics, targets);
                if (gcs != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_GCS_USAGE, gcs);
                var azure = LlmObjectUsageExporter.azureFromSystem(client, jdbcUsage, platformMetrics, targets);
                if (azure != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_AZURE_BLOB_USAGE, azure);
            }
            var sharedChatCache = stores.find(LlmSharedChatCache.class)
                    .map(LlmJdbcChatCache.class::cast)
                    .orElse(null);
            explanationCleanup = lifecycle.own(
                    ApplicationLifecycle.Resource.LLM_EXPLANATION_CLEANUP,
                    new LlmRequestExplanationCleanup(usage, sharedChatCache));
            budgetNotifier = LlmBudgetNotifier.fromSystem(usage.spend(), client, targets);
            if (budgetNotifier != null)
                lifecycle.own(ApplicationLifecycle.Resource.LLM_BUDGET_NOTIFIER, budgetNotifier);
            int requestLimit = Math.min(config.maxRequestBytes(), 1024 * 1024);
            var adapter = lifecycle.own(
                    ApplicationLifecycle.Resource.LLM_STREAMS,
                    new OpenAiChatAdapter(
                            client,
                            config.upstreamRequestTimeout(),
                            requestLimit,
                            config.upstreamMaxResponseBytes(),
                            platformMetrics,
                            usage));
            var registry = stores.find(LlmRegistry.class).orElse(null);
            var callers = llmSnapshot == null
                    ? LlmCallerAccess.fromSystem(
                            auth,
                            llm,
                            targets,
                            oidcCallers,
                            registry,
                            stores.find(LlmProviderAccountStore.class).orElse(null),
                            productionSnapshot == null
                                    ? null
                                    : () -> productionSnapshot.snapshot().get().authentication())
                    : LlmCallerAccess.fromSystemWithSnapshot(
                            auth,
                            llm,
                            targets,
                            oidcCallers,
                            registry,
                            stores.find(LlmProviderAccountStore.class).orElse(null),
                            llmSnapshot::get,
                            usage instanceof LlmAsyncUsageStore async ? async : null);
            managementLlmCallers = callers;
            var jobStore = stores.find(LlmJobStore.class).orElse(null);
            var fileStore = stores.find(LlmFileStore.class).orElse(null);
            LlmJobStore videoStore = jobStore;
            LlmJobStore dataPlaneJobs = jobStore;
            LlmFileStore dataPlaneFiles = fileStore;
            if (llmSnapshot != null && jobStore != null) {
                var videoLoader =
                        icu.funkye.clever.persistence.jdbc.JdbcLlmVideoSnapshotLoader.forVerifiedStores(stores);
                var snapshotSettings = ProductionSnapshotSettings.fromSystem();
                var videoSnapshot = lifecycle.own(
                        ApplicationLifecycle.Resource.LLM_VIDEO_SNAPSHOT,
                        new BoundedSnapshot<>(
                                videoLoader::load,
                                snapshotSettings.refreshInterval(),
                                snapshotSettings.maxStaleness(),
                                java.util.Map::equals,
                                snapshotSettings.outageMaxAge()));
                videoSnapshot.start();
                var resourceQueue = lifecycle.own(
                        ApplicationLifecycle.Resource.LLM_RESOURCE_WRITES,
                        new icu.funkye.clever.llm.LlmResourceWriteQueue(8192, java.time.Duration.ofSeconds(10)));
                videoStore = new icu.funkye.clever.llm.LlmLocalVideoStore(
                        jobStore, resourceQueue, videoSnapshot::get, llmSnapshot::get);
                if (fileStore != null) {
                    var resourceLoader =
                            icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
                    var fileSnapshot = lifecycle.own(
                            ApplicationLifecycle.Resource.LLM_FILE_SNAPSHOT,
                            new BoundedSnapshot<>(
                                    resourceLoader::load,
                                    snapshotSettings.refreshInterval(),
                                    snapshotSettings.maxStaleness(),
                                    java.util.Objects::equals,
                                    snapshotSettings.outageMaxAge()));
                    fileSnapshot.start();
                    dataPlaneFiles = new icu.funkye.clever.llm.LlmLocalFileStore(
                            fileStore, resourceQueue, fileSnapshot::get, llmSnapshot::get);
                    dataPlaneJobs = new icu.funkye.clever.llm.LlmLocalJobStore(
                            jobStore, fileStore, resourceQueue, fileSnapshot::get, llmSnapshot::get);
                }
            }
            backgroundHealth = LlmBackgroundHealth.fromSystem(registry, callers.healthStore(), adapter, targets);
            if (backgroundHealth != null)
                lifecycle.own(ApplicationLifecycle.Resource.LLM_BACKGROUND_HEALTH, backgroundHealth);
            realtime = lifecycle.own(
                    ApplicationLifecycle.Resource.LLM_REALTIME,
                    new LlmRealtime(callers, targets, usage, platformMetrics, config.upstreamConnectTimeout(), client));
            var remoteMedia = icu.funkye.clever.upstream.ApacheRemoteMediaClient.fromSystem(
                    core.apacheHttp(), config.upstreamConnectTimeout());
            if (remoteMedia != null) lifecycle.own(ApplicationLifecycle.Resource.LLM_REMOTE_IMAGES, remoteMedia);
            new OpenAiApi(
                            callers,
                            adapter,
                            requestLimit,
                            config.maxRequestBytes(),
                            secretCipher,
                            telemetry,
                            new LlmChatGuardrails(
                                    new LlmExternalChatInspector(client, targets), LlmGuardrailBindings.fromSystem()),
                            sharedChatCache,
                            remoteMedia,
                            securityAudit)
                    .register(router, dataPlaneFiles, dataPlaneJobs, targets, videoStore);
        }
        McpSnapshotAccess invocationSnapshots = productionSnapshot == null
                ? null
                : authenticateAgainstSnapshot(auth, productionSnapshot.snapshot(), true, Delegation.DATABASE);
        GrpcReflectionService grpcReflection = registerManagement(
                router, core, identity, gateway, plugins, invocationSnapshots, managementLlmCallers, securityAudit);
        registerConfiguration(router, core, identity, gateway, grpcReflection);
        return new Routes(router, directMrtrCleanup, budgetNotifier, backgroundHealth, explanationCleanup, realtime);
    }

    record ProductionSnapshot(
            McpSnapshotAccess access, BoundedSnapshot<JdbcCompositeSnapshotLoader.Snapshot> snapshot) {}

    private static boolean isResourceList(icu.funkye.clever.routing.GatewayRequest request) {
        var methods = request.headerValues("mcp-method");
        return methods.size() == 1
                && (methods.getFirst().equals("resources/list")
                        || methods.getFirst().equals("resources/templates/list")
                        || methods.getFirst().equals("prompts/list")
                        || methods.getFirst().equals("prompts/get")
                        || methods.getFirst().equals("resources/read"));
    }

    /** Avoid pre-parsing ordinary known requests; classify each remaining candidate at most once. */
    static Router.McpMessageKind classifyHttpCandidate(
            GatewayRequest request, java.util.function.Function<GatewayRequest, Router.McpMessageKind> classifier) {
        var headers = request.headerValues("mcp-method");
        if (headers.size() > 1) return null;
        String method = headers.isEmpty() ? null : headers.getFirst();
        if (method != null && MCP_HTTP_NON_CANDIDATE_HEADERS.contains(method)) return null;
        return classifier.apply(request);
    }

    private static ProductionSnapshot openResourceListSnapshot(
            ApplicationComponents.Core core,
            AuthService auth,
            ApplicationLifecycle lifecycle,
            ProductionSnapshotSettings settings)
            throws Exception {
        var loader = JdbcCompositeSnapshotLoader.forVerifiedResourcePromptLists(
                core.stores(), core.secretCipher(), auth.oidcConfigured());
        var snapshot = startProductionSnapshot(
                lifecycle, ApplicationLifecycle.Resource.RESOURCE_LIST_SNAPSHOT, loader, settings);
        return new ProductionSnapshot(
                authenticateAgainstSnapshot(auth, snapshot, true, settings.delegation()), snapshot);
    }

    static ProductionSnapshot openProductionSnapshot(
            ApplicationComponents.Core core, AuthService auth, ApplicationLifecycle lifecycle) throws Exception {
        return openProductionSnapshot(core, auth, lifecycle, ProductionSnapshotSettings.fromSystem());
    }

    static ProductionSnapshot openProductionSnapshot(
            ApplicationComponents.Core core,
            AuthService auth,
            ApplicationLifecycle lifecycle,
            ProductionSnapshotSettings settings)
            throws Exception {
        if (!settings.enabled()) return null;
        JdbcCompositeSnapshotStoreDomain.Verified domain;
        icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities pluginCapabilities;
        JdbcGovernanceSnapshotLoader.Capabilities governanceCapabilities;
        try {
            domain = JdbcCompositeSnapshotStoreDomain.verify(core.stores());
            pluginCapabilities = JdbcPluginSnapshotStoreDomain.verify(core.stores(), domain.primary());
            governanceCapabilities = JdbcGovernanceSnapshotStoreDomain.verify(core.stores(), domain.primary());
        } catch (IllegalStateException unsupported) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/ApplicationRoutes.java:524", unsupported);
            if (settings.explicit()) throw unsupported;
            LOG.warn("Production MCP snapshot is unavailable for this storage backend; using established routes");
            return null;
        }
        var loader = auth.oidcConfigured()
                ? JdbcCompositeSnapshotLoader.withOidcCandidates(
                        domain.primary(),
                        core.secretCipher(),
                        domain.capabilities(),
                        domain.workload(),
                        pluginCapabilities,
                        governanceCapabilities)
                : new JdbcCompositeSnapshotLoader(
                        domain.primary(),
                        core.secretCipher(),
                        domain.capabilities(),
                        domain.workload(),
                        pluginCapabilities,
                        governanceCapabilities);
        var snapshot =
                startProductionSnapshot(lifecycle, ApplicationLifecycle.Resource.PRODUCTION_SNAPSHOT, loader, settings);
        return new ProductionSnapshot(
                authenticateAgainstSnapshot(auth, snapshot, false, settings.delegation()), snapshot);
    }

    private static McpSnapshotAccess authenticateAgainstSnapshot(
            AuthService auth,
            BoundedSnapshot<JdbcCompositeSnapshotLoader.Snapshot> snapshot,
            boolean recheckAfterAuth,
            Delegation delegation) {
        return new McpSnapshotAccess() {
            @Override
            public View current(icu.funkye.clever.routing.GatewayRequest request) throws Exception {
                return current(request, null);
            }

            @Override
            public View current(icu.funkye.clever.routing.GatewayRequest request, View previous) throws Exception {
                var current = snapshot.get();
                AuthService.McpAuthentication authentication;
                try {
                    authentication = auth.authenticateMcpSnapshot(
                            request,
                            current.authentication(),
                            previous == null ? Router.verifiedMcpCredential(current) : previous.verified(),
                            delegation);
                } catch (icu.funkye.clever.auth.AuthenticationException failure) {
                    // Verification may have waited on JWKS even when it rejected the token.
                    // Never turn a changed or expired generation into an authentication fallback.
                    if (recheckAfterAuth) requireCurrentGeneration(current);
                    throw failure;
                }
                // External OIDC verification can wait for JWKS while the snapshot changes or expires.
                if (recheckAfterAuth) requireCurrentGeneration(current);
                return new View(current, authentication.principal(), authentication.verified());
            }

            private void requireCurrentGeneration(JdbcCompositeSnapshotLoader.Snapshot authenticated) {
                if (snapshot.get() != authenticated) {
                    throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                }
            }
        };
    }

    private static BoundedSnapshot<JdbcCompositeSnapshotLoader.Snapshot> startProductionSnapshot(
            ApplicationLifecycle lifecycle,
            ApplicationLifecycle.Resource resource,
            JdbcCompositeSnapshotLoader loader,
            ProductionSnapshotSettings settings)
            throws Exception {
        var snapshot = lifecycle.own(
                resource,
                new BoundedSnapshot<>(
                        loader::load,
                        settings.refreshInterval(),
                        settings.maxStaleness(),
                        JdbcCompositeSnapshotLoader.Snapshot::sameData,
                        settings.outageMaxAge()));
        snapshot.start();
        return snapshot;
    }

    private static BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> openLlmSnapshot(
            icu.funkye.clever.persistence.StoreRegistry stores, ApplicationLifecycle lifecycle) throws Exception {
        return openLlmSnapshot(stores, lifecycle, ProductionSnapshotSettings.fromSystem());
    }

    static BoundedSnapshot<JdbcLlmCompositeSnapshotLoader.Snapshot> openLlmSnapshot(
            icu.funkye.clever.persistence.StoreRegistry stores,
            ApplicationLifecycle lifecycle,
            ProductionSnapshotSettings settings)
            throws Exception {
        boolean jdbc = stores.find(LlmUsageStore.class).orElse(null) instanceof JdbcLlmUsageStore;
        if (!settings.enabled() && !jdbc) return null;
        JdbcLlmCompositeSnapshotLoader loader;
        try {
            loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
        } catch (IllegalStateException unsupported) {
            if (jdbc || settings.explicit()) throw unsupported;
            LOG.warn("Production LLM snapshot is unavailable for this storage backend; using established routes");
            return null;
        }
        var snapshot = lifecycle.own(
                ApplicationLifecycle.Resource.LLM_ROUTE_SNAPSHOT,
                new BoundedSnapshot<>(
                        loader::load,
                        settings.refreshInterval(),
                        settings.maxStaleness(),
                        JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                        settings.outageMaxAge(),
                        JdbcLlmCompositeSnapshotLoader.Snapshot::preparePublication));
        snapshot.start();
        return snapshot;
    }

    private static GrpcReflectionService registerManagement(
            Router router,
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins pluginComponents,
            McpSnapshotAccess snapshotAccess,
            LlmCallerAccess llmCallers,
            SecurityAuditService securityAudit)
            throws Exception {
        GrpcReflectionService grpcReflection = registerGatewayManagement(
                router, core, identity, gateway, pluginComponents, snapshotAccess, llmCallers, securityAudit);
        registerIdentityManagement(router, core, identity, gateway, securityAudit);
        registerCatalogManagement(router, core, identity, gateway, pluginComponents, securityAudit);
        return grpcReflection;
    }

    private static GrpcReflectionService registerGatewayManagement(
            Router router,
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins pluginComponents,
            McpSnapshotAccess snapshotAccess,
            LlmCallerAccess llmCallers,
            SecurityAuditService securityAudit)
            throws Exception {
        CleverConfig config = core.config();
        RegistryStore store = core.store();
        ServerStore serverStore = core.serverStore();
        LocalCatalogStore localCatalog = core.localCatalog();
        A2AAgentStore a2aAgents = core.a2aAgents();
        GrpcServiceStore grpcServices = core.grpcServices();
        ServerRegistryService serverRegistry = core.serverRegistry();
        RegistryChangePublisher registryChanges = core.registryChanges();
        WorkloadStore workloadStore = identity.workloadStore();
        IdentityStore identities = identity.identities();
        AuthService auth = identity.auth();
        AuditTrailService audit = gateway.audit();
        GatewayRegistryService gatewayRegistry = gateway.gatewayRegistry();
        A2AExecutor a2aExecutor = gateway.a2aExecutor();
        UpstreamTargetPolicy grpcTargets = gateway.grpcTargets();
        GrpcMcpToolProvider grpcTools = gateway.grpcTools();
        PluginPipeline pluginPipeline = pluginComponents.pluginPipeline();
        McpAppsPolicy mcpAppsPolicy = pluginComponents.mcpAppsPolicy();
        new ManagementApi(store, gatewayRegistry, auth, identities, registryChanges, localCatalog, audit)
                .register(router);
        if (localCatalog != null) {
            new LocalCatalogManagementApi(
                            localCatalog,
                            serverStore,
                            auth,
                            identities,
                            registryChanges,
                            audit,
                            new OpenApiSchemaCompatibilityService(config, core.apacheHttp()),
                            mcpAppsPolicy)
                    .register(router);
            LocalToolPreviewApi.fromSystem(
                            localCatalog, store, serverStore, auth, mcpAppsPolicy, pluginPipeline, a2aAgents, grpcTools)
                    .register(router);
        }
        core.stores().find(LlmRegistry.class).ifPresent(registry -> {
            var management = new LlmManagementApi(
                    auth,
                    registry,
                    new UpstreamTargetPolicy(
                            config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks()),
                    audit,
                    llmCallers);
            management.register(
                    router,
                    core.stores().require(LlmUsageStore.class),
                    core.stores().require(LlmQuotaStore.class));
            core.stores()
                    .find(LlmProviderAccountStore.class)
                    .ifPresent(accounts -> management.registerProviderAccounts(router, accounts));
        });
        if (a2aAgents != null) {
            UpstreamTargetPolicy a2aTargets = new UpstreamTargetPolicy(
                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
            new A2AManagementApi(
                            a2aAgents,
                            serverStore,
                            auth,
                            identities,
                            a2aExecutor,
                            a2aTargets,
                            registryChanges,
                            audit,
                            gateway.dataPlaneAudit(),
                            snapshotAccess)
                    .register(router, securityAudit);
        }
        GrpcReflectionService grpcReflection = grpcServices == null
                ? null
                : new GrpcReflectionService(grpcServices, new GrpcReflectionClient(grpcTargets));
        if (grpcServices != null) {
            new GrpcManagementApi(
                            grpcServices,
                            serverStore,
                            auth,
                            identities,
                            grpcTargets,
                            grpcReflection,
                            registryChanges,
                            audit)
                    .register(router);
        }
        new ServerManagementApi(serverStore, serverRegistry, auth, identities, registryChanges, audit, workloadStore)
                .register(router);
        return grpcReflection;
    }

    private static void registerIdentityManagement(
            Router router,
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            SecurityAuditService securityAudit)
            throws Exception {
        CleverConfig config = core.config();
        RegistryStore store = core.store();
        ApiTokenStore tokenStore = identity.tokenStore();
        WorkloadStore workloadStore = identity.workloadStore();
        WorkloadCredentialService workloadCredentials = identity.workloadCredentials();
        IdentityStore identities = identity.identities();
        LoginProtectionStore loginProtection = identity.loginProtection();
        LoginProtectionSettings loginProtectionSettings = identity.loginProtectionSettings();
        PasswordPolicy passwordPolicy = identity.passwordPolicy();
        PasswordResetService passwordResetService = identity.passwordResetService();
        SessionTokenService sessions = identity.sessions();
        LocalCredentialStore localCredentials = identity.localCredentials();
        LocalJwtService jwt = identity.jwt();
        AuthService auth = identity.auth();
        AuditTrailService audit = gateway.audit();
        GatewayOAuthStore gatewayOAuthStore = gateway.gatewayOAuthStore();
        GatewayOAuthTokenProvider gatewayOAuth = gateway.gatewayOAuth();
        GatewayRegistryService gatewayRegistry = gateway.gatewayRegistry();
        new TokenApi(
                        auth,
                        tokenStore,
                        jwt,
                        audit,
                        core.stores().find(LlmCallerStore.class).orElse(null))
                .register(router);
        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings, sessions)
                .register(router, securityAudit);
        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings, passwordPolicy)
                .register(router);
        new PasswordResetApi(passwordResetService).register(router, securityAudit);
        new GatewayOAuthApi(auth, store, gatewayOAuth, gatewayOAuthStore, gatewayRegistry, audit).register(router);
        new IdentityAdminApi(auth, identities, audit, passwordPolicy).register(router);
        new WorkloadManagementApi(auth, workloadStore, workloadCredentials, audit).register(router);
    }

    private static void registerCatalogManagement(
            Router router,
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins pluginComponents,
            SecurityAuditService securityAudit)
            throws Exception {
        CleverConfig config = core.config();
        PlatformRuntimeMetrics platformMetrics = core.platformMetrics();
        RegistryStore store = core.store();
        ServerStore serverStore = core.serverStore();
        LocalCatalogStore localCatalog = core.localCatalog();
        A2AAgentStore a2aAgents = core.a2aAgents();
        TaskStore taskStore = core.taskStore();
        IdentityStore identities = identity.identities();
        AuthService auth = identity.auth();
        AuditTrailStore auditStore = gateway.auditStore();
        AuditTrailService audit = gateway.audit();
        DataPlaneAuditService dataPlaneAudit = gateway.dataPlaneAudit();
        OAuthRuntimeMetrics oauthMetrics = gateway.oauthMetrics();
        GatewayGovernanceStore gatewayGovernanceStore = gateway.gatewayGovernanceStore();
        McpUpstreamClient upstream = gateway.upstream();
        GatewayRegistryService gatewayRegistry = gateway.gatewayRegistry();
        RootService roots = gateway.roots();
        LocalToolExecutor localToolExecutor = gateway.localToolExecutor();
        A2AExecutor a2aExecutor = gateway.a2aExecutor();
        GrpcMcpToolProvider grpcTools = gateway.grpcTools();
        PluginRuntimeStore pluginRuntimeStore = pluginComponents.pluginRuntimeStore();
        PluginRegistry plugins = pluginComponents.plugins();
        ToolPluginBindingStore toolPluginBindings = pluginComponents.toolPluginBindings();
        A2AAgentPluginBindingStore a2aPluginBindings = pluginComponents.a2aPluginBindings();
        PluginPipeline pluginPipeline = pluginComponents.pluginPipeline();
        McpAppsPolicy mcpAppsPolicy = pluginComponents.mcpAppsPolicy();
        AppBridgeSessionService appBridgeSessionService = pluginComponents.appBridgeSessionService();
        new SearchApi(auth, store, identities, serverStore, roots, localCatalog, a2aAgents).register(router);
        new CatalogApi(auth, store, gatewayRegistry, identities, config).register(router);
        new PluginApi(auth, plugins, pluginRuntimeStore, audit).register(router);
        if (toolPluginBindings != null) {
            new ToolPluginBindingApi(auth, identities, plugins, toolPluginBindings, audit).register(router);
        }
        if (a2aPluginBindings != null) {
            new A2AAgentPluginBindingApi(auth, identities, plugins, a2aPluginBindings, audit).register(router);
        }
        if (gatewayGovernanceStore != null) {
            new GatewayGovernanceApi(
                            auth,
                            store,
                            gatewayGovernanceStore,
                            audit,
                            gateway.upstream().governanceService())
                    .register(router);
        }
        new AppBridgeApi(
                        auth,
                        serverStore,
                        mcpAppsPolicy,
                        appBridgeSessionService,
                        scopedServer -> new AuditedAppBridgeScopedMcpService(
                                new RegistryMcpGatewayService(
                                        store,
                                        upstream,
                                        taskStore,
                                        serverStore,
                                        scopedServer,
                                        localCatalog,
                                        localToolExecutor,
                                        a2aAgents,
                                        a2aExecutor,
                                        platformMetrics,
                                        grpcTools,
                                        mcpAppsPolicy,
                                        pluginPipeline),
                                dataPlaneAudit,
                                scopedServer.id()))
                .register(router, securityAudit);
        new RootApi(auth, roots, audit).register(router);
        new MetricsApi(auth, platformMetrics, oauthMetrics).register(router);
        new AuditApi(auth, auditStore, audit).register(router);
    }

    private static void registerConfiguration(
            Router router,
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            GrpcReflectionService grpcReflection)
            throws Exception {
        CleverConfig config = core.config();
        StoreRegistry stores = core.stores();
        RegistryStore store = core.store();
        ServerStore serverStore = core.serverStore();
        LocalCatalogStore localCatalog = core.localCatalog();
        A2AAgentStore a2aAgents = core.a2aAgents();
        GrpcServiceStore grpcServices = core.grpcServices();
        ServerRegistryService serverRegistry = core.serverRegistry();
        RegistryChangePublisher registryChanges = core.registryChanges();
        IdentityStore identities = identity.identities();
        AuthService auth = identity.auth();
        AuditTrailService audit = gateway.audit();
        GatewayRegistryService gatewayRegistry = gateway.gatewayRegistry();
        RootService roots = gateway.roots();
        UpstreamTargetPolicy grpcTargets = gateway.grpcTargets();
        String sourceGateway =
                (config.tcpTlsEnabled() ? "https" : "http") + "://" + config.host() + ":" + config.tcpPort();
        ConfigurationExportService configurationExports = new ConfigurationExportService(
                store,
                serverStore,
                identities,
                roots,
                localCatalog,
                a2aAgents,
                grpcServices,
                config.mcpProtocolVersion(),
                sourceGateway,
                config.effectiveExportSecret());
        ImportStatusStore importStatuses = stores.require(ImportStatusStore.class);
        int expiredImports = importStatuses.deleteCompletedOlderThan(
                System.currentTimeMillis() - java.time.Duration.ofHours(24).toMillis());
        if (expiredImports > 0) LOG.info("Removed {} completed import status records older than 24h", expiredImports);
        ConfigurationImportService configurationImports = new ConfigurationImportService(
                store,
                serverStore,
                identities,
                roots,
                config.effectiveExportSecret(),
                gatewayRegistry,
                serverRegistry,
                registryChanges,
                importStatuses,
                localCatalog,
                a2aAgents,
                grpcServices,
                grpcTargets,
                grpcReflection);
        new ConfigurationApi(auth, configurationExports, configurationImports, audit).register(router);
    }
}
