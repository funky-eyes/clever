from pathlib import Path

p=Path('core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java')
text=p.read_text()
if 'import java.util.Set;\n' not in text:
    text=text.replace('import java.util.ServiceLoader;\n', 'import java.util.ServiceLoader;\nimport java.util.Set;\n')
old='''        List<RuntimePlugin> runtime = new ArrayList<>();
        for (CleverPlugin plugin : installed) {
            CleverPlugin value = Objects.requireNonNull(plugin, "plugin");
            PluginDescriptor descriptor = describe(value);
            runtime.add(new RuntimePlugin(descriptor.name(), value, value.mode(), value.priority()));
        }
        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority).thenComparing(RuntimePlugin::name));
        for (int i = 1; i < runtime.size(); i++) {
            if (runtime.get(i - 1).name().equals(runtime.get(i).name())) {
                throw new IllegalArgumentException("duplicate plugin name: " + runtime.get(i).name());
            }
        }
        this.runtimePlugins = List.copyOf(runtime);
        this.plugins = runtime.stream().map(v -> describe(v.plugin())).toList();
'''
new='''        List<RuntimePlugin> runtime = new ArrayList<>();
        java.util.HashSet<String> names = new java.util.HashSet<>();
        for (CleverPlugin plugin : installed) {
            CleverPlugin value = Objects.requireNonNull(plugin, "plugin");
            String name = required(value.name(), "plugin name");
            PluginMode mode = Objects.requireNonNull(value.mode(), "plugin mode");
            int priority = value.priority();
            Set<PluginHook> hooks = Set.copyOf(Objects.requireNonNull(value.hooks(), "plugin hooks"));
            String identity = name.toLowerCase(Locale.ROOT);
            if (!names.add(identity)) throw new IllegalArgumentException("duplicate plugin name: " + name);
            PluginDescriptor descriptor = describe(value, name, mode, hooks, priority);
            runtime.add(new RuntimePlugin(descriptor, value, mode, priority, hooks));
        }
        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority).thenComparing(v -> v.descriptor().name()));
        this.runtimePlugins = List.copyOf(runtime);
        this.plugins = runtime.stream().map(RuntimePlugin::descriptor).toList();
'''
if text.count(old)!=1: raise SystemExit('registry discovery anchor mismatch')
text=text.replace(old,new)
text=text.replace('''        return runtimePlugins.stream().filter(v -> v.mode() != PluginMode.DISABLED && v.plugin().hooks().contains(hook)).toList();
''','''        return runtimePlugins.stream().filter(v -> v.mode() != PluginMode.DISABLED && v.hooks().contains(hook)).toList();
''')
old='''    private static PluginDescriptor describe(CleverPlugin plugin) {
        List<String> hooks = plugin.hooks().stream().map(PluginHook::wireName).sorted().toList();
        List<String> tags = plugin.tags().stream().filter(Objects::nonNull).map(String::trim)
                .filter(v -> !v.isEmpty()).distinct().sorted().toList();
        PluginMode mode = Objects.requireNonNull(plugin.mode(), "plugin mode");
        String name = required(plugin.name(), "plugin name");
        return new PluginDescriptor(name, required(plugin.kind(), "plugin kind"), safe(plugin.description()),
                safe(plugin.author()), safe(plugin.version()), hooks, tags, mode.wireName(), plugin.priority(),
                mode == PluginMode.DISABLED ? "disabled" : "enabled");
    }
'''
new='''    private static PluginDescriptor describe(CleverPlugin plugin, String name, PluginMode mode,
                                             Set<PluginHook> declaredHooks, int priority) {
        List<String> hooks = declaredHooks.stream().map(PluginHook::wireName).sorted().toList();
        Set<String> sourceTags = Objects.requireNonNull(plugin.tags(), "plugin tags");
        List<String> tags = sourceTags.stream().filter(Objects::nonNull).map(String::trim)
                .filter(v -> !v.isEmpty()).distinct().sorted().toList();
        return new PluginDescriptor(name, required(plugin.kind(), "plugin kind"), safe(plugin.description()),
                safe(plugin.author()), safe(plugin.version()), hooks, tags, mode.wireName(), priority,
                mode == PluginMode.DISABLED ? "disabled" : "enabled");
    }
'''
if text.count(old)!=1: raise SystemExit('registry describe anchor mismatch')
text=text.replace(old,new)
text=text.replace('''    record RuntimePlugin(String name, CleverPlugin plugin, PluginMode mode, int priority) {}
''','''    record RuntimePlugin(PluginDescriptor descriptor, CleverPlugin plugin, PluginMode mode, int priority,
                         Set<PluginHook> hooks) {
        String name() { return descriptor.name(); }
    }
''')
p.write_text(text)

# Prove declaration methods are snapshotted once and duplicate names are case-insensitive regardless of priority.
p=Path('core/src/test/java/icu/funkye/clever/plugins/PluginPipelineTest.java')
text=p.read_text()
anchor='''    @Test void duplicatePluginNamesFailFastBeforeServingTraffic() {
'''
extra='''    @Test void pluginDeclarationsAreSnapshottedOnceAndNotReevaluatedPerRequest() throws Exception {
        AtomicInteger hookReads = new AtomicInteger();
        CleverPlugin stable = new CleverPlugin() {
            @Override public String name() { return "stable"; }
            @Override public Set<PluginHook> hooks() { hookReads.incrementAndGet(); return Set.of(PluginHook.TOOL_PRE_INVOKE); }
            @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext c) { return PluginDecision.allow(c.arguments()); }
        };
        PluginRegistry registry = new PluginRegistry(true, List.of(stable));
        assertThat(hookReads).hasValue(1);
        try (PluginPipeline pipeline = new PluginPipeline(registry, new PluginExecutionSettings(Duration.ofMillis(100), 2))) {
            pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
            pipeline.beforeTool("t", JSON.createObjectNode(), Principal.bootstrap(), "", "model");
        }
        assertThat(hookReads).hasValue(1);
    }

'''
if text.count(anchor)!=1: raise SystemExit('duplicate test anchor mismatch')
text=text.replace(anchor,extra+anchor)
# Strengthen existing duplicate test to differing priority and case.
text=text.replace('''        CleverPlugin a=plugin("same",1,PluginMode.ENFORCE,Set.of(),c->PluginDecision.allow(c.arguments()));
        CleverPlugin b=plugin("same",2,PluginMode.PERMISSIVE,Set.of(),c->PluginDecision.allow(c.arguments()));
''','''        CleverPlugin a=plugin("Same",1,PluginMode.ENFORCE,Set.of(),c->PluginDecision.allow(c.arguments()));
        CleverPlugin b=plugin("same",200,PluginMode.PERMISSIVE,Set.of(),c->PluginDecision.allow(c.arguments()));
''')
p.write_text(text)
print('snapshotted plugin declarations deterministically')
