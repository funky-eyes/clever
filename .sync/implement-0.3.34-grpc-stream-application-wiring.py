from pathlib import Path

app = Path('core/src/main/java/icu/funkye/clever/CleverApplication.java')
text = app.read_text()
text = text.replace('import icu.funkye.clever.grpc.GrpcServiceStore;\n',
                    'import icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.grpc.GrpcStreamTaskService;\nimport icu.funkye.clever.grpc.GrpcStreamTaskStateStore;\n')
text = text.replace('        GrpcServiceStore grpcServices = stores.find(GrpcServiceStore.class).orElse(null);\n',
                    '        GrpcServiceStore grpcServices = stores.find(GrpcServiceStore.class).orElse(null);\n        GrpcStreamTaskStateStore grpcStreamStates = stores.find(GrpcStreamTaskStateStore.class).orElse(null);\n', 1)
old_block = '''        McpUpstreamClient upstream = new McpUpstreamClient(config, gatewayOAuth, platformMetrics, telemetry);
        GatewayRegistryService gatewayRegistry = new GatewayRegistryService(store, upstream, registryChanges);
        SubscriptionService subscriptions = new SubscriptionService(auth, config.authRequired(), store, serverStore,
                taskStore, upstream, notificationJournal, config, platformMetrics);
        RootService roots = new RootService(config);
        LocalToolExecutor localToolExecutor = localCatalog == null ? null : new LocalToolExecutor(config, platformMetrics);
        A2AExecutor a2aExecutor = a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry);
        UpstreamTargetPolicy grpcTargets = grpcServices == null ? null : new UpstreamTargetPolicy(
                config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        GrpcMcpToolProvider grpcTools = grpcServices == null ? null
                : new GrpcMcpToolProvider(grpcServices, new GrpcDynamicInvoker(grpcTargets));
'''
new_block = '''        McpUpstreamClient upstream = new McpUpstreamClient(config, gatewayOAuth, platformMetrics, telemetry);
        GatewayRegistryService gatewayRegistry = new GatewayRegistryService(store, upstream, registryChanges);
        UpstreamTargetPolicy grpcTargets = grpcServices == null ? null : new UpstreamTargetPolicy(
                config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());
        GrpcDynamicInvoker grpcInvoker = grpcServices == null ? null : new GrpcDynamicInvoker(grpcTargets);
        GrpcMcpToolProvider grpcTools = grpcServices == null ? null : new GrpcMcpToolProvider(grpcServices, grpcInvoker);
        GrpcStreamTaskService grpcStreamTasks = grpcServices == null || grpcStreamStates == null ? null
                : new GrpcStreamTaskService(taskStore, grpcStreamStates, grpcServices, serverStore, grpcInvoker);
        SubscriptionService subscriptions = new SubscriptionService(auth, config.authRequired(), store, serverStore,
                taskStore, upstream, notificationJournal, config, platformMetrics, grpcStreamTasks);
        RootService roots = new RootService(config);
        LocalToolExecutor localToolExecutor = localCatalog == null ? null : new LocalToolExecutor(config, platformMetrics);
        A2AExecutor a2aExecutor = a2aAgents == null ? null : new A2AExecutor(config, platformMetrics, telemetry);
'''
if old_block not in text: raise SystemExit('CleverApplication gRPC/subscription block not found')
text = text.replace(old_block, new_block, 1)
old_global = '''                new RegistryMcpGatewayService(store, upstream, taskStore, serverStore, null, localCatalog,
                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools), auth,
'''
new_global = '''                new RegistryMcpGatewayService(store, upstream, taskStore, serverStore, null, localCatalog,
                        localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, grpcStreamTasks), auth,
'''
if old_global not in text: raise SystemExit('global RegistryMcpGatewayService anchor not found')
text = text.replace(old_global, new_global, 1)
old_virtual = '''                serverStore, store, upstream, taskStore, auth, config.authRequired(), subscriptions, localCatalog,
                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools));
'''
new_virtual = '''                serverStore, store, upstream, taskStore, auth, config.authRequired(), subscriptions, localCatalog,
                localToolExecutor, a2aAgents, a2aExecutor, platformMetrics, grpcTools, grpcStreamTasks));
'''
if old_virtual not in text: raise SystemExit('VirtualServerMcpHandler application anchor not found')
text = text.replace(old_virtual, new_virtual, 1)
app.write_text(text)

handler = Path('core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java')
text = handler.read_text()
text = text.replace('import icu.funkye.clever.grpc.GrpcMcpToolProvider;\n',
                    'import icu.funkye.clever.grpc.GrpcMcpToolProvider;\nimport icu.funkye.clever.grpc.GrpcStreamTaskService;\n')
text = text.replace('    private final GrpcMcpToolProvider grpcTools;\n',
                    '    private final GrpcMcpToolProvider grpcTools;\n    private final GrpcStreamTaskService grpcStreamTasks;\n')
old_final = '''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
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
    }
'''
new_final = '''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools) {
        this(servers, registry, upstream, tasks, auth, authRequired, subscriptions, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, grpcTools, null);
    }

    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools,
                                   GrpcStreamTaskService grpcStreamTasks) {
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
        this.grpcStreamTasks = grpcStreamTasks;
    }
'''
if old_final not in text: raise SystemExit('VirtualServerMcpHandler final constructor not found')
text = text.replace(old_final, new_final, 1)
old_scoped = '''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics, grpcTools),
'''
new_scoped = '''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics, grpcTools, grpcStreamTasks),
'''
if old_scoped not in text: raise SystemExit('VirtualServer scoped RegistryMcpGatewayService anchor not found')
text = text.replace(old_scoped, new_scoped, 1)
handler.write_text(text)
