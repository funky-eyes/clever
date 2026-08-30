from pathlib import Path

ROOT = Path('.')


def write(path: str, content: str) -> None:
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding='utf-8')


write('core/src/main/java/icu/funkye/clever/plugins/PluginMode.java', '''package icu.funkye.clever.plugins;

import java.util.Locale;

public enum PluginMode {
    ENFORCE("enforce"),
    ENFORCE_IGNORE_ERROR("enforce_ignore_error"),
    PERMISSIVE("permissive"),
    DISABLED("disabled");

    private final String wireName;

    PluginMode(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static PluginMode parse(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (PluginMode mode : values()) if (mode.wireName.equals(normalized)) return mode;
        throw new IllegalArgumentException("unknown plugin mode: " + value);
    }
}
''')

write('core/src/main/java/icu/funkye/clever/plugins/PluginHook.java', '''package icu.funkye.clever.plugins;

import java.util.Locale;

public enum PluginHook {
    PROMPT_PRE_FETCH("prompt_pre_fetch"),
    PROMPT_POST_FETCH("prompt_post_fetch"),
    TOOL_PRE_INVOKE("tool_pre_invoke"),
    TOOL_POST_INVOKE("tool_post_invoke"),
    RESOURCE_PRE_FETCH("resource_pre_fetch"),
    RESOURCE_POST_FETCH("resource_post_fetch"),
    HTTP_PRE_REQUEST("http_pre_request"),
    HTTP_AUTH_RESOLVE_USER("http_auth_resolve_user"),
    HTTP_AUTH_CHECK_PERMISSION("http_auth_check_permission"),
    HTTP_POST_REQUEST("http_post_request");

    private final String wireName;

    PluginHook(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static PluginHook parse(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (PluginHook hook : values()) if (hook.wireName.equals(normalized)) return hook;
        throw new IllegalArgumentException("unknown plugin hook: " + value);
    }
}
''')

write('core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java', '''package icu.funkye.clever.plugins;

import java.util.Set;

/** Build-time Java plugin SPI. Runtime/external plugins use a separate MCP adapter in later milestones. */
public interface CleverPlugin {
    String name();

    default String kind() { return getClass().getName(); }
    default String description() { return ""; }
    default String author() { return ""; }
    default String version() { return ""; }
    default Set<PluginHook> hooks() { return Set.of(); }
    default Set<String> tags() { return Set.of(); }
    default PluginMode mode() { return PluginMode.ENFORCE; }
    default int priority() { return 100; }
}
''')

write('core/src/main/java/icu/funkye/clever/plugins/PluginDescriptor.java', '''package icu.funkye.clever.plugins;

import java.util.List;

public record PluginDescriptor(
        String name,
        String kind,
        String description,
        String author,
        String version,
        List<String> hooks,
        List<String> tags,
        String mode,
        int priority,
        String status) {
}
''')

write('core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java', '''package icu.funkye.clever.plugins;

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
''')

write('core/src/main/java/icu/funkye/clever/plugins/PluginApi.java', '''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.util.List;

/** ContextForge v1.0.8-compatible plugin discovery surface. */
public final class PluginApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth;
    private final PluginRegistry registry;

    public PluginApi(AuthService auth, PluginRegistry registry) {
        this.auth = auth;
        this.registry = registry;
    }

    public void register(Router router) {
        router.get("/v1/plugins", ApiSecurity.permission(auth, "plugins.read", this::list));
    }

    private GatewayResponse list(GatewayRequest request) {
        PluginMode mode = PluginMode.parse(request.queryParam("mode"));
        PluginHook hook = PluginHook.parse(request.queryParam("hook"));
        List<PluginDescriptor> plugins = registry.search(request.queryParam("search"), mode, hook, request.queryParam("tag"));
        ObjectNode body = JSON.createObjectNode();
        body.put("plugins_globally_enabled", registry.globallyEnabled());
        ArrayNode out = body.putArray("plugins");
        int enabled = 0;
        for (PluginDescriptor plugin : plugins) {
            ObjectNode node = out.addObject();
            node.put("name", plugin.name());
            node.put("kind", plugin.kind());
            node.put("description", plugin.description());
            node.put("author", plugin.author());
            node.put("version", plugin.version());
            ArrayNode hooks = node.putArray("hooks"); plugin.hooks().forEach(hooks::add);
            ArrayNode tags = node.putArray("tags"); plugin.tags().forEach(tags::add);
            node.put("mode", plugin.mode());
            node.put("priority", plugin.priority());
            node.put("status", plugin.status());
            node.putObject("config_summary");
            if ("enabled".equals(plugin.status())) enabled++;
        }
        body.put("total", plugins.size());
        body.put("enabled_count", enabled);
        body.put("disabled_count", plugins.size() - enabled);
        return GatewayResponse.json(200, body.toString());
    }
}
''')

