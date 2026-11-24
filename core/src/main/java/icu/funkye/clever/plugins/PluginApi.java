package icu.funkye.clever.plugins;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;

/** ContextForge-compatible discovery plus durable multi-replica runtime plugin management. */
public final class PluginApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final PluginRegistry registry;
    private final PluginRuntimeStore runtimeStore;
    private final AuditTrailService audit;

    public PluginApi(AuthService auth, PluginRegistry registry) {
        this(auth, registry, null, null);
    }

    public PluginApi(
            AuthService auth, PluginRegistry registry, PluginRuntimeStore runtimeStore, AuditTrailService audit) {
        this.auth = auth;
        this.registry = registry;
        this.runtimeStore = runtimeStore;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/v1/plugins", ApiSecurity.permission(auth, "plugins.read", this::list));
        router.get("/admin/plugins", ApiSecurity.permission(auth, "plugins.read", this::list));
        router.put("/admin/plugins", ApiSecurity.globalPermission(auth, "plugins.manage", this::setGlobal));
        router.put("/admin/plugins/{name}", ApiSecurity.globalPermission(auth, "plugins.manage", this::setMode));
    }

    private GatewayResponse list(GatewayRequest request) {
        PluginMode mode = PluginMode.parse(request.queryParam("mode"));
        PluginHook hook = PluginHook.parse(request.queryParam("hook"));
        List<PluginDescriptor> plugins =
                registry.search(request.queryParam("search"), mode, hook, request.queryParam("tag"));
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
            ArrayNode hooks = node.putArray("hooks");
            plugin.hooks().forEach(hooks::add);
            ArrayNode tags = node.putArray("tags");
            plugin.tags().forEach(tags::add);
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

    private GatewayResponse setGlobal(GatewayRequest request) throws Exception {
        if (runtimeStore == null) return ApiSecurity.error(503, "Plugin runtime store is unavailable");
        ObjectNode body = objectBody(request);
        if (!body.has("enabled")) throw new IllegalArgumentException("enabled is required");
        boolean enabled = booleanValue(body.get("enabled"));
        PluginRuntimeStore.Snapshot snapshot =
                runtimeStore.setGloballyEnabled(enabled, request.principal().subject());
        ObjectNode result = JSON.createObjectNode();
        result.put("plugins_enabled", snapshot.globallyEnabled() == null ? enabled : snapshot.globallyEnabled());
        result.put("jdbc_persisted", true);
        result.put("redis_persisted", false);
        result.put("version", snapshot.version());
        GatewayResponse response = GatewayResponse.json(200, result.toString());
        ManagementAuditSupport.record(audit, request, AuditAction.UPDATE, "plugin_runtime", "plugins.manage", response);
        return response;
    }

    private GatewayResponse setMode(GatewayRequest request) throws Exception {
        if (runtimeStore == null) return ApiSecurity.error(503, "Plugin runtime store is unavailable");
        String requested = request.pathParam("name");
        String pluginName = registry.installedNames().stream()
                .filter(name -> name.equalsIgnoreCase(requested == null ? "" : requested.trim()))
                .findFirst()
                .orElse(null);
        if (pluginName == null) {
            return ApiSecurity.error(
                    404, "Plugin not found. Available: " + String.join(", ", registry.installedNames()));
        }
        ObjectNode body = objectBody(request);
        JsonNode rawMode = body.get("mode");
        if (rawMode == null || !rawMode.isTextual()) throw new IllegalArgumentException("mode is required");
        PluginMode mode = PluginMode.parse(rawMode.asText());
        if (mode == null) throw new IllegalArgumentException("mode is required");
        PluginRuntimeStore.Snapshot snapshot =
                runtimeStore.setPluginMode(pluginName, mode, request.principal().subject());
        ObjectNode result = JSON.createObjectNode();
        result.put("plugin", pluginName);
        result.put(
                "mode",
                snapshot.modes().get(pluginName.toLowerCase(Locale.ROOT)).wireName());
        result.put("jdbc_persisted", true);
        result.put("redis_persisted", false);
        result.put("version", snapshot.version());
        GatewayResponse response = GatewayResponse.json(200, result.toString());
        ManagementAuditSupport.record(audit, request, AuditAction.UPDATE, "plugin_runtime", "plugins.manage", response);
        return response;
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode node = JSON.readTree(request.body());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) node;
    }

    private static boolean booleanValue(JsonNode value) {
        if (value == null || value.isNull()) throw new IllegalArgumentException("enabled is required");
        if (value.isBoolean()) return value.booleanValue();
        if (value.isTextual()) {
            String normalized = value.asText().trim().toLowerCase(Locale.ROOT);
            if (List.of("true", "1", "yes", "on").contains(normalized)) return true;
            if (List.of("false", "0", "no", "off").contains(normalized)) return false;
        }
        throw new IllegalArgumentException("enabled must be boolean");
    }
}
