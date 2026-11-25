package icu.funkye.clever.search;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.roots.RootRecord;
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** ContextForge v1.0.7-compatible unified search surface at GET /v1/search. */
public final class SearchApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final List<String> ALL_TYPES =
            List.of("servers", "gateways", "tools", "resources", "prompts", "agents", "teams", "users", "roots");
    private final AuthService auth;
    private final RegistryStore registry;
    private final IdentityStore identities;
    private final ServerStore servers;
    private final RootService roots;
    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;

    public SearchApi(
            AuthService auth,
            RegistryStore registry,
            IdentityStore identities,
            ServerStore servers,
            RootService roots) {
        this(auth, registry, identities, servers, roots, null, null);
    }

    public SearchApi(
            AuthService auth,
            RegistryStore registry,
            IdentityStore identities,
            ServerStore servers,
            RootService roots,
            LocalCatalogStore localCatalog) {
        this(auth, registry, identities, servers, roots, localCatalog, null);
    }

    public SearchApi(
            AuthService auth,
            RegistryStore registry,
            IdentityStore identities,
            ServerStore servers,
            RootService roots,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents) {
        this.auth = auth;
        this.registry = registry;
        this.identities = identities;
        this.servers = servers;
        this.roots = roots;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
    }

    public void register(Router router) {
        router.get("/v1/search", ApiSecurity.authenticated(auth, this::search));
    }

    private GatewayResponse search(GatewayRequest request) throws Exception {
        String q = value(request, "q", "");
        if (q.length() > 500) throw new IllegalArgumentException("q must be at most 500 characters");
        boolean includeInactive = bool(request, "include_inactive", false);
        int limit = boundedInt(request, "limit", 8, 1, 500);
        String limitAlias = request.queryParam("limit_per_type");
        int perType = limitAlias == null || limitAlias.isBlank()
                ? limit
                : parseBoundedInt("limit_per_type", limitAlias, 1, 500);
        String rawTypes = request.queryParam("entity_types");
        List<String> requested = requestedTypes(rawTypes);
        Principal principal = request.principal();

        boolean explicitlyUsersOnly = rawTypes != null && requested.size() == 1 && requested.contains("users");
        if (requested.contains("users") && !canSearchUsers(principal)) {
            if (explicitlyUsersOnly) throw new SecurityException("Missing permission to search users");
            requested = requested.stream().filter(v -> !"users".equals(v)).toList();
        }
        if (requested.isEmpty()) throw new IllegalArgumentException("No supported entity_types requested");

        String teamId = blankToNull(request.queryParam("team_id"));
        if (teamId != null
                && !principal.adminBypass()
                && (principal.teams() == null || !principal.teams().contains(teamId))) {
            throw new SecurityException("team_id is outside the credential scope");
        }
        Set<String> gatewayIds = csvSet(request.queryParam("gateway_id"));
        String rawTags = blankToNull(request.queryParam("tags"));
        List<List<String>> tagGroups = parseTagGroups(rawTags);

        ObjectNode results = JSON.createObjectNode();
        ArrayNode groups = JSON.createArrayNode();
        ArrayNode flat = JSON.createArrayNode();
        for (String type : requested) {
            ArrayNode items = searchType(type, request, q, includeInactive, perType, teamId, gatewayIds, tagGroups);
            results.set(type, items);
            ObjectNode group = groups.addObject();
            group.put("entity_type", type);
            group.put("count", items.size());
            group.set("items", items.deepCopy());
            for (var item : items) {
                ObjectNode copy = ((ObjectNode) item).deepCopy();
                copy.put("entity_type", type);
                flat.add(copy);
            }
        }

        ObjectNode body = JSON.createObjectNode();
        body.put("query", q);
        if (rawTags == null) body.putNull("tags");
        else body.put("tags", rawTags);
        ArrayNode types = body.putArray("entity_types");
        requested.forEach(types::add);
        body.put("limit_per_type", perType);
        ObjectNode applied = body.putObject("filters_applied");
        applied.put("q", q);
        if (rawTags == null) applied.putNull("tags");
        else applied.put("tags", rawTags);
        ArrayNode tg = applied.putArray("tag_groups");
        for (List<String> group : tagGroups) {
            ArrayNode a = tg.addArray();
            group.forEach(a::add);
        }
        if (teamId != null) applied.put("team_id", teamId);
        if (!gatewayIds.isEmpty()) {
            ArrayNode ids = applied.putArray("gateway_id");
            gatewayIds.forEach(ids::add);
        }
        applied.put("include_inactive", includeInactive);
        body.set("results", results);
        body.set("groups", groups);
        body.set("items", flat);
        body.put("count", flat.size());
        return GatewayResponse.json(200, body.toString());
    }

    private ArrayNode searchType(
            String type,
            GatewayRequest request,
            String q,
            boolean includeInactive,
            int limit,
            String teamId,
            Set<String> gatewayIds,
            List<List<String>> tagGroups)
            throws Exception {
        ArrayNode out = JSON.createArrayNode();
        Principal p = request.principal();
        switch (type) {
            case "gateways" -> {
                for (GatewayRecord g : registry.listGateways()) {
                    if (!includeInactive && !g.enabled()) continue;
                    if (!PermissionPolicy.can(p, "gateways.read", g.visibility(), g.teamId(), g.ownerId())) continue;
                    if (!teamMatches(teamId, g.teamId()) || !gatewayMatches(gatewayIds, g.id())) continue;
                    if (!matches(q, g.name(), g.url(), g.transport(), g.authType()) || !tagsMatch(tagGroups, List.of()))
                        continue;
                    out.add(gateway(g));
                    if (out.size() >= limit) break;
                }
            }
            case "tools" -> {
                for (ToolRecord t : registry.listTools(includeInactive)) {
                    if (!PermissionPolicy.can(p, "tools.read", t.visibility(), t.teamId(), t.ownerId())) continue;
                    if (!teamMatches(teamId, t.teamId()) || !gatewayMatches(gatewayIds, t.gatewayId())) continue;
                    if (!matches(q, t.name(), t.description()) || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(tool(t));
                    if (out.size() >= limit) break;
                }
                if (out.size() < limit && gatewayIds.isEmpty() && localCatalog != null) {
                    for (LocalToolRecord t : localCatalog.listTools(includeInactive)) {
                        if (!PermissionPolicy.can(p, "tools.read", t.visibility(), t.teamId(), t.ownerId())) continue;
                        if (!teamMatches(teamId, t.teamId())) continue;
                        if (!matches(q, t.name(), t.displayName(), t.description(), t.url())
                                || !tagsMatch(tagGroups, tags(t.tags()))) continue;
                        out.add(tool(t));
                        if (out.size() >= limit) break;
                    }
                }
            }
            case "resources" -> {
                for (ResourceRecord r : registry.listResources(includeInactive)) {
                    if (!PermissionPolicy.can(p, "resources.read", r.visibility(), r.teamId(), r.ownerId())) continue;
                    if (!teamMatches(teamId, r.teamId()) || !gatewayMatches(gatewayIds, r.gatewayId())) continue;
                    if (!matches(q, r.uri(), r.name(), r.description(), r.mimeType())
                            || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(resource(r));
                    if (out.size() >= limit) break;
                }
                if (out.size() < limit && gatewayIds.isEmpty() && localCatalog != null) {
                    for (LocalResourceRecord r : localCatalog.listResources(includeInactive)) {
                        if (!PermissionPolicy.can(p, "resources.read", r.visibility(), r.teamId(), r.ownerId()))
                            continue;
                        if (!teamMatches(teamId, r.teamId())) continue;
                        if (!matches(q, r.uri(), r.name(), r.description(), r.mimeType())
                                || !tagsMatch(tagGroups, tags(r.tags()))) continue;
                        out.add(resource(r));
                        if (out.size() >= limit) break;
                    }
                }
            }
            case "prompts" -> {
                for (PromptRecord pr : registry.listPrompts(includeInactive)) {
                    if (!PermissionPolicy.can(p, "prompts.read", pr.visibility(), pr.teamId(), pr.ownerId())) continue;
                    if (!teamMatches(teamId, pr.teamId()) || !gatewayMatches(gatewayIds, pr.gatewayId())) continue;
                    if (!matches(q, pr.name(), pr.description()) || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(prompt(pr));
                    if (out.size() >= limit) break;
                }
                if (out.size() < limit && gatewayIds.isEmpty() && localCatalog != null) {
                    for (LocalPromptRecord pr : localCatalog.listPrompts(includeInactive)) {
                        if (!PermissionPolicy.can(p, "prompts.read", pr.visibility(), pr.teamId(), pr.ownerId()))
                            continue;
                        if (!teamMatches(teamId, pr.teamId())) continue;
                        if (!matches(q, pr.name(), pr.displayName(), pr.description())
                                || !tagsMatch(tagGroups, tags(pr.tags()))) continue;
                        out.add(prompt(pr));
                        if (out.size() >= limit) break;
                    }
                }
            }
            case "teams" -> {
                if (!p.hasPermission("teams.read")) break;
                for (TeamRecord team : identities.listTeams()) {
                    if (teamId != null && !teamId.equals(team.id())) continue;
                    if (!p.adminBypass() && (p.teams() == null || !p.teams().contains(team.id()))) continue;
                    if (!p.adminBypass() && !p.hasPermission("teams.read", team.id())) continue;
                    if (!matches(q, team.name(), team.description()) || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(team(team));
                    if (out.size() >= limit) break;
                }
            }
            case "users" -> {
                if (!canSearchUsers(p)) break;
                for (UserRecord user : identities.listUsers()) {
                    if (!includeInactive && !user.enabled()) continue;
                    if (!matches(q, user.username(), user.email(), user.displayName())
                            || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(user(user));
                    if (out.size() >= limit) break;
                }
            }
            case "servers" -> {
                if (!p.hasPermission("servers.read")) break;
                for (ServerRecord server : servers.list()) {
                    if (!includeInactive && !server.enabled()) continue;
                    if (!PermissionPolicy.can(
                            p, "servers.read", server.visibility(), server.teamId(), server.ownerId())) continue;
                    if (!teamMatches(teamId, server.teamId()) || !serverGatewayMatches(gatewayIds, server)) continue;
                    if (!matches(q, server.name(), server.description(), server.icon())
                            || !tagsMatch(tagGroups, server.tags())) continue;
                    out.add(server(server));
                    if (out.size() >= limit) break;
                }
            }
            case "roots" -> {
                // Root configuration is a trust-boundary surface. Keep unified search aligned with RootApi:
                // default searches silently omit roots for non-admin identities instead of failing unrelated groups.
                if (!p.managementSession() || !p.adminBypass()) break;
                for (RootRecord root : roots.list()) {
                    if (!matches(q, root.uri(), root.name()) || !tagsMatch(tagGroups, List.of())) continue;
                    out.add(root(root));
                    if (out.size() >= limit) break;
                }
            }
            case "agents" -> {
                if (a2aAgents == null || !gatewayIds.isEmpty()) break;
                for (A2AAgentRecord a : a2aAgents.list(includeInactive)) {
                    if (!PermissionPolicy.can(p, "a2a.read", a.visibility(), a.teamId(), a.ownerId())) continue;
                    if (!teamMatches(teamId, a.teamId())) continue;
                    if (!matches(q, a.name(), a.description(), a.endpointUrl(), a.agentType())
                            || !tagsMatch(tagGroups, a.tags())) continue;
                    out.add(agent(a));
                    if (out.size() >= limit) break;
                }
            }
            default -> throw new IllegalArgumentException("Unsupported entity type: " + type);
        }
        return out;
    }

    private boolean serverGatewayMatches(Set<String> gatewayIds, ServerRecord server) throws Exception {
        if (gatewayIds.isEmpty()) return true;
        for (String id : server.toolIds()) {
            ToolRecord tool = registry.getTool(id).orElse(null);
            if (tool != null && gatewayIds.contains(tool.gatewayId())) return true;
        }
        for (String id : server.resourceIds()) {
            ResourceRecord resource = registry.getResource(id).orElse(null);
            if (resource != null && gatewayIds.contains(resource.gatewayId())) return true;
        }
        for (String id : server.promptIds()) {
            PromptRecord prompt = registry.getPrompt(id).orElse(null);
            if (prompt != null && gatewayIds.contains(prompt.gatewayId())) return true;
        }
        return false;
    }

    private static boolean canSearchUsers(Principal p) {
        return p.adminBypass() || p.hasGlobalPermission("users.read");
    }

    private static List<String> requestedTypes(String raw) {
        if (raw == null || raw.isBlank()) return ALL_TYPES;
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .map(v -> v.toLowerCase(Locale.ROOT))
                .filter(ALL_TYPES::contains)
                .forEach(valid::add);
        if (valid.isEmpty()) throw new IllegalArgumentException("entity_types contains no supported values");
        return List.copyOf(valid);
    }

    private static boolean matches(String q, String... values) {
        if (q == null || q.isBlank()) return true;
        String needle = q.toLowerCase(Locale.ROOT);
        for (String value : values)
            if (value != null && value.toLowerCase(Locale.ROOT).contains(needle)) return true;
        return false;
    }

    /** ContextForge tag expression: comma separates OR groups; plus requires all tags inside a group. */
    private static List<List<String>> parseTagGroups(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<List<String>> groups = new ArrayList<>();
        for (String orGroup : raw.split(",")) {
            List<String> required = Arrays.stream(orGroup.split("\\+"))
                    .map(String::trim)
                    .filter(v -> !v.isEmpty())
                    .toList();
            if (!required.isEmpty()) groups.add(required);
        }
        return List.copyOf(groups);
    }

    private static boolean tagsMatch(List<List<String>> groups, List<String> tags) {
        if (groups.isEmpty()) return true;
        Set<String> normalized = new LinkedHashSet<>();
        tags.forEach(t -> normalized.add(t.toLowerCase(Locale.ROOT)));
        return groups.stream()
                .anyMatch(group -> group.stream().allMatch(t -> normalized.contains(t.toLowerCase(Locale.ROOT))));
    }

    private static List<String> tags(JsonNode value) {
        if (value == null || !value.isArray()) return List.of();
        List<String> tags = new ArrayList<>();
        for (JsonNode node : value) if (node.isTextual() && !node.textValue().isBlank()) tags.add(node.textValue());
        return List.copyOf(tags);
    }

    private static boolean teamMatches(String requested, String actual) {
        return requested == null || requested.equals(actual);
    }

    private static boolean gatewayMatches(Set<String> requested, String actual) {
        return requested.isEmpty() || requested.contains(actual);
    }

    private static ObjectNode server(ServerRecord s) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", s.id());
        n.put("name", s.name());
        text(n, "description", s.description());
        text(n, "icon", s.icon());
        n.put("enabled", s.enabled());
        n.put("visibility", s.visibility().wireValue());
        scope(n, s.teamId(), s.ownerId());
        ArrayNode tags = n.putArray("tags");
        s.tags().forEach(tags::add);
        ArrayNode tools = n.putArray("associated_tools");
        s.toolIds().stream().sorted().forEach(tools::add);
        ArrayNode resources = n.putArray("associated_resources");
        s.resourceIds().stream().sorted().forEach(resources::add);
        ArrayNode prompts = n.putArray("associated_prompts");
        s.promptIds().stream().sorted().forEach(prompts::add);
        ArrayNode agents = n.putArray("associated_a2a_agents");
        s.a2aAgentIds().stream().sorted().forEach(agents::add);
        n.put("created_at", s.createdAt());
        n.put("updated_at", s.updatedAt());
        return n;
    }

    private static ObjectNode root(RootRecord r) {
        ObjectNode n = JSON.createObjectNode();
        n.put("uri", r.uri());
        text(n, "name", r.name());
        return n;
    }

    private static ObjectNode gateway(GatewayRecord g) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", g.id());
        n.put("name", g.name());
        n.put("url", g.url());
        n.put("transport", g.transport());
        n.put("enabled", g.enabled());
        n.put("visibility", g.visibility().wireValue());
        n.put("tool_count", g.toolCount());
        n.put("prompt_count", g.promptCount());
        n.put("resource_count", g.resourceCount());
        scope(n, g.teamId(), g.ownerId());
        return n;
    }

    private static ObjectNode tool(ToolRecord t) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", t.id());
        n.put("gateway_id", t.gatewayId());
        n.put("name", t.name());
        text(n, "description", t.description());
        n.put("enabled", t.enabled());
        n.put("visibility", t.visibility().wireValue());
        scope(n, t.teamId(), t.ownerId());
        return n;
    }

    private static ObjectNode resource(ResourceRecord r) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", r.id());
        n.put("gateway_id", r.gatewayId());
        n.put("uri", r.uri());
        text(n, "name", r.name());
        text(n, "description", r.description());
        text(n, "mimeType", r.mimeType());
        n.put("enabled", r.enabled());
        n.put("visibility", r.visibility().wireValue());
        scope(n, r.teamId(), r.ownerId());
        return n;
    }

    private static ObjectNode prompt(PromptRecord p) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", p.id());
        n.put("gateway_id", p.gatewayId());
        n.put("name", p.name());
        text(n, "description", p.description());
        n.put("enabled", p.enabled());
        n.put("visibility", p.visibility().wireValue());
        scope(n, p.teamId(), p.ownerId());
        return n;
    }

    private static ObjectNode tool(LocalToolRecord t) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", t.id());
        n.putNull("gateway_id");
        n.put("name", t.name());
        text(n, "displayName", t.displayName());
        text(n, "description", t.description());
        text(n, "url", t.url());
        n.put("integration_type", "REST");
        n.put("request_type", t.requestType());
        n.put("enabled", t.enabled());
        n.put("visibility", t.visibility().wireValue());
        scope(n, t.teamId(), t.ownerId());
        return n;
    }

    private static ObjectNode resource(LocalResourceRecord r) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", r.id());
        n.putNull("gateway_id");
        n.put("uri", r.uri());
        text(n, "name", r.name());
        text(n, "description", r.description());
        text(n, "mimeType", r.mimeType());
        n.put("enabled", r.enabled());
        n.put("visibility", r.visibility().wireValue());
        scope(n, r.teamId(), r.ownerId());
        return n;
    }

    private static ObjectNode prompt(LocalPromptRecord p) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", p.id());
        n.putNull("gateway_id");
        n.put("name", p.name());
        text(n, "displayName", p.displayName());
        text(n, "description", p.description());
        n.put("enabled", p.enabled());
        n.put("visibility", p.visibility().wireValue());
        scope(n, p.teamId(), p.ownerId());
        return n;
    }

    private static ObjectNode agent(A2AAgentRecord a) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", a.id());
        n.put("name", a.name());
        n.put("endpoint_url", a.endpointUrl());
        n.put("agent_type", a.agentType());
        text(n, "description", a.description());
        n.put("enabled", a.enabled());
        n.put("visibility", a.visibility().wireValue());
        ArrayNode tags = n.putArray("tags");
        a.tags().forEach(tags::add);
        scope(n, a.teamId(), a.ownerId());
        return n;
    }

    private static ObjectNode team(TeamRecord t) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", t.id());
        n.put("name", t.name());
        text(n, "description", t.description());
        n.put("created_at", t.createdAt());
        n.put("updated_at", t.updatedAt());
        return n;
    }

    private static ObjectNode user(UserRecord u) {
        ObjectNode n = JSON.createObjectNode();
        n.put("id", u.id());
        n.put("username", u.username());
        text(n, "email", u.email());
        text(n, "display_name", u.displayName());
        n.put("enabled", u.enabled());
        n.put("is_admin", u.admin());
        return n;
    }

    private static void scope(ObjectNode n, String team, String owner) {
        if (team != null) n.put("team_id", team);
        if (owner != null) n.put("owner_id", owner);
    }

    private static void text(ObjectNode n, String key, String value) {
        if (value != null) n.put(key, value);
    }

    private static String value(GatewayRequest request, String name, String fallback) {
        String v = request.queryParam(name);
        return v == null ? fallback : v;
    }

    private static boolean bool(GatewayRequest request, String name, boolean fallback) {
        String v = request.queryParam(name);
        if (v == null || v.isBlank()) return fallback;
        if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false"))
            throw new IllegalArgumentException(name + " must be true or false");
        return Boolean.parseBoolean(v);
    }

    private static int boundedInt(GatewayRequest r, String name, int fallback, int min, int max) {
        String v = r.queryParam(name);
        return v == null || v.isBlank() ? fallback : parseBoundedInt(name, v, min, max);
    }

    private static int parseBoundedInt(String name, String raw, int min, int max) {
        try {
            int v = Integer.parseInt(raw);
            if (v < min || v > max)
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            return v;
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/search/SearchApi.java:589", e);
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }

    private static Set<String> csvSet(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> s = new LinkedHashSet<>();
        Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .forEach(s::add);
        return Set.copyOf(s);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
