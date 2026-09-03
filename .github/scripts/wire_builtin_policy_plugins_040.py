from pathlib import Path

path = Path("core/src/main/java/icu/funkye/clever/CleverApplication.java")
text = path.read_text()

old_import = "import icu.funkye.clever.plugins.ToolPluginBindingStore;\n"
new_import = old_import + (
    "import icu.funkye.clever.plugins.builtin.OutputLengthGuardPlugin;\n"
    "import icu.funkye.clever.plugins.builtin.RateLimiterPlugin;\n"
    "import icu.funkye.clever.plugins.builtin.SQLSanitizer;\n"
    "import icu.funkye.clever.plugins.builtin.SecretsDetection;\n"
)
if text.count(old_import) != 1:
    raise SystemExit("ToolPluginBindingStore import anchor changed")
text = text.replace(old_import, new_import, 1)

old_block = '''        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        RateLimitStore rateLimitStore = stores.find(RateLimitStore.class).orElse(null);
        if (rateLimitStore != null) {
            // Keep the built-in installed even when its global mode is disabled so a team/tool binding can enable it.
            configuredPlugins.add(new DistributedRateLimitPlugin(rateLimitSettings, rateLimitStore));
        }
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins);
'''
new_block = '''        RateLimitSettings rateLimitSettings = RateLimitSettings.fromSystem();
        RateLimitStore rateLimitStore = stores.find(RateLimitStore.class).orElse(null);
        // ContextForge-compatible tool policies are installed but disabled globally; a durable team/tool binding
        // supplies their mode, priority, and config on each invocation.
        configuredPlugins.add(new OutputLengthGuardPlugin());
        configuredPlugins.add(new SecretsDetection());
        configuredPlugins.add(new SQLSanitizer());
        if (rateLimitStore != null) {
            configuredPlugins.add(new RateLimiterPlugin(rateLimitStore));
            // Existing environment-backed whole-MCP limiter remains independent from per-tool bindings.
            configuredPlugins.add(new DistributedRateLimitPlugin(rateLimitSettings, rateLimitStore));
        }
        PluginRegistry plugins = PluginRegistry.discoverFromSystem(configuredPlugins);
'''
if text.count(old_block) != 1:
    raise SystemExit("configured plugin wiring anchor changed")
text = text.replace(old_block, new_block, 1)
path.write_text(text)
