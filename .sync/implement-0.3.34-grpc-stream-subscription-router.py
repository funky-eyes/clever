from pathlib import Path

path = Path('core/src/main/java/icu/funkye/clever/subscriptions/SubscriptionService.java')
text = path.read_text()
text = text.replace('import icu.funkye.clever.mcp.McpServiceException;\n',
                    'import icu.funkye.clever.grpc.GrpcStreamTaskService;\nimport icu.funkye.clever.mcp.McpServiceException;\n')
text = text.replace('import icu.funkye.clever.tasks.TaskProxyService;\n',
                    'import icu.funkye.clever.tasks.TaskProxyService;\nimport icu.funkye.clever.tasks.TaskRouterService;\n')
text = text.replace('    private final TaskProxyService taskProxy;\n', '    private final TaskRouterService taskRouter;\n')
old_ctor = '''    public SubscriptionService(AuthService auth, boolean authRequired, RegistryStore registry, ServerStore servers,
                               TaskStore tasks, McpUpstreamClient upstream, NotificationJournal journal,
                               CleverConfig config, PlatformRuntimeMetrics metrics) {
        this.auth = auth;
        this.authRequired = authRequired;
        this.registry = registry;
        this.servers = servers;
        this.tasks = tasks;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.taskProxy = new TaskProxyService(registry, tasks, upstream, servers, metrics);
        this.journal = journal;
        this.config = config;
    }
'''
new_ctor = '''    public SubscriptionService(AuthService auth, boolean authRequired, RegistryStore registry, ServerStore servers,
                               TaskStore tasks, McpUpstreamClient upstream, NotificationJournal journal,
                               CleverConfig config, PlatformRuntimeMetrics metrics) {
        this(auth, authRequired, registry, servers, tasks, upstream, journal, config, metrics, null);
    }

    public SubscriptionService(AuthService auth, boolean authRequired, RegistryStore registry, ServerStore servers,
                               TaskStore tasks, McpUpstreamClient upstream, NotificationJournal journal,
                               CleverConfig config, PlatformRuntimeMetrics metrics,
                               GrpcStreamTaskService grpcStreamTasks) {
        this.auth = auth;
        this.authRequired = authRequired;
        this.registry = registry;
        this.servers = servers;
        this.tasks = tasks;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        TaskProxyService mcpTasks = new TaskProxyService(registry, tasks, upstream, servers, metrics);
        this.taskRouter = new TaskRouterService(tasks, mcpTasks, grpcStreamTasks);
        this.journal = journal;
        this.config = config;
    }
'''
if old_ctor not in text: raise SystemExit('Subscription constructor anchor missing')
text = text.replace(old_ctor, new_ctor, 1)
count = text.count('taskProxy.')
if count != 2: raise SystemExit(f'expected 2 TaskProxy call sites, got {count}')
text = text.replace('taskProxy.', 'taskRouter.')
path.write_text(text)
