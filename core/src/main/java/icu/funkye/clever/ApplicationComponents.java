package icu.funkye.clever;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AExecutor;
import icu.funkye.clever.audit.AuditRetentionService;
import icu.funkye.clever.audit.AuditRetentionSettings;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.LoginProtectionSettings;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.OidcAuthenticator;
import icu.funkye.clever.auth.PasswordHasher;
import icu.funkye.clever.auth.PasswordPolicy;
import icu.funkye.clever.auth.PasswordPolicySettings;
import icu.funkye.clever.auth.PasswordResetNotifier;
import icu.funkye.clever.auth.PasswordResetService;
import icu.funkye.clever.auth.PasswordResetSettings;
import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.SmtpPasswordResetNotifier;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.grpc.GrpcDynamicInvoker;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalToolExecutor;
import icu.funkye.clever.mcpapps.AppBridgeSessionCleanupService;
import icu.funkye.clever.mcpapps.AppBridgeSessionService;
import icu.funkye.clever.mcpapps.AppBridgeSessionStore;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.mcpapps.McpAppsSettings;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.observability.OAuthRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StorageBackend;
import icu.funkye.clever.persistence.StorageBackendFactory;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.ExternalMcpPluginSettings;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.PluginRuntimeStore;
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
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.security.SecretMaintenance;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.snapshot.ShadowSnapshotSettings;
import icu.funkye.clever.snapshot.ShadowSnapshotSource;
import icu.funkye.clever.subscriptions.NotificationJournal;
import icu.funkye.clever.subscriptions.NotificationJournalRetentionService;
import icu.funkye.clever.subscriptions.NotificationOutboxDispatcher;
import icu.funkye.clever.subscriptions.NotificationOutboxDispatcherSettings;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.subscriptions.SubscriptionService;
import icu.funkye.clever.tasks.TaskCleanupService;
import icu.funkye.clever.tasks.TaskCleanupSettings;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.GatewayOAuthExchangeCleanupService;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import static icu.funkye.clever.ApplicationLifecycle.Resource.*;

/** Explicit, typed startup assembly shared by JVM and Native runtimes. */
final class ApplicationComponents {
    private ApplicationComponents() {}

    record Core(
            CleverConfig config,
            ApacheHttpRuntime apacheHttp,
            SecretCipher secretCipher,
            PlatformRuntimeMetrics platformMetrics,
            StorageBackend storage,
            StoreRegistry stores,
            RegistryStore store,
            ServerStore serverStore,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            GrpcServiceStore grpcServices,
            ServerRegistryService serverRegistry,
            TaskStore taskStore,
            TaskCleanupService taskCleanup,
            NotificationJournal notificationJournal,
            NotificationOutboxDispatcher notificationOutboxDispatcher,
            NotificationJournalRetentionService notificationJournalRetention,
            RegistryChangePublisher registryChanges) {}

    record Identity(
            ApiTokenStore tokenStore,
            WorkloadStore workloadStore,
            WorkloadCredentialService workloadCredentials,
            IdentityStore identities,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginProtectionSettings,
            PasswordPolicy passwordPolicy,
            PasswordResetService passwordResetService,
            SessionTokenService sessions,
            LocalCredentialStore localCredentials,
            LocalJwtService jwt,
            AuthService auth,
            TelemetryTracer telemetry) {}

    record Gateway(
            AuditTrailStore auditStore,
            AuditTrailService audit,
            DataPlaneAuditService dataPlaneAudit,
            AuditRetentionService auditRetention,
            SecretMaintenance secretMaintenance,
            GatewayOAuthStore gatewayOAuthStore,
            OAuthRuntimeMetrics oauthMetrics,
            GatewayOAuthTokenProvider gatewayOAuth,
            GatewayOAuthExchangeCleanupService gatewayOAuthExchangeCleanup,
            GatewayGovernanceStore gatewayGovernanceStore,
            McpUpstreamClient upstream,
            GatewayRegistryService gatewayRegistry,
            SubscriptionService subscriptions,
            RootService roots,
            LocalToolExecutor localToolExecutor,
            A2AExecutor a2aExecutor,
            UpstreamTargetPolicy grpcTargets,
            GrpcMcpToolProvider grpcTools) {}

