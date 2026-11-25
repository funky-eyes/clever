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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** ContextForge-shaped per-tool/per-team plugin binding control plane. */
public final class ToolPluginBindingApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final IdentityStore identities;
    private final PluginRegistry plugins;
    private final ToolPluginBindingStore store;
    private final AuditTrailService audit;

    public ToolPluginBindingApi(
            AuthService auth,
            IdentityStore identities,
            PluginRegistry plugins,
            ToolPluginBindingStore store,
            AuditTrailService audit) {
        this.auth = java.util.Objects.requireNonNull(auth, "auth");
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.audit = audit;
    }

    public void register(Router router) {
        router.post("/v1/tools/plugin_bindings", secure(this::upsert));
        router.get("/v1/tools/plugin_bindings", secure(this::listAll));
        router.delete("/v1/tools/plugin_bindings", secure(this::deleteReference));
        router.get("/v1/tools/plugin_bindings/{team_id}", secure(this::listTeam));
        router.delete("/v1/tools/plugin_bindings/{binding_id}", secure(this::deleteOne));
    }

    private GatewayResponse upsert(GatewayRequest request) throws Exception {
        Principal principal = request.principal();
        ObjectNode body = objectBody(request);
        JsonNode teamsNode = body.get("teams");
        if (teamsNode == null || !teamsNode.isObject() || teamsNode.isEmpty()) {
            throw new IllegalArgumentException("teams must be a non-empty object");
        }
        if (teamsNode.size() > 256) throw new IllegalArgumentException("at most 256 teams may be updated at once");

        List<ToolPluginBindingStore.Seed> seeds = new ArrayList<>();
        List<ToolPluginBindingStore.PruneScope> prunes = new ArrayList<>();
        var teams = teamsNode.properties().iterator();
        while (teams.hasNext()) {
            var teamEntry = teams.next();
            String teamId = required(teamEntry.getKey(), "team_id", 128);
            requireKnownTeam(teamId);
            requireTeamPermission(principal, "tools.manage_plugins", teamId);
            JsonNode teamValue = teamEntry.getValue();
            JsonNode policies = teamValue == null ? null : teamValue.get("policies");
            if (policies == null || !policies.isArray() || policies.isEmpty()) {
                throw new IllegalArgumentException("teams." + teamId + ".policies must be a non-empty array");
            }
            if (policies.size() > 1000)
                throw new IllegalArgumentException("at most 1000 policies are allowed per team");
            for (JsonNode policy : policies) {
                if (policy == null || !policy.isObject())
                    throw new IllegalArgumentException("plugin policy must be an object");
                String pluginId = requiredText(policy, "plugin_id", 255);
                requireInstalledPlugin(pluginId);
                PluginMode mode = bindingMode(nullableText(policy, "mode"));
                int priority = intValue(policy, "priority", 50, 1, 1000);
                String reference = nullableText(policy, "binding_reference_id");
                JsonNode config = policy.get("config");
                if (config == null || !config.isObject())
                    throw new IllegalArgumentException("config must be a JSON object");
                List<String> validationErrors = plugins.validateToolBindingConfig(pluginId, config);
                if (!validationErrors.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Invalid " + pluginId + " config: " + String.join("; ", validationErrors));
                }
                String configJson = JSON.writeValueAsString(config);
                Set<String> toolNames = toolNames(policy.get("tool_names"));
                for (String toolName : toolNames) {
                    seeds.add(new ToolPluginBindingStore.Seed(
                            teamId, toolName, pluginId, mode, priority, configJson, reference));
                }
                if (reference != null && !reference.isBlank()) {
                    prunes.add(new ToolPluginBindingStore.PruneScope(teamId, pluginId, reference, toolNames));
                }
            }
        }

        List<ToolPluginBindingStore.Binding> saved = store.upsert(seeds, prunes, principal.subject());
        GatewayResponse response = bindingsResponse(saved);
        ManagementAuditSupport.record(
                audit, request, AuditAction.UPDATE, "tool_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse listAll(GatewayRequest request) throws Exception {
        Principal principal = request.principal();
        // This endpoint lists every team's binding configuration. A coarse team-scoped
        // tools.read grant must never expose other teams' plugin policies.
        if (!principal.hasGlobalPermission("tools.read")) {
            return error(403, "Global tools.read permission required");
        }
        return bindingsResponse(store.list(null, request.queryParam("binding_reference_id")));
    }

    private GatewayResponse listTeam(GatewayRequest request) throws Exception {
        String teamId = required(request.pathParam("team_id"), "team_id", 128);
        requireKnownTeam(teamId);
        requireTeamPermission(request.principal(), "tools.read", teamId);
        String reference = request.queryParam("binding_reference_id");
        // Match ContextForge: binding_reference_id takes precedence over the path team.
        if (reference != null && !reference.isBlank()) {
            List<ToolPluginBindingStore.Binding> matching = store.list(null, reference);
            for (ToolPluginBindingStore.Binding binding : matching) {
                requireTeamPermission(request.principal(), "tools.read", binding.teamId());
            }
            return bindingsResponse(matching);
        }
        return bindingsResponse(store.list(teamId, null));
    }

    private GatewayResponse deleteReference(GatewayRequest request) throws Exception {
        String reference = request.queryParam("binding_reference_id");
        if (reference == null || reference.isBlank())
            throw new IllegalArgumentException("binding_reference_id is required");
        // Bulk reference deletion is global, including rows added concurrently.
        // A team-scoped preflight list cannot authorize a later unscoped DELETE.
        if (!request.principal().hasGlobalPermission("tools.manage_plugins")) {
            return error(403, "Global tools.manage_plugins permission required");
        }
        List<ToolPluginBindingStore.Binding> deleted = store.deleteByReference(reference);
        GatewayResponse response = bindingsResponse(deleted);
        ManagementAuditSupport.record(
                audit, request, AuditAction.DELETE, "tool_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse deleteOne(GatewayRequest request) throws Exception {
        String id = required(request.pathParam("binding_id"), "binding_id", 64);
        ToolPluginBindingStore.Binding current = store.list(null, null).stream()
                .filter(binding -> binding.id().equals(id))
                .findFirst()
                .orElse(null);
        if (current == null) return error(404, "Plugin binding not found");
        requireTeamPermission(request.principal(), "tools.manage_plugins", current.teamId());
        ToolPluginBindingStore.Binding deleted = store.deleteById(id).orElse(null);
        if (deleted == null) return error(404, "Plugin binding not found");
        GatewayResponse response =
                GatewayResponse.json(200, bindingJson(deleted).toString());
        ManagementAuditSupport.record(
                audit, request, AuditAction.DELETE, "tool_plugin_binding", "tools.manage_plugins", response);
        return response;
    }

    private GatewayHandler secure(GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java:182", e);
                return unauthorized(e.getMessage());
            }
            if (principal == null || !principal.authenticated()) return unauthorized("Authentication required");
            GatewayRequest authenticated = request.withPrincipal(principal);
            try {
                return delegate.handle(authenticated);
            } catch (SecurityException denied) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java:191", denied);
                return error(403, denied.getMessage());
            } catch (IllegalArgumentException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java:195", invalid);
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

    private void requireInstalledPlugin(String pluginId) {
        if (!plugins.supportsToolBinding(pluginId)) {
            throw new IllegalArgumentException("Unknown or non-tool plugin: " + pluginId);
        }
    }

    private static PluginMode bindingMode(String raw) {
        PluginMode mode = raw == null ? PluginMode.ENFORCE : PluginMode.parse(raw);
        if (mode == PluginMode.ENFORCE_IGNORE_ERROR) {
            throw new IllegalArgumentException("binding mode must be enforce, permissive, or disabled");
        }
        return mode;
    }

    private static Set<String> toolNames(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new IllegalArgumentException("tool_names must be a non-empty array");
        }
        if (node.size() > 5000) throw new IllegalArgumentException("at most 5000 tool_names are allowed per policy");
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) throw new IllegalArgumentException("tool_names entries must be strings");
            names.add(required(item.asText(), "tool name", 512));
        }
        return Set.copyOf(names);
    }

    private static GatewayResponse bindingsResponse(List<ToolPluginBindingStore.Binding> bindings) {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode items = body.putArray("bindings");
        for (ToolPluginBindingStore.Binding binding : bindings) items.add(bindingJson(binding));
        body.put("total", bindings.size());
        return GatewayResponse.json(200, body.toString());
    }

    private static ObjectNode bindingJson(ToolPluginBindingStore.Binding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", binding.id());
        node.put("team_id", binding.teamId());
        node.put("tool_name", binding.toolName());
        node.put("plugin_id", binding.pluginId());
        node.put("mode", binding.mode().wireName());
        node.put("priority", binding.priority());
        try {
            node.set("config", JSON.readTree(binding.configJson()));
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java:261", ignored);
            node.set("config", JSON.createObjectNode());
        }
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
                errorBytes(detail == null ? "Authentication required" : detail));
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
