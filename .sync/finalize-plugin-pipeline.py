from pathlib import Path

# Remove the stale VirtualServer patch section from the copied v1 materializer before it executes.
def sanitize_materializer(path):
    p=Path(path); text=p.read_text()
    start=text.index('# Extend virtual-server handler while preserving compatibility constructor.')
    end=text.index('# Focused pipeline tests:', start)
    p.write_text(text[:start] + text[end:])

def patch_virtual_server():
    p=Path('core/src/main/java/icu/funkye/clever/servers/VirtualServerMcpHandler.java')
    text=p.read_text()
    text=text.replace('import icu.funkye.clever.mcpapps.McpAppsPolicy;\n',
                      'import icu.funkye.clever.mcpapps.McpAppsPolicy;\nimport icu.funkye.clever.plugins.PluginPipeline;\n')
    text=text.replace('    private final McpAppsPolicy mcpApps;\n',
                      '    private final McpAppsPolicy mcpApps;\n    private final PluginPipeline plugins;\n')
    old='''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps) {
        this.servers = servers;
'''
    new='''    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps) {
        this(servers, registry, upstream, tasks, auth, authRequired, subscriptions, localCatalog, localToolExecutor,
                a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps, PluginPipeline.disabled());
    }

    public VirtualServerMcpHandler(ServerStore servers, RegistryStore registry, McpUpstreamClient upstream,
                                   TaskStore tasks, AuthService auth, boolean authRequired,
                                   SubscriptionService subscriptions, LocalCatalogStore localCatalog,
                                   LocalToolExecutor localToolExecutor, A2AAgentStore a2aAgents, A2AExecutor a2aExecutor,
                                   PlatformRuntimeMetrics metrics, GrpcMcpToolProvider grpcTools, McpAppsPolicy mcpApps,
                                   PluginPipeline plugins) {
        this.servers = servers;
'''
    if text.count(old)!=1: raise SystemExit('virtual server longest constructor anchor mismatch')
    text=text.replace(old,new)
    text=text.replace('        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");\n',
                      '        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");\n        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");\n')
    old_call='''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps),
'''
    new_call='''                new RegistryMcpGatewayService(registry, upstream, tasks, servers, server, localCatalog, localToolExecutor,
                        a2aAgents, a2aExecutor, metrics, grpcTools, mcpApps, plugins),
'''
    if text.count(old_call)!=1: raise SystemExit('virtual server scoped service anchor mismatch')
    text=text.replace(old_call,new_call)
    p.write_text(text)

if __name__ == '__main__':
    import sys
    if len(sys.argv)==2 and sys.argv[1]=='sanitize': sanitize_materializer('/tmp/implement-plugin-pipeline.py')
    elif len(sys.argv)==2 and sys.argv[1]=='product': patch_virtual_server()
    else: raise SystemExit('usage: finalize-plugin-pipeline.py sanitize|product')
