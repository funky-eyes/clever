package icu.funkye.clever.plugins;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ServiceLoader;

/** Immutable installed-plugin snapshot. Configuration/secrets are intentionally not exposed. */
public final class PluginRegistry {
    private final boolean globallyEnabled;
    private final List<PluginDescriptor> plugins;

    public PluginRegistry(boolean globallyEnabled, Iterable<? extends CleverPlugin> installed) {
        this.globallyEnabled = globallyEnabled;
        List<PluginDescriptor> discovered = new ArrayList<>();
        for (CleverPlugin plugin : installed) discovered.add(describe(Objects.requireNonNull(plugin, "plugin")));
        discovered.sort(Comparator.comparingInt(PluginDescriptor::priority).thenComparing(PluginDescriptor::name));
        this.plugins = List.copyOf(discovered);
    }

    public static PluginRegistry discoverFromSystem() {
        String raw = System.getenv("CLEVER_PLUGINS_ENABLED");
        boolean enabled = raw == null || raw.isBlank() || Boolean.parseBoolean(raw);
        List<CleverPlugin> installed = ServiceLoader.load(CleverPlugin.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        return new PluginRegistry(enabled, installed);
    }

    public boolean globallyEnabled() { return globallyEnabled; }
    public List<PluginDescriptor> plugins() { return plugins; }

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

    private static PluginDescriptor describe(CleverPlugin plugin) {
        List<String> hooks = plugin.hooks().stream().map(PluginHook::wireName).sorted().toList();
        List<String> tags = plugin.tags().stream().filter(Objects::nonNull).map(String::trim)
                .filter(v -> !v.isEmpty()).distinct().sorted().toList();
        PluginMode mode = Objects.requireNonNull(plugin.mode(), "plugin mode");
        String name = required(plugin.name(), "plugin name");
        return new PluginDescriptor(name, required(plugin.kind(), "plugin kind"), safe(plugin.description()),
                safe(plugin.author()), safe(plugin.version()), hooks, tags, mode.wireName(), plugin.priority(),
                mode == PluginMode.DISABLED ? "disabled" : "enabled");
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value.trim();
    }
    private static String safe(String value) { return value == null ? "" : value.trim(); }
    private static String normalize(String value) { return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT); }
    private static boolean contains(String value, String query) { return value != null && value.toLowerCase(Locale.ROOT).contains(query); }
}