    record Plugins(
            PluginRuntimeStore pluginRuntimeStore,
            PluginRegistry plugins,
            ToolPluginBindingStore toolPluginBindings,
            A2AAgentPluginBindingStore a2aPluginBindings,
            PluginPipeline pluginPipeline,
            McpAppsPolicy mcpAppsPolicy,
            AppBridgeSessionCleanupService appBridgeCleanup,
            AppBridgeSessionService appBridgeSessionService) {}

    static Core openCore(ApplicationLifecycle lifecycle) throws Exception {
        return openCore(lifecycle, CleverConfig.fromSystem());
    }

    static Core openCore(ApplicationLifecycle lifecycle, CleverConfig config) throws Exception {
        SecretCipher secretCipher = SecretCipher.fromBase64(config.encryptionKey());
        PlatformRuntimeMetrics platformMetrics = new PlatformRuntimeMetrics();
        StorageBackend storage =
                lifecycle.own(STORAGE, StorageBackendFactory.open(config, secretCipher, platformMetrics));
        StoreRegistry stores = storage.stores();
        openShadowSnapshot(ShadowSnapshotSettings.fromSystem(), stores, lifecycle);
        RegistryStore store = stores.require(RegistryStore.class);
        ServerStore serverStore = stores.require(ServerStore.class);
        LocalCatalogStore localCatalog = stores.find(LocalCatalogStore.class).orElse(null);
        A2AAgentStore a2aAgents = stores.find(A2AAgentStore.class).orElse(null);
        GrpcServiceStore grpcServices = stores.find(GrpcServiceStore.class).orElse(null);
        ServerRegistryService serverRegistry =
                new ServerRegistryService(serverStore, store, localCatalog, a2aAgents, grpcServices);
        TaskStore taskStore = stores.require(TaskStore.class);
        TaskCleanupService taskCleanup = lifecycle.own(
                TASK_CLEANUP, new TaskCleanupService(taskStore, TaskCleanupSettings.fromSystem(), platformMetrics));
        NotificationJournal notificationJournal = stores.require(NotificationJournal.class);
        NotificationOutboxDispatcher notificationOutboxDispatcher = lifecycle.own(
                OUTBOX,
                new NotificationOutboxDispatcher(
                        notificationJournal, NotificationOutboxDispatcherSettings.fromSystem(), platformMetrics));
        NotificationJournalRetentionService notificationJournalRetention = lifecycle.own(
                JOURNAL_RETENTION,
                new NotificationJournalRetentionService(notificationJournal, config.notificationJournalRetention()));
        RegistryChangePublisher registryChanges = new RegistryChangePublisher(notificationJournal, store, serverStore);
        var apacheHttp = lifecycle.own(ApplicationLifecycle.Resource.APACHE_HTTP, new ApacheHttpRuntime());
        return new Core(
                config,
                apacheHttp,
                secretCipher,
                platformMetrics,
                storage,
                stores,
                store,
                serverStore,
                localCatalog,
                a2aAgents,
                grpcServices,
                serverRegistry,
                taskStore,
                taskCleanup,
                notificationJournal,
                notificationOutboxDispatcher,
                notificationJournalRetention,
                registryChanges);
    }

    static BoundedSnapshot<Object> openShadowSnapshot(
            ShadowSnapshotSettings settings, StoreRegistry stores, ApplicationLifecycle lifecycle) throws Exception {
        if (!settings.enabled()) return null;
        ShadowSnapshotSource source = stores.find(ShadowSnapshotSource.class).orElse(null);
        if (source == null) throw new IllegalStateException("Shadow snapshot source is unavailable");
        BoundedSnapshot<Object> snapshot = lifecycle.own(
                SHADOW_SNAPSHOT,
                new BoundedSnapshot<>(
                        source::load,
                        settings.refreshInterval(),
                        settings.maxStaleness(),
                        null,
                        settings.outageMaxAge()));
        snapshot.start();
        return snapshot;
    }

    static Identity openIdentity(Core core, ApplicationLifecycle lifecycle) throws Exception {
        StoreRegistry stores = core.stores();
        CleverConfig config = core.config();
        PlatformRuntimeMetrics platformMetrics = core.platformMetrics();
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
        var oidc = new OidcAuthenticator(config, core.apacheHttp());
        AuthService auth = new AuthService(config, jwt, tokenStore, identities, sessions, workloadCredentials, oidc);
        TelemetryTracer telemetry =
                lifecycle.own(TELEMETRY, TelemetryTracer.fromSystem(platformMetrics, core.apacheHttp()));
        return new Identity(
                tokenStore,
                workloadStore,
                workloadCredentials,
                identities,
                loginProtection,
                loginProtectionSettings,
                passwordPolicy,
                passwordResetService,
                sessions,
                localCredentials,
                jwt,
                auth,
                telemetry);
    }

