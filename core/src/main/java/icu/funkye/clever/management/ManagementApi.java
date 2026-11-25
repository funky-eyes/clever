package icu.funkye.clever.management;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.ExpectedVersionQuery;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;

/** Initial ContextForge-compatible registry surface. Formal RBAC/OIDC replaces bootstrap auth next. */
public final class ManagementApi {
    private static final Logger LOG = LoggerFactory.getLogger(ManagementApi.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final RegistryStore store;
    private final GatewayRegistryService registry;
    private final AuthService auth;
    private final IdentityStore identities;
    private final RegistryChangePublisher changes;
    private final LocalCatalogStore localCatalog;
    private final AuditTrailService audit;

    public ManagementApi(
            RegistryStore store, GatewayRegistryService registry, AuthService auth, IdentityStore identities) {
        this(store, registry, auth, identities, null, null, null);
    }

    public ManagementApi(
            RegistryStore store,
            GatewayRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes) {
        this(store, registry, auth, identities, changes, null, null);
    }

    public ManagementApi(
            RegistryStore store,
            GatewayRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            LocalCatalogStore localCatalog) {
        this(store, registry, auth, identities, changes, localCatalog, null);
    }

    public ManagementApi(
            RegistryStore store,
            GatewayRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            LocalCatalogStore localCatalog,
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
        router.post(
                "/gateways/{id}/refresh",
                secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGateway));
        router.post(
                "/gateways/{id}/tools/refresh",
                secure("gateways.update", AuditAction.EXECUTE, "gateway", this::refreshGatewayCatalog));
        router.get("/tools", secure("tools.read", this::listTools));
        router.get("/resources", secure("resources.read", this::listResources));
        router.get("/prompts", secure("prompts.read", this::listPrompts));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(
            String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ManagementApi.java:131", e);
                logManagementRejection(
                        "management.authenticate", permission, auditAction, resourceType, request.pathParam("id"), e);
                return unauthorized(e.getMessage());
            }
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ManagementApi.java:148", e);
                logManagementRejection(
                        managementOperation(permission, auditAction, resourceType),
                        permission,
                        auditAction,
                        resourceType,
                        request.pathParam("id"),
                        e);
                response = error(409, e.getMessage());
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ManagementApi.java:159", e);
                logManagementRejection(
                        managementOperation(permission, auditAction, resourceType),
                        permission,
                        auditAction,
                        resourceType,
                        request.pathParam("id"),
                        e);
                response = error(400, e.getMessage());
            } catch (Exception e) {
                logManagementFailure(
                        managementOperation(permission, auditAction, resourceType),
                        permission,
                        auditAction,
                        resourceType,
                        request.pathParam("id"),
                        e);
                response = error(502, "Management operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response;
        };
    }

    private static void logManagementRejection(
            String operation,
            String permission,
            AuditAction auditAction,
            String resourceType,
            String resourceId,
            Exception failure) {
        LOG.warn(
                "Management request rejected: operation={}, permission={}, action={}, resourceType={}, resourceId={}, "
                        + "failureType={}",
                operation,
                permission,
                auditAction == null ? "none" : auditAction.name(),
                resourceType == null ? "none" : resourceType,
                safeDiagnosticValue(resourceId),
                failure.getClass().getName());
    }

