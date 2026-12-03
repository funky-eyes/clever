package icu.funkye.clever.plugins;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

/** Installed-plugin catalog with optional JDBC-authoritative runtime mode overrides. */
public final class PluginRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(PluginRegistry.class);
    private static final String RESOURCE_SECURITY_TRANSFORM_DENIAL =
            "Resource security plugin attempted to rewrite protected resource identity";
    private final boolean configuredGloballyEnabled;
    private final List<PluginDescriptor> configuredPlugins;
    private final List<RuntimePlugin> runtimePlugins;
    private final Set<PluginHook> installedHooks;
    private final PluginRuntimeStore runtimeStore;

    public PluginRegistry(boolean globallyEnabled, Iterable<? extends CleverPlugin> installed) {
        this(globallyEnabled, installed, null);
    }

    public PluginRegistry(
            boolean globallyEnabled, Iterable<? extends CleverPlugin> installed, PluginRuntimeStore runtimeStore) {
        this.configuredGloballyEnabled = globallyEnabled;
        this.runtimeStore = runtimeStore;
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
        runtime.sort(Comparator.comparingInt(RuntimePlugin::priority)
                .thenComparing(v -> v.descriptor().name()));
        this.runtimePlugins = List.copyOf(runtime);
        java.util.EnumSet<PluginHook> hooks = java.util.EnumSet.noneOf(PluginHook.class);
        for (RuntimePlugin plugin : runtime) hooks.addAll(plugin.hooks());
        this.installedHooks = Set.copyOf(hooks);
        this.configuredPlugins = runtime.stream().map(RuntimePlugin::descriptor).toList();
    }

    public static PluginRegistry discoverFromSystem() {
        return discoverFromSystem(List.of(), null);
    }

    public static PluginRegistry discoverFromSystem(Iterable<? extends CleverPlugin> additional) {
        return discoverFromSystem(additional, null);
    }

    public static PluginRegistry discoverFromSystem(
            Iterable<? extends CleverPlugin> additional, PluginRuntimeStore runtimeStore) {
        boolean enabled = parseBooleanSetting(
                "CLEVER_PLUGINS_ENABLED",
                icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_PLUGINS_ENABLED"),
                true);
        List<CleverPlugin> installed = new ArrayList<>(ServiceLoader.load(CleverPlugin.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList());
        for (CleverPlugin plugin : additional) installed.add(Objects.requireNonNull(plugin, "additional plugin"));
        return new PluginRegistry(enabled, installed, runtimeStore);
    }

    public boolean globallyEnabled() {
        PluginRuntimeStore.Snapshot snapshot = snapshotOrNull();
        return effectiveGlobal(snapshot);
    }

    boolean globallyEnabled(PluginRuntimeStore.Snapshot snapshot) {
        return effectiveGlobal(snapshot);
    }

    public List<PluginDescriptor> plugins() {
        return effectiveDescriptors(snapshotOrNull());
    }

    boolean hasInstalledPlugins() {
        return !runtimePlugins.isEmpty();
    }

    boolean hasInstalledHttpHooks() {
        return installedHooks.contains(PluginHook.HTTP_PRE_REQUEST)
                || installedHooks.contains(PluginHook.HTTP_POST_REQUEST);
    }

    boolean hasExecutablePlugins() {
        PluginRuntimeStore.Snapshot snapshot = snapshotOrNull();
        return effectiveGlobal(snapshot)
                && runtimePlugins.stream()
                        .map(runtime -> effective(runtime, snapshot))
                        .anyMatch(v -> v.mode() != PluginMode.DISABLED);
    }

    List<RuntimePlugin> runtimePlugins(PluginHook hook) {
        // The installed hook set is immutable; runtime overrides change modes, not hooks.
        if (!installedHooks.contains(hook)) return List.of();
        return runtimePlugins(hook, snapshotOrNull());
    }

    List<RuntimePlugin> runtimePlugins(PluginHook hook, PluginRuntimeStore.Snapshot snapshot) {
        if (!installedHooks.contains(hook)) return List.of();
        if (!effectiveGlobal(snapshot)) return List.of();
        List<RuntimePlugin> selected = runtimePlugins.stream()
                .map(runtime -> effective(runtime, snapshot))
                .filter(v -> v.mode() != PluginMode.DISABLED && v.hooks().contains(hook))
                .toList();
        if (!resourcePolicyHook(hook)) return selected;

        // Resource transforms invalidate policy decisions made against an earlier URI/content snapshot. Keep
        // normal priority ordering inside each phase, but reserve the terminal phase for trusted in-process
        // ResourcePolicyBoundary implementations. A declarative "security" tag is intentionally insufficient:
        // external MCP plugins can choose arbitrary tags and must not be able to move behind the final boundary.
        List<RuntimePlugin> ordered = selected.size() < 2
                ? selected
                : selected.stream()
                        .sorted(Comparator.comparingInt(
                                        (RuntimePlugin runtime) -> resourcePolicyBoundary(runtime) ? 1 : 0)
                                .thenComparingInt(RuntimePlugin::priority)
                                .thenComparing(runtime -> runtime.descriptor().name()))
                        .toList();

        // Security-tagged resource plugins still cannot rewrite protected identity/type fields, even when they
        // are ordinary transformers in the pre-boundary phase. This preserves the existing security-tag contract
        // without granting a user-controlled tag terminal execution privileges.
        return ordered.stream()
                .map(runtime -> resourceSecurityPhase(runtime) ? guardResourceSecurity(runtime) : runtime)
                .toList();
    }

    private static boolean resourcePolicyHook(PluginHook hook) {
        return hook == PluginHook.RESOURCE_PRE_FETCH || hook == PluginHook.RESOURCE_POST_FETCH;
    }

    private static boolean resourcePolicyBoundary(RuntimePlugin runtime) {
        return runtime.plugin() instanceof ResourcePolicyBoundary;
    }

    private static boolean resourceSecurityPhase(RuntimePlugin runtime) {
        return runtime.descriptor().tags().stream().anyMatch(tag -> "security".equalsIgnoreCase(tag));
    }

    private static RuntimePlugin guardResourceSecurity(RuntimePlugin runtime) {
        return new RuntimePlugin(
                runtime.descriptor(),
                new ResourceSecurityGuard(runtime.plugin()),
                runtime.mode(),
                runtime.priority(),
                runtime.hooks());
    }

    private static final class ResourceSecurityGuard implements CleverPlugin {
        private final CleverPlugin delegate;

        private ResourceSecurityGuard(CleverPlugin delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
            PluginDecision decision = delegate.onResourcePreFetch(context);
            if (decision == null
                    || !decision.allowed()
                    || decision.value() == null
                    || !decision.value().isObject()) {
                return decision;
            }
            JsonNode candidate = decision.value().get("uri");
            if (candidate != null
                    && candidate.isTextual()
                    && !context.uri().equals(candidate.asText().trim())) {
                return PluginDecision.deny(RESOURCE_SECURITY_TRANSFORM_DENIAL);
            }
            return decision;
        }

        @Override
        public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
            PluginDecision decision = delegate.onResourcePostFetch(context);
            if (decision == null
                    || !decision.allowed()
                    || decision.value() == null
                    || !decision.value().isObject()) {
                return decision;
            }
            if (protectedFieldChanged(context.content(), decision.value(), "uri")
                    || protectedFieldChanged(context.content(), decision.value(), "mimeType")
                    || protectedFieldChanged(context.content(), decision.value(), "mime_type")) {
                return PluginDecision.deny(RESOURCE_SECURITY_TRANSFORM_DENIAL);
            }
            return decision;
        }

        private static boolean protectedFieldChanged(JsonNode before, JsonNode after, String field) {
            return !Objects.equals(before.get(field), after.get(field));
        }
    }

    /** Resolve installed code independent of runtime enablement; bindings may enable a disabled plugin. */
    Optional<RuntimePlugin> installedRuntime(String pluginId) {
        String requested = normalize(pluginId);
        if (requested == null) return Optional.empty();
        return runtimePlugins.stream()
                .filter(runtime -> normalize(runtime.descriptor().name()).equals(requested)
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
        return installedRuntime(pluginId)
                .map(runtime -> runtime.hooks().contains(PluginHook.TOOL_PRE_INVOKE)
                        || runtime.hooks().contains(PluginHook.TOOL_POST_INVOKE)
                        || (runtime.hooks().contains(PluginHook.TOOL_PREVIEW)
                                && runtime.plugin() instanceof ToolPreviewSafePlugin))
                .orElse(false);
    }

    public boolean installed(String pluginId) {
        return installedRuntime(pluginId).isPresent();
    }

    public List<String> installedNames() {
        return runtimePlugins.stream().map(RuntimePlugin::name).sorted().toList();
    }

    public List<String> validateToolBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateToolBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }

    public boolean supportsAgentBinding(String pluginId) {
        return installedRuntime(pluginId)
                .map(runtime -> runtime.hooks().contains(PluginHook.AGENT_PRE_INVOKE)
                        || runtime.hooks().contains(PluginHook.AGENT_POST_INVOKE))
                .orElse(false);
    }

    public List<String> validateAgentBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateAgentBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }

    public List<PluginDescriptor> search(String query, PluginMode mode, PluginHook hook, String tag) {
        String q = normalize(query);
        String normalizedTag = normalize(tag);
        return plugins().stream()
                .filter(p ->
                        q == null || contains(p.name(), q) || contains(p.description(), q) || contains(p.author(), q))
                .filter(p -> mode == null || p.mode().equals(mode.wireName()))
                .filter(p -> hook == null || p.hooks().contains(hook.wireName()))
                .filter(p ->
                        normalizedTag == null || p.tags().stream().anyMatch(v -> v.equalsIgnoreCase(normalizedTag)))
                .toList();
    }

    private List<PluginDescriptor> effectiveDescriptors(PluginRuntimeStore.Snapshot snapshot) {
        if (snapshot == null || snapshot.modes().isEmpty()) return configuredPlugins;
        return runtimePlugins.stream()
                .map(runtime -> {
                    RuntimePlugin effective = effective(runtime, snapshot);
                    PluginDescriptor base = runtime.descriptor();
                    return new PluginDescriptor(
                            base.name(),
                            base.kind(),
                            base.description(),
                            base.author(),
                            base.version(),
                            base.hooks(),
                            base.tags(),
                            effective.mode().wireName(),
                            effective.priority(),
                            effective.mode() == PluginMode.DISABLED ? "disabled" : "enabled");
                })
                .toList();
    }

    private RuntimePlugin effective(RuntimePlugin runtime, PluginRuntimeStore.Snapshot snapshot) {
        if (snapshot == null) return runtime;
        PluginMode override = snapshot.modes().get(runtime.name().toLowerCase(Locale.ROOT));
        return override == null
                ? runtime
                : new RuntimePlugin(
                        runtime.descriptor(), runtime.plugin(), override, runtime.priority(), runtime.hooks());
    }

    private boolean effectiveGlobal(PluginRuntimeStore.Snapshot snapshot) {
        return snapshot == null || snapshot.globallyEnabled() == null
                ? configuredGloballyEnabled
                : snapshot.globallyEnabled();
    }

    private PluginRuntimeStore.Snapshot snapshotOrNull() {
        if (runtimeStore == null) return null;
        try {
            return runtimeStore.snapshot();
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java:320", failure);
            LOG.warn(
                    "Plugin runtime override store unavailable; using configured plugin state; causeType={}",
                    failure.getClass().getName());
            return null;
        }
    }

    private static PluginDescriptor describe(
            CleverPlugin plugin, String name, PluginMode mode, Set<PluginHook> declaredHooks, int priority) {
        List<String> hooks =
                declaredHooks.stream().map(PluginHook::wireName).sorted().toList();
        Set<String> sourceTags = Objects.requireNonNull(plugin.tags(), "plugin tags");
        List<String> tags = sourceTags.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .distinct()
                .sorted()
                .toList();
        return new PluginDescriptor(
                name,
                required(plugin.kind(), "plugin kind"),
                safe(plugin.description()),
                safe(plugin.author()),
                safe(plugin.version()),
                hooks,
                tags,
                mode.wireName(),
                priority,
                mode == PluginMode.DISABLED ? "disabled" : "enabled");
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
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

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean contains(String value, String query) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(query);
    }

    record RuntimePlugin(
            PluginDescriptor descriptor, CleverPlugin plugin, PluginMode mode, int priority, Set<PluginHook> hooks) {
        String name() {
            return descriptor.name();
        }
    }
}