    static Gateway openGateway(Core core, Identity identity, ApplicationLifecycle lifecycle) throws Exception {
        StoreRegistry stores = core.stores();
        CleverConfig config = core.config();
        PlatformRuntimeMetrics platformMetrics = core.platformMetrics();
        RegistryStore store = core.store();
        ServerStore serverStore = core.serverStore();
        LocalCatalogStore localCatalog = core.localCatalog();
        A2AAgentStore a2aAgents = core.a2aAgents();
        GrpcServiceStore grpcServices = core.grpcServices();
        TaskStore taskStore = core.taskStore();
        NotificationJournal notificationJournal = core.notificationJournal();
        RegistryChangePublisher registryChanges = core.registryChanges();
        IdentityStore identities = identity.identities();
        AuthService auth = identity.auth();
        TelemetryTracer telemetry = identity.telemetry();
        AuditTrailStore auditStore = stores.require(AuditTrailStore.class);
        AuditTrailService audit = new AuditTrailService(
                auditStore,
                identities,
                platformMetrics,
                icu.funkye.clever.audit.ManagementAuditSettings.fromSystem().readsEnabled());
        DataPlaneAuditService dataPlaneAudit =
                lifecycle.own(ApplicationLifecycle.Resource.DATA_PLANE_AUDIT, DataPlaneAuditService.fromSystem(audit));
        AuditRetentionService auditRetention = lifecycle.own(
                AUDIT_RETENTION, new AuditRetentionService(auditStore, AuditRetentionSettings.fromSystem()));
        SecretMaintenance secretMaintenance =
                stores.find(SecretMaintenance.class).orElse(null);
        GatewayOAuthStore gatewayOAuthStore =
                stores.find(GatewayOAuthStore.class).orElse(null);
        OAuthRuntimeMetrics oauthMetrics = new OAuthRuntimeMetrics();
        var apacheHttp = core.apacheHttp();
        GatewayOAuthTokenProvider gatewayOAuth = lifecycle.own(
                ApplicationLifecycle.Resource.OAUTH_PROVIDER,
                new GatewayOAuthTokenProvider(config, gatewayOAuthStore, oauthMetrics, apacheHttp));
        GatewayOAuthExchangeCleanupService gatewayOAuthExchangeCleanup =
                lifecycle.own(OAUTH_EXCHANGE_CLEANUP, new GatewayOAuthExchangeCleanupService(gatewayOAuthStore));
        GatewayGovernanceStore gatewayGovernanceStore =
                stores.find(GatewayGovernanceStore.class).orElse(null);
        var governanceTiming = icu.funkye.clever.snapshot.ProductionSnapshotSettings.fromSystem();
        GatewayGovernanceService gatewayGovernance = gatewayGovernanceStore == null
                ? null
                : lifecycle.own(
                        ApplicationLifecycle.Resource.GOVERNANCE_CACHE,
                        new GatewayGovernanceService(
                                gatewayGovernanceStore,
                                store,
                                governanceTiming.refreshInterval(),
                                governanceTiming.maxStaleness(),
                                governanceTiming.outageMaxAge()));
        McpUpstreamClient upstream = lifecycle.own(
                ApplicationLifecycle.Resource.MCP_UPSTREAM,
                new McpUpstreamClient(config, gatewayOAuth, platformMetrics, telemetry, gatewayGovernance, apacheHttp));
        GatewayRegistryService gatewayRegistry = new GatewayRegistryService(store, upstream, registryChanges);
        SubscriptionService subscriptions = lifecycle.own(
                SUBSCRIPTIONS,
                new SubscriptionService(
                        auth,
                        config.authRequired(),
                        store,
                        serverStore,
                        taskStore,
                        upstream,
                        notificationJournal,
                        config,
                        platformMetrics));
        RootService roots = new RootService(config);
        LocalToolExecutor localToolExecutor = localCatalog == null
                ? null
                : lifecycle.own(LOCAL_TOOLS, new LocalToolExecutor(config, platformMetrics, apacheHttp));
        A2AExecutor a2aExecutor =
                a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry, apacheHttp);
        UpstreamTargetPolicy grpcTargets = grpcServices == null
                ? null
                : new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        GrpcMcpToolProvider grpcTools = grpcServices == null
                ? null
                : new GrpcMcpToolProvider(grpcServices, new GrpcDynamicInvoker(grpcTargets));

