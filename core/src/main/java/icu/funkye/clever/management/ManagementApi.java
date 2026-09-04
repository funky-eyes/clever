package icu.funkye.clever.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayDiagnosticService;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Initial ContextForge-compatible registry surface. Formal RBAC/OIDC replaces bootstrap auth next. */
public final class ManagementApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RegistryStore store;
    private final GatewayRegistryService registry;
    private final AuthService auth;
    private final IdentityStore identities;
    private final RegistryChangePublisher changes;
    private final LocalCatalogStore localCatalog;
    private final AuditTrailService audit;

    public ManagementApi(RegistryStore store, GatewayRegistryService registry, AuthService auth,
                         IdentityStore identities) {
        this(store, registry, auth, identities, null, null, null);
    }

    public ManagementApi(RegistryStore store, GatewayRegistryService registry, AuthService auth,
                         IdentityStore identities, RegistryChangePublisher changes) {
        this(store, registry, auth, identities, changes, null, null);
    }

    public ManagementApi(RegistryStore store, GatewayRegistryService registry, AuthService auth,
                         IdentityStore identities, RegistryChangePublisher changes, LocalCatalogStore localCatalog) {
        this(store, registry, auth, identities, changes, localCatalog, null);
    }

    public ManagementApi(RegistryStore store, GatewayRegistryService registry, AuthService auth,
                         IdentityStore identities, RegistryChangePublisher changes, LocalCatalogStore localCatalog,
                         AuditTrailService audit) {
        this.store = store;
        this.registry = registry;
        this.auth = auth;
        this.identities = identities;
        this.changes = changes;
        this.localCatalog = localCatalog;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/gateways", secure("gateways.read", this::listGateways));
        router.post("/gateways", secure("gateways.create", AuditAction.CREATE, "gateway", this::createGateway));
        router.get("/gateways/{id}", secure("gateways.read", this::getGateway));
        router.put("/gateways/{id}", secure("gateways.update", AuditAction.UPDATE, "gateway", this::updateGateway));
        router.delete("/gateways/{id}", secure("gateways.delete", AuditAction.DELETE, "gateway", this::deleteGateway));
        router.post("/gateways/{id}/refresh", secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGateway));
        router.post("/gateways/{id}/tools/refresh", secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGatewayCatalog));
        router.post("/v1/mcp-servers/test-handshake",
                secure("gateways.read", AuditAction.EXECUTE, "gateway-diagnostic", this::testGatewayHandshake));
        router.get("/tools", secure("tools.read", this::listTools));
        router.get("/resources", secure("resources.read", this::listResources));
        router.get("/prompts", secure("prompts.read", this::listPrompts));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try { principal = auth.authenticate(request); }
            catch (AuthenticationException e) { return unauthorized(e.getMessage()); }
            if (!principal.authenticated()) return unauthorized("Authentication required");
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, denied);
                return denied;
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (OptimisticLockException e) {
                response = error(409, e.getMessage());
            } catch (IllegalArgumentException e) {
                response = error(400, e.getMessage());
            } catch (Exception e) {
                response = error(502, "Management operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response;
        };
    }

    private GatewayResponse listGateways(GatewayRequest request) throws Exception {
        boolean includeInactive = queryBoolean(request, "include_inactive", false);
        String teamId = request.queryParam("team_id");
        Visibility visibility = queryVisibility(request);
        List<ObjectNode> values = new ArrayList<>();
        for (GatewayRecord gateway : store.listGateways()) {
            if (!includeInactive && !gateway.enabled()) continue;
            if (teamId != null && !java.util.Objects.equals(teamId, gateway.teamId())) continue;
            if (visibility != null && visibility != gateway.visibility()) continue;
            if (can(request.principal(), "gateways.read", gateway)) values.add(gatewayJson(gateway));
        }
        return paginated(request, "gateways", values);
    }

    private GatewayResponse getGateway(GatewayRequest request) throws Exception {
        GatewayRecord gateway = store.getGateway(request.pathParam("id")).orElse(null);
        if (gateway == null || !visible(request.principal(), gateway)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.read", gateway)) return error(403, "Missing permission for Gateway scope");
        return GatewayResponse.json(200, gatewayJson(gateway).toString());
    }

    private GatewayResponse createGateway(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String name = requiredText(body, "name");
        String url = requiredText(body, "url");
        String transport = normalizeTransport(text(body, "transport", "STREAMABLEHTTP"));
        Visibility visibility = Visibility.parse(text(body, "visibility", "public"));
        String teamId = nullableText(body, "team_id");
        Principal caller = request.principal();
        String ownerId = resolveOwner(body, visibility == Visibility.PRIVATE ? caller.subject() : null);
        validateScope(visibility, teamId);
        PermissionPolicy.requireForTarget(caller, "gateways.create", visibility, teamId, ownerId);
        long now = System.currentTimeMillis();
        GatewayRecord candidate = new GatewayRecord(UUID.randomUUID().toString(), name, url, transport,
                text(body, "auth_type", "open"), jsonObjectOrNull(body.get("oauth_config")),
                bool(body, "enabled", true), visibility, teamId, ownerId, stringMap(body.get("add_headers")),
                stringList(body.get("remove_headers")), now, now, 0, 0, 0, 0);
        GatewayRecord created = registry.createAndRefresh(candidate);
        return GatewayResponse.json(200, gatewayJson(created).toString());
    }

    private GatewayResponse updateGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing)) return error(403, "Missing permission for Gateway scope");
        ObjectNode body = objectBody(request);
        if (body.has("version") && body.path("version").asLong(-1) != existing.version()) {
            throw new OptimisticLockException("Gateway version does not match current version " + existing.version());
        }
        Visibility visibility = body.has("visibility")
                ? Visibility.parse(body.path("visibility").asText()) : existing.visibility();
        String teamId = body.has("team_id") ? nullableText(body, "team_id") : existing.teamId();
        validateScope(visibility, teamId);
        String ownerId = body.has("owner_id") || body.has("owner_email")
                ? resolveOwner(body, existing.ownerId()) : existing.ownerId();
        if (ownerId == null && visibility == Visibility.PRIVATE) ownerId = request.principal().subject();
        PermissionPolicy.requireForTarget(request.principal(), "gateways.update", visibility, teamId, ownerId);
        GatewayRecord update = new GatewayRecord(existing.id(), text(body, "name", existing.name()),
                text(body, "url", existing.url()), normalizeTransport(text(body, "transport", existing.transport())),
                text(body, "auth_type", existing.authType()),
                body.has("oauth_config") ? jsonObjectOrNull(body.get("oauth_config")) : existing.oauthConfig(),
                bool(body, "enabled", existing.enabled()), visibility, teamId, ownerId,
                body.has("add_headers") ? stringMap(body.get("add_headers")) : existing.addHeaders(),
                body.has("remove_headers") ? stringList(body.get("remove_headers")) : existing.removeHeaders(),
                existing.createdAt(), System.currentTimeMillis(), existing.version(), existing.toolCount(),
                existing.promptCount(), existing.resourceCount());
        boolean listVisibilityChanged = existing.enabled() != update.enabled()
                || existing.visibility() != update.visibility()
                || !java.util.Objects.equals(existing.teamId(), update.teamId())
                || !java.util.Objects.equals(existing.ownerId(), update.ownerId());
        RegistryChangePublisher.GatewayImpact impact = listVisibilityChanged && changes != null
                ? changes.captureGatewayImpact(existing.id()) : null;
        registry.validateConfiguration(update);
        GatewayRecord updated = store.updateGateway(update);
        if (impact != null) changes.publishGatewayImpact(updated, impact);
        return GatewayResponse.json(200, gatewayJson(updated).toString());
    }

    private GatewayResponse deleteGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.delete", existing)) return error(403, "Missing permission for Gateway scope");
        RegistryChangePublisher.GatewayImpact impact = changes == null ? null : changes.captureGatewayImpact(existing.id());
        if (!store.deleteGateway(existing.id())) return error(404, "Gateway not found");
        if (impact != null) changes.publishGatewayImpact(existing, impact);
        return GatewayResponse.empty(204);
    }

    private GatewayResponse refreshGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing)) return error(403, "Missing permission for Gateway scope");
        try {
            GatewayRecord refreshed = registry.refresh(existing.id(), request);
            return GatewayResponse.json(200, gatewayJson(refreshed).toString());
        } catch (McpServiceException e) {
            return refreshMcpFailure(existing, e);
        }
    }

    /** Context Forge-compatible manual catalog refresh with deterministic delta counts. */
    private GatewayResponse refreshGatewayCatalog(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing)) return error(403, "Missing permission for Gateway scope");
        if (!existing.enabled()) return error(409, "Gateway is disabled");
        try {
            GatewayRegistryService.RefreshResult result = registry.refreshCatalog(existing.id(), request);
            return GatewayResponse.json(200, refreshResultJson(result).toString());
        } catch (McpServiceException e) {
            return refreshMcpFailure(existing, e);
        }
    }

    private GatewayResponse testGatewayHandshake(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String baseUrl = requiredText(body, "base_url");
        String path = nullableText(body, "path");
        validateDiagnosticPath(path);
        String targetUrl = appendPath(baseUrl, path);
        Map<String, String> headers = diagnosticHeaders(body.get("headers"));
        String teamId = request.queryParam("team_id");
        GatewayRecord gateway = diagnosticGateway(request.principal(), baseUrl, targetUrl, teamId);
        GatewayDiagnosticService.HandshakeResult result = registry.testHandshake(gateway, request, headers);
        return GatewayResponse.json(200, handshakeJson(result).toString());
    }

    private GatewayRecord diagnosticGateway(Principal principal, String baseUrl, String targetUrl, String teamId)
            throws Exception {
        GatewayRecord matched = null;
        for (GatewayRecord candidate : store.listGateways()) {
            if (!candidate.enabled()) continue;
            if (teamId != null && !teamId.isBlank() && !java.util.Objects.equals(teamId, candidate.teamId())) continue;
            if (!sameDiagnosticBaseUrl(baseUrl, candidate.url())) continue;
            if (!can(principal, "gateways.read", candidate)) continue;
            matched = candidate;
            break;
        }
        long now = System.currentTimeMillis();
        if (matched == null) {
            return new GatewayRecord("diagnostic-" + UUID.randomUUID(), "diagnostic", targetUrl,
                    "STREAMABLEHTTP", "open", null, true, Visibility.PRIVATE, null, principal.subject(),
                    Map.of(), List.of(), now, now, 0, 0, 0, 0);
        }
        return new GatewayRecord(matched.id(), matched.name(), targetUrl, matched.transport(), matched.authType(),
                matched.oauthConfig(), true, matched.visibility(), matched.teamId(), matched.ownerId(),
                matched.addHeaders(), matched.removeHeaders(), matched.createdAt(), now, matched.version(),
                matched.toolCount(), matched.promptCount(), matched.resourceCount());
    }

    private static boolean sameDiagnosticBaseUrl(String requested, String registered) {
        try {
            URI left = URI.create(requested);
            URI right = URI.create(registered);
            return normalizedUri(left).equals(normalizedUri(right));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String normalizedUri(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isBlank()) path = "/";
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        int port = uri.getPort();
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        return scheme + "://" + host + (port < 0 ? "" : ":" + port) + path;
    }

    private static String appendPath(String baseUrl, String suffix) {
        URI base;
        try { base = URI.create(baseUrl); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("base_url must be a valid HTTP URL"); }
        String scheme = base.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || base.getHost() == null) {
            throw new IllegalArgumentException("base_url must be a valid HTTP URL");
        }
        if (base.getUserInfo() != null) throw new IllegalArgumentException("base_url must not contain user info");
        if (suffix == null || suffix.isBlank()) return base.toString();
        String basePath = base.getPath() == null ? "" : base.getPath();
        String joined = basePath.replaceAll("/+$", "") + "/" + suffix.replaceFirst("^/+", "");
        try {
            return new URI(base.getScheme(), null, base.getHost(), base.getPort(), joined,
                    base.getQuery(), base.getFragment()).toString();
        } catch (Exception e) {
            throw new IllegalArgumentException("path is invalid");
        }
    }

    private static void validateDiagnosticPath(String path) {
        if (path == null) return;
        for (int i = 0; i < path.length(); i++) {
            char value = path.charAt(i);
            if (value < 0x20 || value == 0x7f) throw new IllegalArgumentException("Path must not contain control characters");
        }
    }

    private static Map<String, String> diagnosticHeaders(JsonNode value) {
        if (value == null || value.isNull()) return Map.of();
        if (!value.isObject()) throw new IllegalArgumentException("headers must be an object");
        java.util.LinkedHashMap<String, String> result = new java.util.LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> {
            if (entry.getKey().isBlank() || !entry.getValue().isTextual()) {
                throw new IllegalArgumentException("headers keys and values must be strings");
            }
            if ("host".equalsIgnoreCase(entry.getKey())) return;
            result.put(entry.getKey(), entry.getValue().asText());
        });
        return Map.copyOf(result);
    }

    private static ObjectNode handshakeJson(GatewayDiagnosticService.HandshakeResult result) {
        ObjectNode body = JSON.createObjectNode();
        body.put("success", result.success());
        body.put("latency_ms", result.latencyMs());
        putNullable(body, "negotiation_path", result.negotiationPath());
        putNullable(body, "protocol_version", result.protocolVersion());
        putNullable(body, "server_name", result.serverName());
        putNullable(body, "server_version", result.serverVersion());
        if (result.capabilities() == null) body.putNull("capabilities"); else body.set("capabilities", result.capabilities());
        if (result.componentCounts() == null || result.componentCounts().isEmpty()) body.putNull("component_counts");
        else {
            ObjectNode counts = body.putObject("component_counts");
            result.componentCounts().forEach(counts::put);
        }
        body.put("counts_partial", result.countsPartial());
        body.put("credential_source", result.credentialSource());
        putNullable(body, "failure_class", result.failureClass());
        putNullable(body, "error", result.error());
        putNullable(body, "raw_preview", result.rawPreview());
        return body;
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field); else node.put(field, value);
    }

    private static ObjectNode refreshResultJson(GatewayRegistryService.RefreshResult result) {
        ObjectNode body = JSON.createObjectNode();
        body.put("success", true);
        body.put("gateway_id", result.gateway().id());
        body.put("refreshed", result.refreshed());
        body.put("tools_added", result.toolsAdded());
        body.put("tools_updated", result.toolsUpdated());
        body.put("tools_removed", result.toolsRemoved());
        body.put("resources_added", result.resourcesAdded());
        body.put("resources_updated", result.resourcesUpdated());
        body.put("resources_removed", result.resourcesRemoved());
        body.put("prompts_added", result.promptsAdded());
        body.put("prompts_updated", result.promptsUpdated());
        body.put("prompts_removed", result.promptsRemoved());
        body.put("tool_count", result.gateway().toolCount());
        body.put("resource_count", result.gateway().resourceCount());
        body.put("prompt_count", result.gateway().promptCount());
        return body;
    }

    private static GatewayResponse refreshMcpFailure(GatewayRecord gateway, McpServiceException error) {
        if (error.code() == -32004) {
            ObjectNode body = JSON.createObjectNode();
            body.put("detail", "Gateway refresh requires a valid caller-scoped upstream credential");
            body.put("gateway_id", gateway.id());
            if ("authorization_code".equalsIgnoreCase(oauthGrantType(gateway))) {
                body.put("authorize_url", "/oauth/authorize/" + gateway.id());
            }
            return GatewayResponse.json(409, body.toString());
        }
        return error(502, "Gateway refresh failed because the upstream request could not be completed");
    }

    private static String oauthGrantType(GatewayRecord gateway) {
        JsonNode config = gateway == null ? null : gateway.oauthConfig();
        return config == null || !config.isObject() ? "" : config.path("grant_type").asText("");
    }

    private GatewayResponse listTools(GatewayRequest request) throws Exception {
        boolean includeInactive = queryBoolean(request, "include_inactive", false);
        String teamId = request.queryParam("team_id");
        String gatewayId = request.queryParam("gateway_id");
        Visibility visibility = queryVisibility(request);
        List<ObjectNode> values = new ArrayList<>();
        for (ToolRecord tool : store.listTools(includeInactive)) {
            if (teamId != null && !java.util.Objects.equals(teamId, tool.teamId())) continue;
            if (gatewayId != null && !gatewayId.equals(tool.gatewayId())) continue;
            if (visibility != null && visibility != tool.visibility()) continue;
            if (PermissionPolicy.can(request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) {
                values.add(toolJson(tool));
            }
        }
        if (localCatalog != null && gatewayId == null) {
            for (LocalToolRecord tool : localCatalog.listTools(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, tool.teamId())) continue;
                if (visibility != null && visibility != tool.visibility()) continue;
                if (PermissionPolicy.can(request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) {
                    values.add(localToolJson(tool));
                }
            }
        }
        values.sort(java.util.Comparator.comparing((ObjectNode value) -> value.path("name").asText())
                .thenComparing(value -> value.path("id").asText()));
        return paginated(request, "tools", values);
    }

    private GatewayResponse listResources(GatewayRequest request) throws Exception {
        boolean includeInactive = queryBoolean(request, "include_inactive", false);
        String teamId = request.queryParam("team_id");
        Visibility visibility = queryVisibility(request);
        List<ObjectNode> values = new ArrayList<>();
        for (ResourceRecord resource : store.listResources(includeInactive)) {
            if (teamId != null && !java.util.Objects.equals(teamId, resource.teamId())) continue;
            if (visibility != null && visibility != resource.visibility()) continue;
            if (PermissionPolicy.can(request.principal(), "resources.read", resource.visibility(), resource.teamId(), resource.ownerId())) {
                values.add(resourceJson(resource));
            }
        }
        if (localCatalog != null) {
            for (LocalResourceRecord resource : localCatalog.listResources(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, resource.teamId())) continue;
                if (visibility != null && visibility != resource.visibility()) continue;
                if (PermissionPolicy.can(request.principal(), "resources.read", resource.visibility(), resource.teamId(), resource.ownerId())) {
                    values.add(localResourceJson(resource));
                }
            }
        }
        values.sort(java.util.Comparator.comparing((ObjectNode value) -> value.path("uri").asText())
                .thenComparing(value -> value.path("id").asText()));
        return paginated(request, "resources", values);
    }

    private GatewayResponse listPrompts(GatewayRequest request) throws Exception {
        boolean includeInactive = queryBoolean(request, "include_inactive", false);
        String teamId = request.queryParam("team_id");
        Visibility visibility = queryVisibility(request);
        List<ObjectNode> values = new ArrayList<>();
        for (PromptRecord prompt : store.listPrompts(includeInactive)) {
            if (teamId != null && !java.util.Objects.equals(teamId, prompt.teamId())) continue;
            if (visibility != null && visibility != prompt.visibility()) continue;
            if (PermissionPolicy.can(request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                values.add(promptJson(prompt));
            }
        }
        if (localCatalog != null) {
            for (LocalPromptRecord prompt : localCatalog.listPrompts(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, prompt.teamId())) continue;
                if (visibility != null && visibility != prompt.visibility()) continue;
                if (PermissionPolicy.can(request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                    values.add(localPromptJson(prompt));
                }
            }
        }
        values.sort(java.util.Comparator.comparing((ObjectNode value) -> value.path("name").asText())
                .thenComparing(value -> value.path("id").asText()));
        return paginated(request, "prompts", values);
    }

    private static GatewayResponse paginated(GatewayRequest request, String field, List<ObjectNode> values) {
        int start = 0;
        String cursor = request.queryParam("cursor");
        if (cursor != null && !cursor.isBlank()) {
            String afterId = decodeCursor(cursor);
            boolean found = false;
            for (int i = 0; i < values.size(); i++) {
                if (afterId.equals(values.get(i).path("id").asText())) {
                    start = i + 1;
                    found = true;
                    break;
                }
            }
            if (!found) throw new IllegalArgumentException("Invalid or stale cursor");
        }
        int limit = queryLimit(request);
        int end = limit == 0 ? values.size() : Math.min(values.size(), start + limit);
        ArrayNode page = JSON.createArrayNode();
        for (int i = start; i < end; i++) page.add(values.get(i));
        String nextCursor = end < values.size() && end > start
                ? encodeCursor(values.get(end - 1).path("id").asText()) : null;
        if (!queryBoolean(request, "include_pagination", false)) {
            return GatewayResponse.json(200, page.toString());
        }
        ObjectNode result = JSON.createObjectNode();
        result.set(field, page);
        if (nextCursor == null) result.putNull("nextCursor"); else result.put("nextCursor", nextCursor);
        return GatewayResponse.json(200, result.toString());
    }

    private static int queryLimit(GatewayRequest request) {
        String raw = request.queryParam("limit");
        if (raw == null || raw.isBlank()) return 0;
        try {
            int value = Integer.parseInt(raw);
            if (value < 0) throw new IllegalArgumentException("limit must be >= 0");
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be an integer");
        }
    }

    private static boolean queryBoolean(GatewayRequest request, String name, boolean fallback) {
        String raw = request.queryParam(name);
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw)) return true;
        if ("false".equalsIgnoreCase(raw)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static Visibility queryVisibility(GatewayRequest request) {
        String raw = request.queryParam("visibility");
        return raw == null || raw.isBlank() ? null : Visibility.parse(raw);
    }

    private static String encodeCursor(String id) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("v1:" + id).getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String cursor) {
        try {
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!value.startsWith("v1:") || value.length() <= 3) throw new IllegalArgumentException("Invalid cursor");
            return value.substring(3);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid cursor");
        }
    }

    private static boolean visible(Principal principal, GatewayRecord gateway) {
        return AccessPolicy.canSee(principal, gateway.visibility(), gateway.teamId(), gateway.ownerId());
    }

    private static boolean can(Principal principal, String permission, GatewayRecord gateway) {
        return PermissionPolicy.can(principal, permission, gateway.visibility(), gateway.teamId(), gateway.ownerId());
    }

    private ObjectNode gatewayJson(GatewayRecord g) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", g.id()); node.put("name", g.name()); node.put("url", g.url());
        node.put("transport", g.transport()); node.put("auth_type", g.authType()); node.put("enabled", g.enabled());
        node.put("oauth_configured", g.oauthConfig() != null && !g.oauthConfig().isEmpty());
        node.put("visibility", g.visibility().wireValue());
        if (g.teamId() != null) node.put("team_id", g.teamId()); else node.putNull("team_id");
        appendOwner(node, g.ownerId());
        ObjectNode headers = node.putObject("add_headers");
        g.addHeaders().keySet().forEach(key -> headers.put(key, "********"));
        ArrayNode remove = node.putArray("remove_headers"); g.removeHeaders().forEach(remove::add);
        node.put("created_at", g.createdAt()); node.put("updated_at", g.updatedAt()); node.put("version", g.version());
        node.put("tool_count", g.toolCount()); node.put("prompt_count", g.promptCount());
        node.put("resource_count", g.resourceCount());
        return node;
    }

    private ObjectNode toolJson(ToolRecord t) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", t.id()); node.put("gateway_id", t.gatewayId()); node.put("name", t.name());
        if (t.description() != null) node.put("description", t.description());
        node.set("inputSchema", t.inputSchema());
        if (t.outputSchema() != null) node.set("outputSchema", t.outputSchema());
        if (t.annotations() != null) node.set("annotations", t.annotations());
        if (t.meta() != null) node.set("_meta", t.meta());
        appendScope(node, t.enabled(), t.visibility(), t.teamId(), t.ownerId());
        return node;
    }

    private ObjectNode resourceJson(ResourceRecord r) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", r.id()); node.put("gateway_id", r.gatewayId()); node.put("uri", r.uri());
        if (r.name() != null) node.put("name", r.name()); if (r.description() != null) node.put("description", r.description());
        if (r.mimeType() != null) node.put("mimeType", r.mimeType()); if (r.meta() != null) node.set("_meta", r.meta());
        appendScope(node, r.enabled(), r.visibility(), r.teamId(), r.ownerId());
        return node;
    }

    private ObjectNode promptJson(PromptRecord p) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", p.id()); node.put("gateway_id", p.gatewayId()); node.put("name", p.name());
        if (p.description() != null) node.put("description", p.description());
        node.set("arguments", p.arguments()); if (p.meta() != null) node.set("_meta", p.meta());
        appendScope(node, p.enabled(), p.visibility(), p.teamId(), p.ownerId());
        return node;
    }

    private ObjectNode localToolJson(LocalToolRecord t) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", t.id()); node.putNull("gateway_id"); node.put("name", t.name());
        node.put("integration_type", "REST"); node.put("request_type", t.requestType()); node.put("url", t.url());
        if (t.displayName() != null) node.put("displayName", t.displayName());
        if (t.description() != null) node.put("description", t.description());
        node.set("inputSchema", t.inputSchema());
        if (t.outputSchema() != null) node.set("outputSchema", t.outputSchema());
        if (t.annotations() != null) node.set("annotations", t.annotations());
        if (t.jsonPathFilter() != null) node.put("jsonpath_filter", t.jsonPathFilter());
        if (t.tags() != null) node.set("tags", t.tags());
        if (t.authType() != null) node.put("auth_type", t.authType());
        node.put("auth_configured", t.authConfig() != null && !t.authConfig().isNull() && !t.authConfig().isEmpty());
        if (t.headers() != null && t.headers().isObject()) {
            ObjectNode headers = node.putObject("headers");
            t.headers().fieldNames().forEachRemaining(name -> headers.put(name, "********"));
        }
        if (t.rateLimit() != null) node.put("rate_limit", t.rateLimit());
        if (t.timeoutMs() != null) node.put("timeout", t.timeoutMs());
        if (t.baseUrl() != null) node.put("base_url", t.baseUrl());
        if (t.pathTemplate() != null) node.put("path_template", t.pathTemplate());
        node.set("query_mapping", t.queryMapping() == null ? JSON.createObjectNode() : t.queryMapping());
        node.set("header_mapping", t.headerMapping() == null ? JSON.createObjectNode() : t.headerMapping());
        node.set("cookie_mapping", t.cookieMapping() == null ? JSON.createObjectNode() : t.cookieMapping());
        if (t.bodyMode() != null) node.put("body_mode", t.bodyMode());
        if (t.bodyArgument() != null) node.put("body_argument", t.bodyArgument());
        if (t.bodyContentType() != null) node.put("body_content_type", t.bodyContentType());
        node.put("expose_passthrough", t.exposePassthrough());
        node.set("allowlist", t.allowlist() == null ? JSON.createArrayNode() : t.allowlist());
        appendScope(node, t.enabled(), t.visibility(), t.teamId(), t.ownerId());
        node.put("created_at", t.createdAt()); node.put("updated_at", t.updatedAt()); node.put("version", t.version());
        return node;
    }

    private ObjectNode localResourceJson(LocalResourceRecord r) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", r.id()); node.putNull("gateway_id"); node.put("uri", r.uri());
        if (r.name() != null) node.put("name", r.name());
        if (r.description() != null) node.put("description", r.description());
        if (r.mimeType() != null) node.put("mimeType", r.mimeType());
        if (r.tags() != null) node.set("tags", r.tags());
        appendScope(node, r.enabled(), r.visibility(), r.teamId(), r.ownerId());
        node.put("created_at", r.createdAt()); node.put("updated_at", r.updatedAt()); node.put("version", r.version());
        return node;
    }

    private ObjectNode localPromptJson(LocalPromptRecord p) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", p.id()); node.putNull("gateway_id"); node.put("name", p.name());
        if (p.displayName() != null) node.put("display_name", p.displayName());
        if (p.description() != null) node.put("description", p.description());
        node.set("arguments", p.arguments());
        if (p.tags() != null) node.set("tags", p.tags());
        appendScope(node, p.enabled(), p.visibility(), p.teamId(), p.ownerId());
        node.put("created_at", p.createdAt()); node.put("updated_at", p.updatedAt()); node.put("version", p.version());
        return node;
    }

    private void appendScope(ObjectNode node, boolean enabled, Visibility visibility, String teamId, String ownerId)
            throws Exception {
        node.put("enabled", enabled);
        node.put("visibility", visibility.wireValue());
        if (teamId != null) node.put("team_id", teamId); else node.putNull("team_id");
        appendOwner(node, ownerId);
    }

    private void appendOwner(ObjectNode node, String ownerId) throws Exception {
        if (ownerId == null) {
            node.putNull("owner_id");
            node.putNull("owner_email");
            return;
        }
        node.put("owner_id", ownerId);
        if (identities == null) {
            node.putNull("owner_email");
            return;
        }
        java.util.Optional<UserRecord> owner = identities.findUserById(ownerId);
        if (owner.isPresent() && owner.get().email() != null) node.put("owner_email", owner.get().email());
        else node.putNull("owner_email");
    }

    private String resolveOwner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullableText(body, "owner_id");
        if (body.has("owner_email")) {
            String login = nullableText(body, "owner_email");
            if (login == null) return null;
            if (identities == null) throw new IllegalArgumentException("owner_email resolution is unavailable");
            return identities.findUserByLogin(login)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    private static String normalizeTransport(String value) {
        String normalized = value == null ? "" : value.trim().replace("-", "").replace("_", "")
                .toUpperCase(java.util.Locale.ROOT);
        if (!"STREAMABLEHTTP".equals(normalized)) {
            throw new IllegalArgumentException("Clever MCP 2026-07-28 upstream transport must be STREAMABLEHTTP");
        }
        return "STREAMABLEHTTP";
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (!(body instanceof ObjectNode object)) throw new IllegalArgumentException("JSON object body required");
        return object;
    }

    private static String requiredText(ObjectNode body, String field) {
        String value = nullableText(body, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String text(ObjectNode body, String field, String fallback) {
        String value = nullableText(body, field); return value == null ? fallback : value;
    }

    private static String nullableText(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static boolean bool(ObjectNode body, String field, boolean fallback) {
        JsonNode value = body.get(field); return value == null || value.isNull() ? fallback : value.asBoolean();
    }

    private static JsonNode jsonObjectOrNull(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isObject()) throw new IllegalArgumentException("oauth_config must be an object");
        return value.deepCopy();
    }

    private static Map<String, String> stringMap(JsonNode value) {
        if (value == null || value.isNull()) return Map.of();
        if (!value.isObject()) throw new IllegalArgumentException("add_headers must be an object");
        java.util.LinkedHashMap<String, String> result = new java.util.LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> {
            if (entry.getKey().isBlank() || !entry.getValue().isTextual()) {
                throw new IllegalArgumentException("add_headers keys and values must be non-empty strings");
            }
            result.put(entry.getKey(), entry.getValue().asText());
        });
        return Map.copyOf(result);
    }

    private static List<String> stringList(JsonNode value) {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new IllegalArgumentException("remove_headers must be an array");
        java.util.ArrayList<String> result = new java.util.ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException("remove_headers must contain non-empty strings");
            }
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    private static void validateScope(Visibility visibility, String teamId) {
        if (visibility == Visibility.TEAM && (teamId == null || teamId.isBlank())) {
            throw new IllegalArgumentException("team_id is required for team visibility");
        }
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status, new String(errorBody(message), StandardCharsets.UTF_8));
    }

    private static byte[] errorBody(String message) {
        ObjectNode body = JSON.createObjectNode(); body.put("detail", message == null ? "error" : message);
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(401, Map.of("content-type", "application/json; charset=utf-8",
                "www-authenticate", "Bearer realm=\"clever-management\""), errorBody(message));
    }
}
