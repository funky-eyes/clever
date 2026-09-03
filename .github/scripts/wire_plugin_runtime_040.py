from pathlib import Path


def patch(path, old, new):
    p = Path(path)
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f"anchor changed in {path}: {old[:140]!r}")
    p.write_text(text.replace(old, new, 1))


patch(
    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java",
    '''        this.executor = registry.globallyEnabled()
                && (registry.hasExecutablePlugins() || (toolBindings != null && registry.hasInstalledPlugins()))
                ? Executors.newVirtualThreadPerTaskExecutor() : null;
''',
    '''        // Keep the bounded executor alive even when runtime state starts disabled: an admin can enable
        // plugins without restarting the process. Hook resolution still returns an empty stage while disabled.
        this.executor = registry.hasInstalledPlugins()
                ? Executors.newVirtualThreadPerTaskExecutor() : null;
'''
)

patch(
    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java",
    '''    private List<ToolExecution> toolExecutions(PluginHook hook, String activeTeamId, String toolName)
            throws PluginExecutionException {
        List<PluginRegistry.RuntimePlugin> globals = registry.runtimePlugins(hook);
''',
    '''    private List<ToolExecution> toolExecutions(PluginHook hook, String activeTeamId, String toolName)
            throws PluginExecutionException {
        if (!registry.globallyEnabled()) return List.of();
        List<PluginRegistry.RuntimePlugin> globals = registry.runtimePlugins(hook);
'''
)

patch(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    "import icu.funkye.clever.plugins.PluginRegistry;\n",
    "import icu.funkye.clever.plugins.PluginRegistry;\nimport icu.funkye.clever.plugins.PluginRuntimeStore;\n"
)

patch(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins);
        ToolPluginBindingStore toolPluginBindings = stores.find(ToolPluginBindingStore.class).orElse(null);
''',
    '''        PluginRuntimeStore pluginRuntimeStore = stores.find(PluginRuntimeStore.class).orElse(null);
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins, pluginRuntimeStore);
        ToolPluginBindingStore toolPluginBindings = stores.find(ToolPluginBindingStore.class).orElse(null);
'''
)

patch(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        new PluginApi(auth, plugins).register(router);
''',
    '''        new PluginApi(auth, plugins, pluginRuntimeStore, audit).register(router);
'''
)
