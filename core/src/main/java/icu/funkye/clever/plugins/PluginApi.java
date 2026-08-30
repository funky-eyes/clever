package icu.funkye.clever.plugins;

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
