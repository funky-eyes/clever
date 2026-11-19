package icu.funkye.clever;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AExecutor;
import icu.funkye.clever.a2a.A2AManagementApi;
import icu.funkye.clever.audit.AuditApi;
import icu.funkye.clever.audit.AuditRetentionService;
import icu.funkye.clever.audit.AuditRetentionSettings;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.audit.AuditedAppBridgeScopedMcpService;
import icu.funkye.clever.audit.AuditedMcpGatewayService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthApi;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityAdminApi;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.LoginProtectionSettings;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.PasswordApi;
import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.PasswordPolicy;
import icu.funkye.clever.auth.PasswordPolicySettings;
import icu.funkye.clever.auth.PasswordResetApi;
import icu.funkye.clever.auth.PasswordResetNotifier;
import icu.funkye.clever.auth.PasswordResetService;
import icu.funkye.clever.auth.PasswordResetSettings;
import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.SmtpPasswordResetNotifier;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadManagementApi;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.catalog.CatalogApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.configuration.ConfigurationApi;
import icu.funkye.clever.configuration.ConfigurationExportService;
import icu.funkye.clever.configuration.ConfigurationImportService;
import icu.funkye.clever.configuration.ImportStatusStore;
import icu.funkye.clever.governance.GatewayGovernanceApi;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.grpc.GrpcDynamicInvoker;
import icu.funkye.clever.grpc.GrpcManagementApi;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcReflectionClient;
import icu.funkye.clever.grpc.GrpcReflectionService;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.JqWorkerMain;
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
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.AppBridgeApi;
import icu.funkye.clever.mcpapps.AppBridgeSessionCleanupService;
import icu.funkye.clever.mcpapps.AppBridgeSessionService;
import icu.funkye.clever.mcpapps.AppBridgeSessionStore;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.mcpapps.McpAppsSettings;
import icu.funkye.clever.oauth.GatewayOAuthApi;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.observability.MetricsApi;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StorageBackend;
import icu.funkye.clever.persistence.StorageBackendFactory;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.A2AAgentPluginBindingApi;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.ExternalMcpPluginSettings;
import icu.funkye.clever.plugins.PluginApi;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingApi;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.plugins.builtin.CircuitBreakerPlugin;
import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;
import icu.funkye.clever.plugins.builtin.RateLimiterPlugin;
import icu.funkye.clever.plugins.builtin.RetryWithBackoffPlugin;
import icu.funkye.clever.plugins.builtin.SQLSanitizer;
import icu.funkye.clever.plugins.builtin.SchemaGuardPlugin;
import icu.funkye.clever.plugins.builtin.SecretsDetection;
import icu.funkye.clever.ratelimit.DistributedRateLimitPlugin;
import icu.funkye.clever.ratelimit.RateLimitSettings;
import icu.funkye.clever.ratelimit.RateLimitStore;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.roots.RootApi;
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.search.SearchApi;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.security.SecretMaintenance;
import icu.funkye.clever.server.CleverServer;
import icu.funkye.clever.servers.ServerManagementApi;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.servers.VirtualServerMcpHandler;
import icu.funkye.clever.subscriptions.NotificationJournal;
import icu.funkye.clever.subscriptions.NotificationJournalRetentionService;
import icu.funkye.clever.subscriptions.NotificationOutboxDispatcher;
import icu.funkye.clever.subscriptions.NotificationOutboxDispatcherSettings;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskCleanupService;
import icu.funkye.clever.tasks.TaskCleanupSettings;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CleverApplication {
    private static final Logger LOG = LoggerFactory.getLogger(CleverApplication.class);

    private CleverApplication() {}

    public static void main(String[] args) throws Exception {
        if (JqWorkerMain.isWorkerInvocation(args)) {
            JqWorkerMain.run();
            return;
        }
        CleverConfig config = CleverConfig.fromSystem();
        SecretCipher secretCipher = SecretCipher.fromBase64(config.encryptionKey());
        PlatformRuntimeMetrics platformMetrics = new PlatformRuntimeMetrics();
        StorageBackend storage = StorageBackendFactory.open(config, secretCipher, platformMetrics);
        StoreRegistry stores = storage.stores();
        RegistryStore store = stores.require(RegistryStore.class);
        ServerStore serverStore = stores.require(ServerStore.class);
        LocalCatalogStore localCatalog = stores.find(LocalCatalogStore.class).orElse(null);
        A2AAgentStore a2aAgents = stores.find(A2AAgentStore.class).orElse(null);
        GrpcServiceStore grpcServices = stores.find(GrpcServiceStore.class).orElse(null);
        ServerRegistryService serverRegistry =
                new ServerRegistryService(serverStore, store, localCatalog, a2aAgents, grpcServices);
        TaskStore taskStore = stores.require(TaskStore.class);
        TaskCleanupService taskCleanup =
                new TaskCleanupService(taskStore, TaskCleanupSettings.fromSystem(), platformMetrics);
        NotificationJournal notificationJournal = stores.require(NotificationJournal.class);
        NotificationOutboxDispatcher notificationOutboxDispatcher = new NotificationOutboxDispatcher(
                notificationJournal, NotificationOutboxDispatcherSettings.fromSystem(), platformMetrics);
        NotificationJournalRetentionService notificationJournalRetention =
                new NotificationJournalRetentionService(notificationJournal, config.notificationJournalRetention());
        RegistryChangePublisher registryChanges = new RegistryChangePublisher(notificationJournal, store, serverStore);
        ApiTokenStore tokenStore = stores.require(ApiTokenStore.class);
        WorkloadStore workloadStore = stores.require(WorkloadStore.class);
        WorkloadCredentialStore workloadCredentialStore = stores.require(WorkloadCredentialStore.class);
        WorkloadCredentialService workloadCredentials =
                new WorkloadCredentialService(workloadStore, workloadCredentialStore);
        IdentityStore identities = stores.require(IdentityStore.class);
        LoginProtectionStore loginProtection = stores.require(LoginProtectionStore.class);
        LoginProtectionSettings loginProtectionSettings = LoginProtectionSettings.fromSystem();
        PasswordPolicy passwordPolicy = new PasswordPolicy(PasswordPolicySettings.fromSystem());
        PasswordResetSettings passwordResetSettings = PasswordResetSettings.fromSystem();
        PasswordResetStore passwordResets = stores.require(PasswordResetStore.class);
        PasswordResetNotifier passwordResetNotifier =
                passwordResetSettings.smtp().enabled()
                        ? new SmtpPasswordResetNotifier(passwordResetSettings.smtp())
                        : PasswordResetNotifier.disabled();
        PasswordResetService passwordResetService = new PasswordResetService(
                identities, passwordResets, passwordPolicy, passwordResetSettings, passwordResetNotifier);
        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
        LocalCredentialStore localCredentials = stores.require(LocalCredentialStore.class);
        identities.ensureBuiltInRoles();
        seedBootstrapAdmin(config, identities, passwordPolicy);
        LocalJwtService jwt = new LocalJwtService(config.jwtSecret());
        AuthService auth = new AuthService(config, jwt, tokenStore, identities, sessions, workloadCredentials);
        TelemetryTracer telemetry = TelemetryTracer.fromSystem(platformMetrics);
        AuditTrailStore auditStore = stores.require(AuditTrailStore.class);
        AuditTrailService audit = new AuditTrailService(auditStore, identities, platformMetrics);
        DataPlaneAuditService dataPlaneAudit = DataPlaneAuditService.fromSystem(audit);
        AuditRetentionService auditRetention =
                new AuditRetentionService(auditStore, AuditRetentionSettings.fromSystem());
        SecretMaintenance secretMaintenance =
                stores.find(SecretMaintenance.class).orElse(null);
        GatewayOAuthStore gatewayOAuthStore =
                stores.find(GatewayOAuthStore.class).orElse(null);
        OAuthRuntimeMetrics oauthMetrics = new OAuthRuntimeMetrics();
        GatewayOAuthTokenProvider gatewayOAuth = new GatewayOAuthTokenProvider(config, gatewayOAuthStore, oauthMetrics);
        GatewayGovernanceStore gatewayGovernanceStore =
                stores.find(GatewayGovernanceStore.class).orElse(null);
        GatewayGovernanceService gatewayGovernance =
                gatewayGovernanceStore == null ? null : new GatewayGovernanceService(gatewayGovernanceStore);
        McpUpstreamClient upstream =
                new McpUpstreamClient(config, gatewayOAuth, platformMetrics, telemetry, gatewayGovernance);
        GatewayRegistryService gatewayRegistry = new GatewayRegistryService(store, upstream, registryChanges);
        SubscriptionService subscriptions = new SubscriptionService(
                auth,
                config.authRequired(),
                store,
                serverStore,
                taskStore,
                upstream,
                notificationJournal,
                config,
                platformMetrics);
        RootService roots = new RootService(config);
        LocalToolExecutor localToolExecutor =
                localCatalog == null ? null : new LocalToolExecutor(config, platformMetrics);
        A2AExecutor a2aExecutor = a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry);
        UpstreamTargetPolicy grpcTargets = grpcServices == null
                ? null
                : new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        GrpcMcpToolProvider grpcTools = grpcServices == null
                ? null
                : new GrpcMcpToolProvider(grpcServices, new GrpcDynamicInvoker(grpcTargets));

        java.util.ArrayList<CleverPlugin> configuredPlugins =
                new java.util.ArrayList<>(ExternalMcpPluginSettings.fromSystem(upstream));
        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        RateLimitStore rateLimitStore = stores.find(RateLimitStore.class).orElse(null);
        // ContextForge-compatible tool policies are installed but disabled globally; a durable team/tool binding
        // supplies their mode, priority, and config on each invocation.
        configuredPlugins.add(new OutputLengthGuardPlugin());
        configuredPlugins.add(new SecretsDetection());
        configuredPlugins.add(new SQLSanitizer());
        configuredPlugins.add(new SchemaGuardPlugin());
        configuredPlugins.add(new RetryWithBackoffPlugin());
        ToolCircuitBreakerStore toolCircuitBreakerStore =
                stores.find(ToolCircuitBreakerStore.class).orElse(null);
        if (toolCircuitBreakerStore != null) configuredPlugins.add(new CircuitBreakerPlugin(toolCircuitBreakerStore));
        if (rateLimitStore != null) {
            configuredPlugins.add(new RateLimiterPlugin(rateLimitStore));
            // Existing environment-backed whole-MCP limiter remains independent from per-tool bindings.
            configuredPlugins.add(new DistributedRateLimitPlugin(rateLimitSettings, rateLimitStore));
        }
        PluginRuntimeStore pluginRuntimeStore =
                stores.find(PluginRuntimeStore.class).orElse(null);
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins, pluginRuntimeStore);
        ToolPluginBindingStore toolPluginBindings =
                stores.find(ToolPluginBindingStore.class).orElse(null);
        A2AAgentPluginBindingStore a2aPluginBindings =
                stores.find(A2AAgentPluginBindingStore.class).orElse(null);
        PluginPipeline pluginPipeline = new PluginPipeline(
                plugins, PluginExecutionSettings.fromSystem(), toolPluginBindings, a2aPluginBindings);
        McpAppsSettings mcpAppsSettings = McpAppsSettings.fromSystem();
        McpAppsPolicy mcpAppsPolicy = new McpAppsPolicy(mcpAppsSettings.enabled());
        AppBridgeSessionStore appBridgeSessions = stores.require(AppBridgeSessionStore.class);
        AppBridgeSessionCleanupService appBridgeCleanup =
                new AppBridgeSessionCleanupService(appBridgeSessions, mcpAppsSettings);
        AppBridgeSessionService appBridgeSessionService =
                new AppBridgeSessionService(mcpAppsPolicy, appBridgeSessions, mcpAppsSettings.sessionTtl());
        Router router = new Router(platformMetrics, telemetry, pluginPipeline);
        router.get(
                "/health",
                request -> GatewayResponse.json(
                        200, "{\"status\":\"UP\",\"name\":\"clever\",\"protocol\":\"2026-07-28\"}"));
        DirectProxySettings directProxySettings = DirectProxySettings.fromSystem();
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
        DirectProxyMrtrCleanupService directMrtrCleanup =
                directMrtrStore == null ? null : new DirectProxyMrtrCleanupService(directMrtrStore);
        router.get("/", request -> GatewayResponse.redirect("/console/"));
        router.getPrefix("/console/", request -> GatewayResponse.classpathAsset(request.path(), "/static/"));
        router.post(
                "/mcp",
                new McpGatewayHandler(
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
                        pluginPipeline));
        router.post(
                "/servers/{id}/mcp",
                new VirtualServerMcpHandler(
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
                        dataPlaneAudit));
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
                            new OpenApiSchemaCompatibilityService(config),
                            mcpAppsPolicy)
                    .register(router);
            LocalToolPreviewApi.fromSystem(
                            localCatalog, store, serverStore, auth, mcpAppsPolicy, pluginPipeline, a2aAgents, grpcTools)
                    .register(router);
        }
        if (a2aAgents != null) {
            UpstreamTargetPolicy a2aTargets = new UpstreamTargetPolicy(
                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
            new A2AManagementApi(
                            a2aAgents, serverStore, auth, identities, a2aExecutor, a2aTargets, registryChanges, audit)
                    .register(router);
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
        new TokenApi(auth, tokenStore, jwt, audit).register(router);
        new AuthApi(identities, jwt, config, loginProtection, loginProtectionSettings, sessions).register(router);
        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings, passwordPolicy)
                .register(router);
        new PasswordResetApi(passwordResetService).register(router);
        new GatewayOAuthApi(auth, store, gatewayOAuth, gatewayOAuthStore, gatewayRegistry, audit).register(router);
        new IdentityAdminApi(auth, identities, audit, passwordPolicy).register(router);
        new WorkloadManagementApi(auth, workloadStore, workloadCredentials, audit).register(router);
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
            new GatewayGovernanceApi(auth, store, gatewayGovernanceStore, audit).register(router);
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
                .register(router);
        new RootApi(auth, roots, audit).register(router);
        new MetricsApi(auth, platformMetrics, oauthMetrics).register(router);
        new AuditApi(auth, auditStore, audit).register(router);
        String sourceGateway =
                (config.tlsEnabled() ? "https" : "http") + "://" + config.host() + ":" + config.tcpPort();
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

        CleverServer server = new CleverServer(config, router, platformMetrics);
        Runtime.getRuntime()
                .addShutdownHook(Thread.ofPlatform().name("clever-shutdown").unstarted(() -> {
                    notificationOutboxDispatcher.close();
                    notificationJournalRetention.close();
                    subscriptions.close();
                    taskCleanup.close();
                    auditRetention.close();
                    appBridgeCleanup.close();
                    if (directMrtrCleanup != null) directMrtrCleanup.close();
                    if (localToolExecutor != null) localToolExecutor.close();
                    pluginPipeline.close();
                    try {
                        server.close();
                    } finally {
                        try {
                            telemetry.close();
                        } finally {
                            storage.close();
                        }
                    }
                }));
        try {
            server.start();
            notificationOutboxDispatcher.start();
            notificationJournalRetention.start();
            taskCleanup.start();
            auditRetention.start();
            appBridgeCleanup.start();
            if (directMrtrCleanup != null) directMrtrCleanup.start();
            LOG.info(
                    "Clever started: tcpPort={}, http3Port={}, workerThreads={}, protocol={}, storage={}/{}, management={}",
                    config.tcpPort(),
                    config.http3Port(),
                    config.workerThreads(),
                    config.mcpProtocolVersion(),
                    storage.backendType(),
                    storage.dialect(),
                    config.managementBootstrapToken().isPresent() ? "bootstrap-token" : "disabled");
            server.await();
        } catch (Throwable t) {
            notificationOutboxDispatcher.close();
            notificationJournalRetention.close();
            subscriptions.close();
            taskCleanup.close();
            auditRetention.close();
            appBridgeCleanup.close();
            if (directMrtrCleanup != null) directMrtrCleanup.close();
            if (localToolExecutor != null) localToolExecutor.close();
            pluginPipeline.close();
            try {
                server.close();
            } finally {
                try {
                    telemetry.close();
                } finally {
                    storage.close();
                }
            }
            throw t;
        }
    }

    private static void seedBootstrapAdmin(CleverConfig config, IdentityStore identities, PasswordPolicy passwordPolicy)
            throws Exception {
        boolean hasUsername = config.bootstrapAdminUsername().isPresent();
        boolean hasPassword = config.bootstrapAdminPassword().isPresent();
        if (hasUsername != hasPassword) {
            throw new IllegalArgumentException(
                    "CLEVER_BOOTSTRAP_ADMIN_USERNAME and CLEVER_BOOTSTRAP_ADMIN_PASSWORD must be configured together");
        }
        if (!hasUsername) return;
        char[] password = config.bootstrapAdminPassword().orElseThrow().toCharArray();
        try {
            passwordPolicy.validate(password);
            identities.ensureBootstrapAdmin(
                    config.bootstrapAdminUsername().orElseThrow(),
                    config.bootstrapAdminEmail().orElse(null),
                    PasswordHasher.hash(password));
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
    }
}
