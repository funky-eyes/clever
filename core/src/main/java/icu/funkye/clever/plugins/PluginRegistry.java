package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

/** Immutable installed-plugin snapshot. Configuration/secrets are intentionally not exposed. */
public final class PluginRegistry {
    private final boolean globallyEnabled;
    private final List<PluginDescriptor> plugins;
    private final List<RuntimePlugin> runtimePlugins;

    public PluginRegistry(boolean globallyEnabled, Iterable<? extends CleverPlugin> installed) {
        this.globallyEnabled = globallyEnabled;
        List<RuntimePlugin> runtime = new ArrayList<>();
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
    }

    public static PluginRegistry discoverFromSystem() { return discoverFromSystem(List.of()); }

    public static PluginRegistry discoverFromSystem(Iterable<? extends CleverPlugin> additional) {
        String raw = System.getenv("CLEVER_PLUGINS_ENABLED");
        boolean enabled = raw == null || raw.isBlank() || Boolean.parseBoolean(raw);
        List<CleverPlugin> installed = new ArrayList<>(ServiceLoader.load(CleverPlugin.class).stream()
                .map(ServiceLoader.Provider::get).toList());
        for (CleverPlugin plugin : additional) installed.add(Objects.requireNonNull(plugin, "additional plugin"));
        return new PluginRegistry(enabled, installed);
    }

    public boolean globallyEnabled() { return globallyEnabled; }
    public List<PluginDescriptor> plugins() { return plugins; }
    boolean hasInstalledPlugins() { return globallyEnabled && !runtimePlugins.isEmpty(); }
    boolean hasExecutablePlugins() { return globallyEnabled && runtimePlugins.stream().anyMatch(v -> v.mode() != PluginMode.DISABLED); }
    List<RuntimePlugin> runtimePlugins(PluginHook hook) {
        if (!globallyEnabled) return List.of();
        return runtimePlugins.stream().filter(v -> v.mode() != PluginMode.DISABLED && v.hooks().contains(hook)).toList();
    }

    /** Resolve by public name, kind/class name, or simple class name. Bindings may enable a globally disabled plugin. */
    Optional<RuntimePlugin> installedRuntime(String pluginId) {
        String requested = normalize(pluginId);
        if (!globallyEnabled || requested == null) return Optional.empty();
        return runtimePlugins.stream().filter(runtime ->
                        normalize(runtime.descriptor().name()).equals(requested)
                                || normalize(runtime.descriptor().kind()).equals(requested)
                                || normalize(simpleName(runtime.descriptor().kind())).equals(requested))
                .findFirst();
    }

    RuntimePlugin boundRuntime(RuntimePlugin installed, PluginMode mode, int priority) {
        Objects.requireNonNull(installed, "installed plugin");
        Objects.requireNonNull(mode, "binding mode");
        return new RuntimePlugin(installed.descriptor(), installed.plugin(), mode, priority, installed.hooks());
    }

    public boolean supportsToolBinding(String pluginId) {
        return installedRuntime(pluginId).map(runtime -> runtime.hooks().contains(PluginHook.TOOL_PRE_INVOKE)
                || runtime.hooks().contains(PluginHook.TOOL_POST_INVOKE)).orElse(false);
    }

    public List<String> validateToolBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateToolBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }

    public List<PluginDescriptor> search(String query, PluginMode mode, PluginHook hook, String tag) {
        String q = normalize(query);
        String normalizedTag = normalize(tag);
        return plugins.stream()
                .filter(p -> q == null || contains(p.name(), q) || contains(p.description(), q) || contains(p.author(), q))
                .filter(p -> mode == null || p.mode().equals(mode.wireName()))
                .filter(p -> hook == null || p.hooks().contains(hook.wireName()))
                .filter(p -> normalizedTag == null || p.tags().stream().anyMatch(v -> v.equalsIgnoreCase(normalizedTag)))
                .toList();
    }

    private static PluginDescriptor describe(CleverPlugin plugin, String name, PluginMode mode,
                                             Set<PluginHook> declaredHooks, int priority) {
        List<String> hooks = declaredHooks.stream().map(PluginHook::wireName).sorted().toList();
        Set<String> sourceTags = Objects.requireNonNull(plugin.tags(), "plugin tags");
        List<String> tags = sourceTags.stream().filter(Objects::nonNull).map(String::trim)
                .filter(v -> !v.isEmpty()).distinct().sorted().toList();
        return new PluginDescriptor(name, required(plugin.kind(), "plugin kind"), safe(plugin.description()),
                safe(plugin.author()), safe(plugin.version()), hooks, tags, mode.wireName(), priority,
                mode == PluginMode.DISABLED ? "disabled" : "enabled");
    }

    private static String simpleName(String className) {
        if (className == null) return "";
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value.trim();
    }
    private static String safe(String value) { return value == null ? "" : value.trim(); }
    private static String normalize(String value) { return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT); }
    private static boolean contains(String value, String query) { return value != null && value.toLowerCase(Locale.ROOT).contains(query); }

    record RuntimePlugin(PluginDescriptor descriptor, CleverPlugin plugin, PluginMode mode, int priority,
                         Set<PluginHook> hooks) {
        String name() { return descriptor.name(); }
    }
}