    private static String managementOperation(String permission, AuditAction auditAction, String resourceType) {
        if (resourceType == null || auditAction == null) return permission;
        return resourceType + "." + auditAction.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static void logManagementFailure(
            String operation,
            String permission,
            AuditAction auditAction,
            String resourceType,
            String resourceId,
            Throwable failure) {
        LOG.error(
                "Management operation failed: operation={}, permission={}, action={}, resourceType={}, resourceId={}, "
                        + "failureCategory={}, exceptionTypes={}, failureCodes={}, internalStack={}",
                operation,
                permission,
                auditAction == null ? "none" : auditAction.name(),
                resourceType == null ? "none" : resourceType,
                safeDiagnosticValue(resourceId),
                managementFailureCategory(failure),
                managementFailureTypes(failure),
                managementFailureCodes(failure),
                managementFailureStack(failure));
    }

    private static String safeDiagnosticValue(String value) {
        if (value == null || value.isBlank()) return "none";
        String sanitized = value.replaceAll("[\\p{Cc}]", "?");
        return sanitized.length() <= 128 ? sanitized : sanitized.substring(0, 128);
    }

    private static String managementFailureCategory(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof java.net.http.HttpTimeoutException
                    || failure instanceof java.net.SocketTimeoutException) return "timeout";
            if (failure instanceof java.net.ConnectException) return "connect";
            if (failure instanceof McpServiceException) return "upstream_mcp";
            if (failure instanceof java.sql.SQLException) return "storage";
            if (failure instanceof java.io.IOException) return "io";
            if (failure instanceof InterruptedException) return "interrupted";
        }
        return "internal";
    }

    private static String managementFailureTypes(Throwable failure) {
        StringJoiner types = new StringJoiner(" <- ");
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            types.add(failure.getClass().getName());
        }
        return types.length() == 0 ? "unknown" : types.toString();
    }

    private static String managementFailureCodes(Throwable failure) {
        StringJoiner codes = new StringJoiner(",");
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof McpServiceException mcp) codes.add("mcp=" + mcp.code());
            if (failure instanceof java.sql.SQLException sql) {
                String state = safeDiagnosticValue(sql.getSQLState());
                if (!"none".equals(state)) codes.add("sqlState=" + state);
                codes.add("sqlVendor=" + sql.getErrorCode());
            }
        }
        return codes.length() == 0 ? "none" : codes.toString();
    }

    private static String managementFailureStack(Throwable failure) {
        StringJoiner frames = new StringJoiner(" <- ");
        int recordedFrames = 0;
        for (int depth = 0;
                failure != null && depth < 8 && recordedFrames < 24;
                depth++, failure = failure.getCause()) {
            for (StackTraceElement frame : failure.getStackTrace()) {
                String className = frame.getClassName();
                if (className.startsWith("icu.funkye.clever.")) {
                    frames.add(className + "#" + frame.getMethodName() + ":" + frame.getLineNumber());
                    if (++recordedFrames >= 24) break;
                }
            }
        }
        return frames.length() == 0 ? "unknown" : frames.toString();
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
        if (!can(request.principal(), "gateways.read", gateway))
            return error(403, "Missing permission for Gateway scope");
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
        GatewayRecord candidate = new GatewayRecord(
                UUID.randomUUID().toString(),
                name,
                url,
                transport,
                text(body, "auth_type", "open"),
                jsonObjectOrNull(body.get("oauth_config")),
                bool(body, "enabled", true),
                visibility,
                teamId,
                ownerId,
                stringMap(body.get("add_headers")),
                stringList(body.get("remove_headers")),
                now,
                now,
                0,
                0,
                0,
                0,
                GatewayMode.parse(text(body, "gateway_mode", "catalog")));
        GatewayRecord created = registry.createAndRefresh(candidate);
        return GatewayResponse.json(200, gatewayJson(created).toString());
    }

    private GatewayResponse updateGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing))
            return error(403, "Missing permission for Gateway scope");
        ObjectNode body = objectBody(request);
        if (body.has("version") && body.path("version").asLong(-1) != existing.version()) {
            throw new OptimisticLockException("Gateway version does not match current version " + existing.version());
        }
        Visibility visibility = body.has("visibility")
                ? Visibility.parse(body.path("visibility").asText())
                : existing.visibility();
        String teamId = body.has("team_id") ? nullableText(body, "team_id") : existing.teamId();
        validateScope(visibility, teamId);
        String ownerId = body.has("owner_id") || body.has("owner_email")
                ? resolveOwner(body, existing.ownerId())
                : existing.ownerId();
        if (ownerId == null && visibility == Visibility.PRIVATE)
            ownerId = request.principal().subject();
        PermissionPolicy.requireForTarget(request.principal(), "gateways.update", visibility, teamId, ownerId);
        // Mode transitions could strand registered child entities and Virtual
        // Server associations. Keep mode immutable until those changes can be
        // fenced atomically with the Gateway version.
        if (body.has("gateway_mode") && GatewayMode.parse(text(body, "gateway_mode", "catalog")) != existing.mode()) {
            throw new IllegalArgumentException("Gateway mode cannot be changed after creation");
        }
        GatewayRecord update = new GatewayRecord(
                existing.id(),
                text(body, "name", existing.name()),
                text(body, "url", existing.url()),
                normalizeTransport(text(body, "transport", existing.transport())),
                text(body, "auth_type", existing.authType()),
                body.has("oauth_config") ? jsonObjectOrNull(body.get("oauth_config")) : existing.oauthConfig(),
                bool(body, "enabled", existing.enabled()),
                visibility,
                teamId,
                ownerId,
                gatewayHeadersForUpdate(body, existing.addHeaders()),
                body.has("remove_headers") ? stringList(body.get("remove_headers")) : existing.removeHeaders(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version(),
                existing.toolCount(),
                existing.promptCount(),
                existing.resourceCount(),
                existing.mode());
        boolean scopeChanged = existing.visibility() != update.visibility()
                || !java.util.Objects.equals(existing.teamId(), update.teamId())
                || !java.util.Objects.equals(existing.ownerId(), update.ownerId());
        boolean listVisibilityChanged = existing.enabled() != update.enabled() || scopeChanged;
        registry.validateConfiguration(update);
        boolean transactionalNotifications = changes != null && store.supportsTransactionalNotificationOutbox();
        GatewayRecord updated = transactionalNotifications
                ? store.updateGatewayAndEnqueueNotifications(update)
                : store.updateGateway(update);
        RegistryChangePublisher.GatewayImpact impact = !transactionalNotifications && listVisibilityChanged
                ? captureGatewayImpactBestEffort(updated.id())
                : null;
        if (impact != null) {
            if (scopeChanged) publishGatewayImpactBestEffort(existing, impact);
            publishGatewayImpactBestEffort(updated, impact);
        }
        return GatewayResponse.json(200, gatewayJson(updated).toString());
    }

    private GatewayResponse deleteGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.delete", existing))
            return error(403, "Missing permission for Gateway scope");
        var expected = ExpectedVersionQuery.parse(request);
        if (expected.isPresent()) {
            // Interface fallbacks perform a read followed by an unconditional delete. Only the
            // standard final JDBC store proves this new precondition atomically.
            if (!(store instanceof JdbcRegistryStore jdbc) || !jdbc.supportsAuthoritativeVersionedDelete())
                return error(503, "Versioned Gateway delete unavailable");
            if (expected.getAsLong() != existing.version()) return error(409, "Gateway version conflict");
        }
        boolean transactionalNotifications = changes != null && store.supportsTransactionalNotificationOutbox();
        boolean deleted = transactionalNotifications
                ? store.deleteGatewayIfVersionAndEnqueueNotifications(existing)
                : store.deleteGatewayIfVersion(existing.id(), existing.version());
        if (!deleted) {
            GatewayRecord current = store.getGateway(existing.id()).orElse(null);
            if (current != null) {
                if (expected.isPresent()
                        && (!visible(request.principal(), current)
                                || !can(request.principal(), "gateways.delete", current)))
                    return error(404, "Gateway not found");
                throw new OptimisticLockException("Gateway was modified concurrently before delete: " + existing.id());
            }
            return error(404, "Gateway not found");
        }
        if (!transactionalNotifications) publishGatewayRemovalBestEffort(existing);
        return GatewayResponse.empty(204);
    }

    private GatewayResponse refreshGateway(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing))
            return error(403, "Missing permission for Gateway scope");
        try {
            GatewayRecord refreshed = registry.refresh(existing.id(), request);
            return GatewayResponse.json(200, gatewayJson(refreshed).toString());
        } catch (McpServiceException e) {
            logManagementFailure(
                    "gateway.refresh", "gateways.update", AuditAction.EXECUTE, "gateway", existing.id(), e);
            return refreshMcpFailure(existing, e);
        }
    }

    /** Context Forge-compatible manual catalog refresh with deterministic delta counts. */
    private GatewayResponse refreshGatewayCatalog(GatewayRequest request) throws Exception {
        GatewayRecord existing = store.getGateway(request.pathParam("id")).orElse(null);
        if (existing == null || !visible(request.principal(), existing)) return error(404, "Gateway not found");
        if (!can(request.principal(), "gateways.update", existing))
            return error(403, "Missing permission for Gateway scope");
        if (!existing.enabled()) return error(409, "Gateway is disabled");
        try {
            GatewayRegistryService.RefreshResult result = registry.refreshCatalog(existing.id(), request);
            return GatewayResponse.json(200, refreshResultJson(result).toString());
        } catch (McpServiceException e) {
            logManagementFailure(
                    "gateway.catalog_refresh", "gateways.update", AuditAction.EXECUTE, "gateway", existing.id(), e);
            return refreshMcpFailure(existing, e);
        }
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

    private RegistryChangePublisher.GatewayImpact captureGatewayImpactBestEffort(String gatewayId) {
        if (changes == null || gatewayId == null) return null;
        try {
            return changes.captureGatewayImpact(gatewayId);
        } catch (Exception failure) {
            // The Gateway mutation is already committed; impact capture is notification best-effort only.
            logManagementFailure(
                    "registry_change.capture_gateway_impact",
                    "gateways.update",
                    AuditAction.UPDATE,
                    "gateway",
                    gatewayId,
                    failure);
            return null;
        }
    }

    private void publishGatewayImpactBestEffort(GatewayRecord gateway, RegistryChangePublisher.GatewayImpact impact) {
        if (changes == null || gateway == null || impact == null) return;
        try {
            changes.publishGatewayImpact(gateway, impact);
        } catch (Exception failure) {
            // The registry mutation is already committed; notification failure must not manufacture a false 5xx.
            logManagementFailure(
                    "registry_change.publish_gateway_impact",
                    "gateways.update",
                    AuditAction.UPDATE,
                    "gateway",
                    gateway.id(),
                    failure);
        }
    }

    private void publishGatewayRemovalBestEffort(GatewayRecord gateway) {
        if (changes == null || gateway == null) return;
        try {
            changes.publishGatewayRemoval(gateway);
        } catch (Exception failure) {
            // The Gateway is already deleted; journal failure must not manufacture a false 5xx.
            logManagementFailure(
                    "registry_change.publish_gateway_removal",
                    "gateways.delete",
                    AuditAction.DELETE,
                    "gateway",
                    gateway.id(),
                    failure);
        }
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
        return config == null || !config.isObject()
                ? ""
                : config.path("grant_type").asText("");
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
            if (PermissionPolicy.can(
                    request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) {
                values.add(toolJson(tool));
            }
        }
        if (localCatalog != null && gatewayId == null) {
            for (LocalToolRecord tool : localCatalog.listTools(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, tool.teamId())) continue;
                if (visibility != null && visibility != tool.visibility()) continue;
                if (PermissionPolicy.can(
                        request.principal(), "tools.read", tool.visibility(), tool.teamId(), tool.ownerId())) {
                    values.add(localToolJson(tool));
                }
            }
        }
        values.sort(java.util.Comparator.comparing(
                        (ObjectNode value) -> value.path("name").asText())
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
            if (PermissionPolicy.can(
                    request.principal(),
                    "resources.read",
                    resource.visibility(),
                    resource.teamId(),
                    resource.ownerId())) {
                values.add(resourceJson(resource));
            }
        }
        if (localCatalog != null) {
            for (LocalResourceRecord resource : localCatalog.listResources(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, resource.teamId())) continue;
                if (visibility != null && visibility != resource.visibility()) continue;
                if (PermissionPolicy.can(
                        request.principal(),
                        "resources.read",
                        resource.visibility(),
                        resource.teamId(),
                        resource.ownerId())) {
                    values.add(localResourceJson(resource));
                }
            }
        }
        values.sort(java.util.Comparator.comparing(
                        (ObjectNode value) -> value.path("uri").asText())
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
            if (PermissionPolicy.can(
                    request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                values.add(promptJson(prompt));
            }
        }
        if (localCatalog != null) {
            for (LocalPromptRecord prompt : localCatalog.listPrompts(includeInactive)) {
                if (teamId != null && !java.util.Objects.equals(teamId, prompt.teamId())) continue;
                if (visibility != null && visibility != prompt.visibility()) continue;
                if (PermissionPolicy.can(
                        request.principal(), "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) {
                    values.add(localPromptJson(prompt));
                }
            }
        }
        values.sort(java.util.Comparator.comparing(
                        (ObjectNode value) -> value.path("name").asText())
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
                ? encodeCursor(values.get(end - 1).path("id").asText())
                : null;
        if (!queryBoolean(request, "include_pagination", false)) {
            return GatewayResponse.json(200, page.toString());
        }
        ObjectNode result = JSON.createObjectNode();
        result.set(field, page);
        if (nextCursor == null) result.putNull("nextCursor");
        else result.put("nextCursor", nextCursor);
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/management/ManagementApi.java:698", e);
            throw new IllegalArgumentException("limit must be an integer", e);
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
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("v1:" + id).getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeCursor(String cursor) {
        try {
            String value = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!value.startsWith("v1:") || value.length() <= 3) throw new IllegalArgumentException("Invalid cursor");
            return value.substring(3);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/management/ManagementApi.java:727", e);
            throw new IllegalArgumentException("Invalid cursor", e);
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
        node.put("id", g.id());
        node.put("name", g.name());
        node.put("url", g.url());
        node.put("transport", g.transport());
        node.put("auth_type", g.authType());
        node.put("enabled", g.enabled());
        node.put("gateway_mode", g.mode().wireValue());
        node.put("oauth_configured", g.oauthConfig() != null && !g.oauthConfig().isEmpty());
        node.put("visibility", g.visibility().wireValue());
        if (g.teamId() != null) node.put("team_id", g.teamId());
        else node.putNull("team_id");
        appendOwner(node, g.ownerId());
        ObjectNode headers = node.putObject("add_headers");
        g.addHeaders().keySet().forEach(key -> headers.put(key, "********"));
        ArrayNode remove = node.putArray("remove_headers");
        g.removeHeaders().forEach(remove::add);
        node.put("created_at", g.createdAt());
        node.put("updated_at", g.updatedAt());
        node.put("version", g.version());
        node.put("tool_count", g.toolCount());
        node.put("prompt_count", g.promptCount());
        node.put("resource_count", g.resourceCount());
        return node;
    }

    private ObjectNode toolJson(ToolRecord t) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", t.id());
        node.put("gateway_id", t.gatewayId());
        node.put("name", t.name());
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
        node.put("id", r.id());
        node.put("gateway_id", r.gatewayId());
        node.put("uri", r.uri());
        if (r.name() != null) node.put("name", r.name());
        if (r.description() != null) node.put("description", r.description());
        if (r.mimeType() != null) node.put("mimeType", r.mimeType());
        if (r.meta() != null) node.set("_meta", r.meta());
        appendScope(node, r.enabled(), r.visibility(), r.teamId(), r.ownerId());
        return node;
    }

    private ObjectNode promptJson(PromptRecord p) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", p.id());
        node.put("gateway_id", p.gatewayId());
        node.put("name", p.name());
        if (p.description() != null) node.put("description", p.description());
        node.set("arguments", p.arguments());
        if (p.meta() != null) node.set("_meta", p.meta());
        appendScope(node, p.enabled(), p.visibility(), p.teamId(), p.ownerId());
        return node;
    }

    private ObjectNode localToolJson(LocalToolRecord t) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", t.id());
        node.putNull("gateway_id");
        node.put("name", t.name());
        node.put("integration_type", "REST");
        node.put("request_type", t.requestType());
        node.put("url", t.url());
        if (t.displayName() != null) node.put("displayName", t.displayName());
        if (t.description() != null) node.put("description", t.description());
        node.set("inputSchema", t.inputSchema());
        if (t.outputSchema() != null) node.set("outputSchema", t.outputSchema());
        if (t.annotations() != null) node.set("annotations", t.annotations());
        if (t.jsonPathFilter() != null) node.put("jsonpath_filter", t.jsonPathFilter());
        if (t.tags() != null) node.set("tags", t.tags());
        if (t.authType() != null) node.put("auth_type", t.authType());
        node.put(
                "auth_configured",
                t.authConfig() != null
                        && !t.authConfig().isNull()
                        && !t.authConfig().isEmpty());
        if (t.headers() != null && t.headers().isObject()) {
            ObjectNode headers = node.putObject("headers");
            t.headers().propertyNames().iterator().forEachRemaining(name -> headers.put(name, "********"));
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
        node.put("created_at", t.createdAt());
        node.put("updated_at", t.updatedAt());
        node.put("version", t.version());
        return node;
    }

    private ObjectNode localResourceJson(LocalResourceRecord r) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", r.id());
        node.putNull("gateway_id");
        node.put("uri", r.uri());
        if (r.name() != null) node.put("name", r.name());
        if (r.description() != null) node.put("description", r.description());
        if (r.mimeType() != null) node.put("mimeType", r.mimeType());
        if (r.tags() != null) node.set("tags", r.tags());
        appendScope(node, r.enabled(), r.visibility(), r.teamId(), r.ownerId());
        node.put("created_at", r.createdAt());
        node.put("updated_at", r.updatedAt());
        node.put("version", r.version());
        return node;
    }

    private ObjectNode localPromptJson(LocalPromptRecord p) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", p.id());
        node.putNull("gateway_id");
        node.put("name", p.name());
        if (p.displayName() != null) node.put("display_name", p.displayName());
        if (p.description() != null) node.put("description", p.description());
        node.set("arguments", p.arguments());
        if (p.tags() != null) node.set("tags", p.tags());
        appendScope(node, p.enabled(), p.visibility(), p.teamId(), p.ownerId());
        node.put("created_at", p.createdAt());
        node.put("updated_at", p.updatedAt());
        node.put("version", p.version());
        return node;
    }

    private void appendScope(ObjectNode node, boolean enabled, Visibility visibility, String teamId, String ownerId)
            throws Exception {
        node.put("enabled", enabled);
        node.put("visibility", visibility.wireValue());
        if (teamId != null) node.put("team_id", teamId);
        else node.putNull("team_id");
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
        if (owner.isPresent() && owner.get().email() != null)
            node.put("owner_email", owner.get().email());
        else node.putNull("owner_email");
    }

    private String resolveOwner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullableText(body, "owner_id");
        if (body.has("owner_email")) {
            String login = nullableText(body, "owner_email");
            if (login == null) return null;
            if (identities == null) throw new IllegalArgumentException("owner_email resolution is unavailable");
            return identities
                    .findUserByLogin(login)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    private static String normalizeTransport(String value) {
        String normalized = value == null
                ? ""
                : value.trim().replace("-", "").replace("_", "").toUpperCase(java.util.Locale.ROOT);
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
        String value = nullableText(body, field);
        return value == null ? fallback : value;
    }

    private static String nullableText(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static boolean bool(ObjectNode body, String field, boolean fallback) {
        JsonNode value = body.get(field);
        return value == null || value.isNull() ? fallback : value.asBoolean();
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
        value.properties().iterator().forEachRemaining(entry -> {
            if (entry.getKey().isBlank() || !entry.getValue().isTextual()) {
                throw new IllegalArgumentException("add_headers keys and values must be non-empty strings");
            }
            result.put(entry.getKey(), entry.getValue().asText());
        });
        return Map.copyOf(result);
    }

    private static Map<String, String> gatewayHeadersForUpdate(ObjectNode body, Map<String, String> existing) {
        boolean patchRequested = body.has("add_headers_patch") || body.has("add_headers_remove");
        if (!patchRequested) return body.has("add_headers") ? stringMap(body.get("add_headers")) : existing;
        if (body.has("add_headers")) {
            throw new IllegalArgumentException(
                    "add_headers cannot be combined with add_headers_patch or add_headers_remove");
        }

        java.util.LinkedHashMap<String, String> merged = new java.util.LinkedHashMap<>();
        if (existing != null) merged.putAll(existing);
        JsonNode removalNode = body.get("add_headers_remove");
        if (body.has("add_headers_remove") && (removalNode == null || !removalNode.isArray())) {
            throw new IllegalArgumentException("add_headers_remove must be an array");
        }
        List<String> removals = stringList(removalNode);
        for (String name : removals) {
            if (!validHttpFieldName(name))
                throw new IllegalArgumentException("add_headers_remove entries must be HTTP field names");
            removeHeaderCaseInsensitive(merged, name);
        }
        JsonNode patchNode = body.get("add_headers_patch");
        if (patchNode != null) {
            if (!patchNode.isObject()) throw new IllegalArgumentException("add_headers_patch must be an object");
            if (patchNode.size() > 128)
                throw new IllegalArgumentException("add_headers_patch may contain at most 128 entries");
            patchNode.properties().iterator().forEachRemaining(entry -> {
                String name = entry.getKey();
                JsonNode value = entry.getValue();
                if (!validHttpFieldName(name)
                        || !value.isTextual()
                        || value.asText().contains("\r")
                        || value.asText().contains("\n")) {
                    throw new IllegalArgumentException(
                            "add_headers_patch must contain valid HTTP names and string values");
                }
                removeHeaderCaseInsensitive(merged, name);
                merged.put(name, value.asText());
            });
        }
        if (merged.size() > 128) throw new IllegalArgumentException("add_headers may contain at most 128 entries");
        return Map.copyOf(merged);
    }

    private static void removeHeaderCaseInsensitive(Map<String, String> headers, String name) {
        List<String> matches = new ArrayList<>();
        headers.keySet().forEach(key -> {
            if (key.equalsIgnoreCase(name)) matches.add(key);
        });
        matches.forEach(headers::remove);
    }

    private static boolean validHttpFieldName(String name) {
        return name != null && name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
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
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "error" : message);
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-management\""),
                errorBody(message));
    }
}
