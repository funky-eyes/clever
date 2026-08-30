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

def harden_pipeline():
    settings=Path('core/src/main/java/icu/funkye/clever/plugins/PluginExecutionSettings.java')
    text=settings.read_text()
    old='''public record PluginExecutionSettings(Duration timeout) {
    public PluginExecutionSettings {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("plugin timeout must be > 0 and <= 30 seconds");
        }
    }
    public static PluginExecutionSettings fromSystem() {
        String raw = System.getenv("CLEVER_PLUGIN_TIMEOUT_MS");
        long millis = raw == null || raw.isBlank() ? 5000L : Long.parseLong(raw.trim());
        return new PluginExecutionSettings(Duration.ofMillis(millis));
    }
}
'''
    new='''public record PluginExecutionSettings(Duration timeout, int maxConcurrent) {
    public PluginExecutionSettings {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("plugin timeout must be > 0 and <= 30 seconds");
        }
        if (maxConcurrent <= 0 || maxConcurrent > 4096) {
            throw new IllegalArgumentException("plugin max concurrency must be between 1 and 4096");
        }
    }
    public PluginExecutionSettings(Duration timeout) { this(timeout, 64); }
    public static PluginExecutionSettings fromSystem() {
        String rawTimeout = System.getenv("CLEVER_PLUGIN_TIMEOUT_MS");
        long millis = rawTimeout == null || rawTimeout.isBlank() ? 5000L : Long.parseLong(rawTimeout.trim());
        String rawConcurrent = System.getenv("CLEVER_PLUGIN_MAX_CONCURRENT");
        int maxConcurrent = rawConcurrent == null || rawConcurrent.isBlank() ? 64 : Integer.parseInt(rawConcurrent.trim());
        return new PluginExecutionSettings(Duration.ofMillis(millis), maxConcurrent);
    }
}
'''
    if text.count(old)!=1: raise SystemExit('plugin settings anchor mismatch')
    settings.write_text(text.replace(old,new))

    pipeline=Path('core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java')
    text=pipeline.read_text()
    text=text.replace('    private final ExecutorService executor;\n',
                      '    private final ExecutorService executor;\n    private final Semaphore permits;\n')
    text=text.replace('''        this.timeout = Objects.requireNonNull(settings, "settings").timeout();
        this.executor = registry.globallyEnabled() && registry.hasExecutablePlugins()
                ? Executors.newVirtualThreadPerTaskExecutor() : null;
''','''        PluginExecutionSettings resolved = Objects.requireNonNull(settings, "settings");
        this.timeout = resolved.timeout();
        this.executor = registry.globallyEnabled() && registry.hasExecutablePlugins()
                ? Executors.newVirtualThreadPerTaskExecutor() : null;
        this.permits = executor == null ? null : new Semaphore(resolved.maxConcurrent(), true);
''')
    old='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)
            throws PluginExecutionException {
        Future<PluginDecision> future = executor.submit(call);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", e);
        } catch (ExecutionException e) {
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy failed", e.getCause());
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }
'''
    new='''    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime, Callable<PluginDecision> call)
            throws PluginExecutionException {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
        if (!acquired) {
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy capacity exhausted", null);
        }
        Future<PluginDecision> future;
        try {
            future = executor.submit(() -> {
                try { return call.call(); }
                finally { permits.release(); }
            });
        } catch (RejectedExecutionException e) {
            permits.release();
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy unavailable", e);
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return handleFailure(runtime, PluginExecutionException.Kind.TIMEOUT, "Plugin policy timed out", e);
        } catch (ExecutionException e) {
            return handleFailure(runtime, PluginExecutionException.Kind.FAILURE, "Plugin policy failed", e.getCause());
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "Plugin policy interrupted");
        }
    }
'''
    if text.count(old)!=1: raise SystemExit('plugin invoke anchor mismatch')
    text=text.replace(old,new)
    text=text.replace('''        LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT), failure);
''','''        if (failure == null) LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT));
        else LOG.warn("Plugin {} {} at hook execution", runtime.name(), kind.name().toLowerCase(java.util.Locale.ROOT), failure);
''')
    text=text.replace('''    @Override public void close() { if (executor != null) executor.close(); }
''','''    @Override public void close() {
        if (executor == null) return;
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("Plugin executor did not terminate within 5 seconds; abandoning non-cooperative plugin tasks");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
''')
    pipeline.write_text(text)

    test=Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
    text=test.read_text()
    anchor='''    @Test void postTransformChainsOnDeepCopies() throws Exception {
'''
    extra='''    @Test void nonCooperativeTimedOutPluginCannotCreateUnboundedConcurrentExecutions() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CleverPlugin stuck = plugin("stuck", 1, PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE), c -> {
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { /* deliberately non-cooperative */ }
            }
            return PluginDecision.allow(c.arguments());
        });
        PluginRegistry registry = new PluginRegistry(true, List.of(stuck));
        try (PluginPipeline pipeline = new PluginPipeline(registry,
                new PluginExecutionSettings(Duration.ofMillis(20), 1))) {
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .extracting("kind").isEqualTo(PluginExecutionException.Kind.TIMEOUT);
            long started = System.nanoTime();
            assertThatThrownBy(() -> pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model"))
                    .isInstanceOf(PluginExecutionException.class)
                    .extracting("kind").isEqualTo(PluginExecutionException.Kind.TIMEOUT);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(100));
            release.countDown();
        } finally {
            release.countDown();
        }
    }

'''
    if text.count(anchor)!=1: raise SystemExit('plugin test anchor mismatch')
    test.write_text(text.replace(anchor,extra+anchor))

def product():
    patch_virtual_server()
    harden_pipeline()

if __name__ == '__main__':
    import sys
    if len(sys.argv)==2 and sys.argv[1]=='sanitize': sanitize_materializer('/tmp/implement-plugin-pipeline.py')
    elif len(sys.argv)==2 and sys.argv[1]=='product': product()
    else: raise SystemExit('usage: finalize-plugin-pipeline.py sanitize|product')
