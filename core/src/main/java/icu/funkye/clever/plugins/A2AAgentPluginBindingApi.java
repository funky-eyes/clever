package icu.funkye.clever.plugins;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** ContextForge-shaped per-agent/per-team A2A plugin binding control plane. */
public final class A2AAgentPluginBindingApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final IdentityStore identities;
    private final PluginRegistry plugins;
    private final A2AAgentPluginBindingStore store;
    private final AuditTrailService audit;

    public A2AAgentPluginBindingApi(
            AuthService auth,
            IdentityStore identities,
            PluginRegistry plugins,
            A2AAgentPluginBindingStore store,
            AuditTrailService audit) {
        this.auth = java.util.Objects.requireNonNull(auth, "auth");
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.audit = audit;
    }

    public void register(Router router) {
        router.post("/v1/a2a-agents/plugin-bindings", secure(this::upsert));
        router.get("/v1/a2a-agents/plugin-bindings", secure(this::listAll));
        router.delete("/v1/a2a-agents/plugin-bindings", secure(this::deleteReference));
        router.get("/v1/a2a-agents/plugin-bindings/{team_id}", secure(this::listTeam));
        router.delete("/v1/a2a-agents/plugin-bindings/{binding_id}", secure(this::deleteOne));
    }

    private GatewayResponse upsert(GatewayRequest request) throws Exception {
        String teamId = required(request.queryParam("team_id"), "team_id", 128);
        requireKnownTeam(teamId);
        requireTeamPermission(request.principal(), "tools.manage_plugins", teamId);
        ObjectNode body = objectBody(request);
        String agentName = requiredText(body, "agent_name", 512);
        String pluginId = requiredText(body, "plugin_id", 255);
        if (!plugins.supportsAgentBinding(pluginId)) {
            throw new IllegalArgumentException("Unknown or non-A2A plugin: " + pluginId);
        }
        PluginMode mode = bindingMode(nullableText(body, "mode"));
        int priority = intValue(body, "priority", 50, 1, 1000);
        JsonNode config = body.get("config");
        if (config == null || !config.isObject()) throw new IllegalArgumentException("config must be a JSON object");
        List<String> errors = plugins.validateAgentBindingConfig(pluginId, config);
        if (!errors.isEmpty())
            throw new IllegalArgumentException("Invalid " + pluginId + " config: " + String.join("; ", errors));
        String onError = onError(nullableText(body, "on_error"));
        String reference = nullableText(body, "binding_reference_id");
        A2AAgentPluginBindingStore.Binding saved = store.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        teamId,
                        agentName,
                        pluginId,
                        mode,
                        priority,
                        JSON.writeValueAsString(config),
                        onError,
                        reference),
                actor(request.principal()));
        GatewayResponse response = GatewayResponse.json(200, bindingJson(saved).toString());
        ManagementAuditSupport.record(
                audit, request, AuditAction.UPDATE, "a2a_agent_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse listAll(GatewayRequest request) throws Exception {
        Principal principal = request.principal();
        // Global listing is an unscoped control-plane operation. Team-scoped credentials
        // must use the resource-aware /{team_id} API instead.
        if (!principal.hasGlobalPermission("tools.read")) return error(403, "Global tools.read permission required");
        return bindingsResponse(store.list(null, request.queryParam("binding_reference_id")));
    }

    private GatewayResponse listTeam(GatewayRequest request) throws Exception {
        String teamId = required(request.pathParam("team_id"), "team_id", 128);
        requireKnownTeam(teamId);
        requireTeamPermission(request.principal(), "tools.read", teamId);
        String reference = request.queryParam("binding_reference_id");
        if (reference != null && !reference.isBlank()) {
            List<A2AAgentPluginBindingStore.Binding> values = store.list(null, reference);
            for (var binding : values) requireTeamPermission(request.principal(), "tools.read", binding.teamId());
            return bindingsResponse(values);
        }
        return bindingsResponse(store.list(teamId, null));
    }

    private GatewayResponse deleteReference(GatewayRequest request) throws Exception {
        String reference = required(request.queryParam("binding_reference_id"), "binding_reference_id", 255);
        // A reference can span multiple teams. Never check its current rows and then
        // delete all rows in a separate transaction under a team-scoped credential.
        if (!request.principal().hasGlobalPermission("tools.manage_plugins")) {
            return error(403, "Global tools.manage_plugins permission required");
        }
        List<A2AAgentPluginBindingStore.Binding> deleted = store.deleteByReference(reference);
        GatewayResponse response = bindingsResponse(deleted);
        ManagementAuditSupport.record(
                audit, request, AuditAction.DELETE, "a2a_agent_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse deleteOne(GatewayRequest request) throws Exception {
        String id = required(request.pathParam("binding_id"), "binding_id", 64);
        A2AAgentPluginBindingStore.Binding current = store.findById(id).orElse(null);
        if (current == null) return error(404, "Plugin binding not found");
        requireTeamPermission(request.principal(), "tools.manage_plugins", current.teamId());
        A2AAgentPluginBindingStore.Binding deleted = store.deleteById(id).orElse(null);
        if (deleted == null) return error(404, "Plugin binding not found");
        GatewayResponse response =
                GatewayResponse.json(200, bindingJson(deleted).toString());
        ManagementAuditSupport.record(
                audit, request, AuditAction.DELETE, "a2a_agent_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayHandler secure(GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingApi.java:147", e);
                return unauthorized(e.getMessage());
            }
            if (principal == null || !principal.authenticated()) return unauthorized("Authentication required");
            try {
                return delegate.handle(request.withPrincipal(principal));
            } catch (SecurityException denied) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingApi.java:155", denied);
                return error(403, denied.getMessage());
            } catch (IllegalArgumentException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingApi.java:159", invalid);
                return error(400, invalid.getMessage());
            }
        };
    }

    private void requireKnownTeam(String teamId) throws Exception {
        if (identities.findTeam(teamId).isEmpty()) throw new IllegalArgumentException("Unknown team: " + teamId);
    }

    private static void requireTeamPermission(Principal principal, String permission, String teamId) {
        if (principal.adminBypass()) return;
        if (principal.teams() == null
                || !principal.teams().contains(teamId)
                || !principal.hasPermission(permission, teamId)) {
            throw new SecurityException("Missing " + permission + " permission for team " + teamId);
        }
    }

    private static String actor(Principal principal) {
        return principal.subject() == null || principal.subject().isBlank() ? "system" : principal.subject();
    }

    private static String onError(String raw) {
        String value = raw == null ? "fail" : raw.trim().toLowerCase(Locale.ROOT);
        if (!value.equals("fail") && !value.equals("ignore") && !value.equals("disable")) {
            throw new IllegalArgumentException("on_error must be fail, ignore, or disable");
        }
        return value;
    }

    private static PluginMode bindingMode(String raw) {
        PluginMode mode = raw == null ? PluginMode.ENFORCE : PluginMode.parse(raw);
        if (mode == PluginMode.ENFORCE_IGNORE_ERROR)
            throw new IllegalArgumentException("binding mode must be enforce, permissive, or disabled");
        return mode;
    }

    private static GatewayResponse bindingsResponse(List<A2AAgentPluginBindingStore.Binding> values) {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode bindings = body.putArray("bindings");
        values.forEach(value -> bindings.add(bindingJson(value)));
        body.put("total", values.size());
        return GatewayResponse.json(200, body.toString());
    }

    private static ObjectNode bindingJson(A2AAgentPluginBindingStore.Binding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", binding.id());
        node.put("team_id", binding.teamId());
        node.put("agent_name", binding.agentName());
        node.put("plugin_id", binding.pluginId());
        node.put("mode", binding.mode().wireName());
        node.put("priority", binding.priority());
        try {
            node.set("config", JSON.readTree(binding.configJson()));
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingApi.java:217", ignored);
            node.set("config", JSON.createObjectNode());
        }
        node.put("on_error", binding.onError());
        if (binding.bindingReferenceId() == null) node.putNull("binding_reference_id");
        else node.put("binding_reference_id", binding.bindingReferenceId());
        node.put("created_at", Instant.ofEpochMilli(binding.createdAt()).toString());
        node.put("created_by", binding.createdBy());
        node.put("updated_at", Instant.ofEpochMilli(binding.updatedAt()).toString());
        node.put("updated_by", binding.updatedBy());
        node.put("version", binding.version());
        return node;
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode node = JSON.readTree(request.body());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) node;
    }

    private static String requiredText(JsonNode node, String field, int max) {
        return required(nullableText(node, field), field, max);
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static int intValue(JsonNode node, String field, int fallback, int min, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        int parsed = value.intValue();
        if (parsed < min || parsed > max)
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        return parsed;
    }

    private static String required(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(field + " is required");
        String value = raw.trim();
        if (value.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return value;
    }

    private static GatewayResponse unauthorized(String detail) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-management\""),
                errorBytes(detail));
    }

    private static GatewayResponse error(int status, String detail) {
        return GatewayResponse.json(status, new String(errorBytes(detail), StandardCharsets.UTF_8));
    }

    private static byte[] errorBytes(String detail) {
        return JSON.createObjectNode()
                .put("detail", detail == null ? "error" : detail)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
    }
}