write('core/src/test/java/icu/funkye/clever/plugins/PluginRegistryTest.java', '''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PluginRegistryTest {
    @Test
    void discoveryIsOrderedAndSearchableWithoutConfigurationExposure() {
        CleverPlugin later = plugin("Audit", PluginMode.PERMISSIVE, 50, Set.of(PluginHook.HTTP_POST_REQUEST), Set.of("audit"));
        CleverPlugin first = plugin("PII Filter", PluginMode.ENFORCE, 10, Set.of(PluginHook.TOOL_PRE_INVOKE), Set.of("security", "pii"));
        PluginRegistry registry = new PluginRegistry(true, List.of(later, first));

        assertThat(registry.plugins()).extracting(PluginDescriptor::name).containsExactly("PII Filter", "Audit");
        assertThat(registry.search("filter", null, null, null)).extracting(PluginDescriptor::name).containsExactly("PII Filter");
        assertThat(registry.search(null, PluginMode.PERMISSIVE, null, null)).extracting(PluginDescriptor::name).containsExactly("Audit");
        assertThat(registry.search(null, null, PluginHook.TOOL_PRE_INVOKE, "PII")).extracting(PluginDescriptor::name).containsExactly("PII Filter");
    }

    @Test
    void disabledPluginIsReportedDisabled() {
        PluginRegistry registry = new PluginRegistry(false,
                List.of(plugin("Off", PluginMode.DISABLED, 1, Set.of(), Set.of())));
        assertThat(registry.globallyEnabled()).isFalse();
        assertThat(registry.plugins().getFirst().status()).isEqualTo("disabled");
    }

    private static CleverPlugin plugin(String name, PluginMode mode, int priority, Set<PluginHook> hooks, Set<String> tags) {
        return new CleverPlugin() {
            public String name() { return name; }
            public String description() { return name + " plugin"; }
            public String author() { return "clever"; }
            public String version() { return "1.0.0"; }
            public PluginMode mode() { return mode; }
            public int priority() { return priority; }
            public Set<PluginHook> hooks() { return hooks; }
            public Set<String> tags() { return tags; }
        };
    }
}
''')

role_path = ROOT / 'core/src/main/java/icu/funkye/clever/auth/RoleCatalog.java'
role = role_path.read_text(encoding='utf-8')
for needle in [
    '"llm.read", "llm.invoke",\n            "tokens.create"',
    '"a2a.read", "grpc.read", "llm.read", "tokens.create"',
    '"a2a.read", "grpc.read", "llm.read", "tokens.create"',
]:
    if needle in role:
        if '"llm.read", "llm.invoke",\n            "tokens.create"' == needle:
            role = role.replace(needle, '"llm.read", "llm.invoke", "plugins.read",\n            "tokens.create"')
        else:
            role = role.replace(needle, '"a2a.read", "grpc.read", "llm.read", "plugins.read", "tokens.create"')
role_path.write_text(role, encoding='utf-8')

app_path = ROOT / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
app = app_path.read_text(encoding='utf-8')
import_anchor = 'import icu.funkye.clever.persistence.StoreRegistry;\n'
if 'icu.funkye.clever.plugins.PluginApi' not in app:
    app = app.replace(import_anchor, import_anchor + 'import icu.funkye.clever.plugins.PluginApi;\nimport icu.funkye.clever.plugins.PluginRegistry;\n')
init_anchor = '        Router router = new Router(platformMetrics, telemetry);\n'
if 'PluginRegistry plugins = PluginRegistry.discoverFromSystem();' not in app:
    app = app.replace(init_anchor, '        PluginRegistry plugins = PluginRegistry.discoverFromSystem();\n' + init_anchor)
register_anchor = '        new CatalogApi(auth, store, config).register(router);\n'
if 'new PluginApi(auth, plugins).register(router);' not in app:
    app = app.replace(register_anchor, register_anchor + '        new PluginApi(auth, plugins).register(router);\n')
app_path.write_text(app, encoding='utf-8')

baseline_path = ROOT / 'scripts/native-image-dynamic-features.expected'
baseline = baseline_path.read_text(encoding='utf-8')
entry = 'service-loader|core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java|List<CleverPlugin> installed = ServiceLoader.load(CleverPlugin.class).stream()'
if entry not in baseline:
    lines = [line for line in baseline.splitlines() if line.strip()]
    lines.append(entry)
    baseline_path.write_text('\n'.join(sorted(lines)) + '\n', encoding='utf-8')