        return new Gateway(
                auditStore,
                audit,
                dataPlaneAudit,
                auditRetention,
                secretMaintenance,
                gatewayOAuthStore,
                oauthMetrics,
                gatewayOAuth,
                gatewayOAuthExchangeCleanup,
                gatewayGovernanceStore,
                upstream,
                gatewayRegistry,
                subscriptions,
                roots,
                localToolExecutor,
                a2aExecutor,
                grpcTargets,
                grpcTools);
    }

    static Plugins openPlugins(Core core, Gateway gateway, ApplicationLifecycle lifecycle) throws Exception {
        StoreRegistry stores = core.stores();
        McpUpstreamClient upstream = gateway.upstream();
        java.util.ArrayList<CleverPlugin> configuredPlugins =
                new java.util.ArrayList<>(ExternalMcpPluginSettings.fromSystem(upstream));
        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        RateLimitStore rateLimitStore = lifecycle.own(
                ApplicationLifecycle.Resource.RATE_LIMIT_CACHE,
                new icu.funkye.clever.ratelimit.ReplicaRateLimitStore());
        // ContextForge-compatible tool policies are installed but disabled globally; a durable team/tool binding
        // supplies their mode, priority, and config on each invocation.
        configuredPlugins.add(new OutputLengthGuardPlugin());
        configuredPlugins.add(new SecretsDetection());
        configuredPlugins.add(new SQLSanitizer());
        configuredPlugins.add(new SchemaGuardPlugin());
        configuredPlugins.add(new RetryWithBackoffPlugin());
        ToolCircuitBreakerStore toolCircuitBreakerStore =
                stores.find(ToolCircuitBreakerStore.class).orElse(null);
        if (toolCircuitBreakerStore != null) {
            var replicaToolCircuit = lifecycle.own(
                    ApplicationLifecycle.Resource.TOOL_CIRCUIT_CACHE,
                    new icu.funkye.clever.governance.ReplicaToolCircuitBreakerStore());
            configuredPlugins.add(new CircuitBreakerPlugin(replicaToolCircuit));
        }
        configuredPlugins.add(new RateLimiterPlugin(rateLimitStore));
        // The whole-MCP and per-tool limiters share one replica-local counter service.
        configuredPlugins.add(new DistributedRateLimitPlugin(rateLimitSettings, rateLimitStore));
        PluginRuntimeStore pluginRuntimeStore =
                stores.find(PluginRuntimeStore.class).orElse(null);
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins, pluginRuntimeStore);
        ToolPluginBindingStore toolPluginBindings =
                stores.find(ToolPluginBindingStore.class).orElse(null);
        A2AAgentPluginBindingStore a2aPluginBindings =
                stores.find(A2AAgentPluginBindingStore.class).orElse(null);
        PluginPipeline pluginPipeline = lifecycle.own(
                PLUGINS,
                new PluginPipeline(
                        plugins,
                        PluginExecutionSettings.fromSystem(),
                        toolPluginBindings,
                        a2aPluginBindings,
                        core.platformMetrics()));
        McpAppsSettings mcpAppsSettings = McpAppsSettings.fromSystem();
        McpAppsPolicy mcpAppsPolicy = new McpAppsPolicy(mcpAppsSettings.enabled());
        AppBridgeSessionStore appBridgeSessions = stores.require(AppBridgeSessionStore.class);
        AppBridgeSessionCleanupService appBridgeCleanup = lifecycle.own(
                APP_BRIDGE_CLEANUP, new AppBridgeSessionCleanupService(appBridgeSessions, mcpAppsSettings));
        AppBridgeSessionService appBridgeSessionService =
                new AppBridgeSessionService(mcpAppsPolicy, appBridgeSessions, mcpAppsSettings.sessionTtl());
        return new Plugins(
                pluginRuntimeStore,
                plugins,
                toolPluginBindings,
                a2aPluginBindings,
                pluginPipeline,
                mcpAppsPolicy,
                appBridgeCleanup,
                appBridgeSessionService);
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
