package icu.funkye.clever.servers;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AccessPolicy;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.ManagementSessionFence;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.ExpectedVersionQuery;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** ContextForge-compatible management surface for virtual MCP Servers. */
public final class ServerManagementApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private final ServerStore store;
    private final ServerRegistryService registry;
    private final AuthService auth;
    private final IdentityStore identities;
    private final RegistryChangePublisher changes;
    private final AuditTrailService audit;
    private final WorkloadStore workloads;

    public ServerManagementApi(
            ServerStore store, ServerRegistryService registry, AuthService auth, IdentityStore identities) {
        this(store, registry, auth, identities, null, null, null);
    }

    public ServerManagementApi(
            ServerStore store,
            ServerRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes) {
        this(store, registry, auth, identities, changes, null, null);
    }

    public ServerManagementApi(
            ServerStore store,
            ServerRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            AuditTrailService audit) {
        this(store, registry, auth, identities, changes, audit, null);
    }

    public ServerManagementApi(
            ServerStore store,
            ServerRegistryService registry,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            AuditTrailService audit,
            WorkloadStore workloads) {
        this.store = store;
        this.registry = registry;
        this.auth = auth;
        this.identities = identities;
        this.changes = changes;
        this.audit = audit;
        this.workloads = workloads;
    }

    public void register(Router router) {
        router.get("/servers", secure("servers.read", this::listServers));
        router.post("/servers", secure("servers.create", AuditAction.CREATE, "server", this::createServer));
        router.get("/servers/{id}", secure("servers.read", this::getServer));
        router.put("/servers/{id}", secure("servers.update", AuditAction.UPDATE, "server", this::updateServer));
        router.post(
                "/servers/{id}/associations",
                secure("servers.update", AuditAction.UPDATE, "server", this::changeAssociation));
        router.delete("/servers/{id}", secure("servers.delete", AuditAction.DELETE, "server", this::deleteServer));
        router.delete(
                "/servers/{id}/safe", secure("servers.delete", AuditAction.DELETE, "server", this::deleteServerSafely));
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
                        "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:117", e);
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
                        "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:132", e);
                response = error(409, e.getMessage());
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:136", e);
                response = error(400, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:140", e);
                response = error(502, "Server management operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response;
        };
    }

    private GatewayResponse listServers(GatewayRequest request) throws Exception {
        boolean includeInactive = queryBoolean(request, "include_inactive", false);
        String teamId = blankToNull(request.queryParam("team_id"));
        Visibility visibility = queryVisibility(request);
        List<ObjectNode> values = new ArrayList<>();
        for (ServerRecord server : store.list()) {
            if (!includeInactive && !server.enabled()) continue;
            if (teamId != null && !Objects.equals(teamId, server.teamId())) continue;
            if (visibility != null && visibility != server.visibility()) continue;
            if (PermissionPolicy.can(
                    request.principal(), "servers.read", server.visibility(), server.teamId(), server.ownerId())) {
                server = repairForManagement(server);
                if (server == null
                        || (!includeInactive && !server.enabled())
                        || (teamId != null && !Objects.equals(teamId, server.teamId()))
                        || (visibility != null && visibility != server.visibility())
                        || !PermissionPolicy.can(
                                request.principal(),
                                "servers.read",
                                server.visibility(),
                                server.teamId(),
                                server.ownerId())) continue;
                values.add(serverJson(server, request.principal()));
            }
        }
        return paginated(request, values);
    }

    private GatewayResponse getServer(GatewayRequest request) throws Exception {
        ServerRecord server = store.get(request.pathParam("id")).orElse(null);
        if (server == null
                || !AccessPolicy.canSee(request.principal(), server.visibility(), server.teamId(), server.ownerId())) {
            return error(404, "Server not found");
        }
        if (!PermissionPolicy.can(
                request.principal(), "servers.read", server.visibility(), server.teamId(), server.ownerId())) {
            return error(403, "Missing permission for Server scope");
        }
        server = repairForManagement(server);
        if (server == null
                || !AccessPolicy.canSee(request.principal(), server.visibility(), server.teamId(), server.ownerId()))
            return error(404, "Server not found");
        if (!PermissionPolicy.can(
                request.principal(), "servers.read", server.visibility(), server.teamId(), server.ownerId()))
            return error(403, "Missing permission for Server scope");
        return GatewayResponse.json(200, serverJson(server, request.principal()).toString());
    }

    private ServerRecord repairForManagement(ServerRecord server) throws Exception {
        if (server.incarnation() != null
                || !(store instanceof JdbcServerStore jdbc)
                || !jdbc.supportsAuthoritativeVersionedDelete()) return server;
        return jdbc.repairMissingIncarnation(server).orElse(null);
    }

    private GatewayResponse createServer(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        Principal caller = request.principal();
        String name = requiredText(body, "name");
        validateName(name);
        Visibility visibility = Visibility.parse(text(body, "visibility", "public"));
        String teamId = nullableText(body, "team_id");
        String ownerId = resolveOwner(body, caller.subject());
        long now = System.currentTimeMillis();
        ServerRecord candidate = new ServerRecord(
                body.hasNonNull("id")
                        ? validateUuid(body.path("id").asText(), "id")
                        : UUID.randomUUID().toString(),
                name,
                nullableText(body, "description"),
                nullableText(body, "icon"),
                stringList(body.get("tags"), "tags"),
                bool(body, "enabled", true),
                visibility,
                teamId,
                ownerId,
                idSet(firstPresent(body, "associated_tools", "associated_tool_ids"), "associated_tools"),
                idSet(body.get("associated_resources"), "associated_resources"),
                idSet(body.get("associated_prompts"), "associated_prompts"),
                idSet(body.get("associated_a2a_agents"), "associated_a2a_agents"),
                idSet(body.get("associated_grpc_services"), "associated_grpc_services"),
                now,
                now,
                0);
        ServerRecord created = registry.create(candidate, caller);
        return GatewayResponse.json(201, serverJson(created, caller).toString());
    }

    private GatewayResponse updateServer(GatewayRequest request) throws Exception {
        ServerRecord existing = store.get(request.pathParam("id")).orElse(null);
        if (existing == null
                || !AccessPolicy.canSee(
                        request.principal(), existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(404, "Server not found");
        }
        if (!PermissionPolicy.can(
                request.principal(), "servers.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(403, "Missing permission for Server scope");
        }
        ObjectNode body = objectBody(request);
        if (body.has("version") && body.path("version").asLong(-1) != existing.version()) {
            throw new OptimisticLockException("Server version does not match current version " + existing.version());
        }
        String name = text(body, "name", existing.name());
        validateName(name);
        Visibility visibility = body.has("visibility")
                ? Visibility.parse(body.path("visibility").asText())
                : existing.visibility();
        String teamId = body.has("team_id") ? nullableText(body, "team_id") : existing.teamId();
        String ownerId =
                body.has("owner_id") || body.has("owner_email") ? resolveOwner(body, null) : existing.ownerId();
        if (ownerId == null && visibility == Visibility.PRIVATE)
            ownerId = request.principal().subject();

        ServerRecord candidate = new ServerRecord(
                existing.id(),
                name,
                body.has("description") ? nullableText(body, "description") : existing.description(),
                body.has("icon") ? nullableText(body, "icon") : existing.icon(),
                body.has("tags") ? stringList(body.get("tags"), "tags") : existing.tags(),
                bool(body, "enabled", existing.enabled()),
                visibility,
                teamId,
                ownerId,
                body.has("associated_tools") || body.has("associated_tool_ids")
                        ? idSet(firstPresent(body, "associated_tools", "associated_tool_ids"), "associated_tools")
                        : existing.toolIds(),
                body.has("associated_resources")
                        ? idSet(body.get("associated_resources"), "associated_resources")
                        : existing.resourceIds(),
                body.has("associated_prompts")
                        ? idSet(body.get("associated_prompts"), "associated_prompts")
                        : existing.promptIds(),
                body.has("associated_a2a_agents")
                        ? idSet(body.get("associated_a2a_agents"), "associated_a2a_agents")
                        : existing.a2aAgentIds(),
                body.has("associated_grpc_services")
                        ? idSet(body.get("associated_grpc_services"), "associated_grpc_services")
                        : existing.grpcServiceIds(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        ServerRecord updated = registry.update(candidate, request.principal());
        if (changes != null && !store.supportsTransactionalNotificationOutbox()) {
            boolean scopeChanged = serverScopeChanged(existing, updated);
            if (toolsViewChanged(existing, updated)) {
                publishServerChangeBestEffort(() -> changes.serverToolsChanged(updated));
            }
            if (scopeChanged || !existing.resourceIds().equals(updated.resourceIds())) {
                publishServerChangeBestEffort(() -> changes.serverResourcesChanged(updated));
            }
            if (scopeChanged || !existing.promptIds().equals(updated.promptIds())) {
                publishServerChangeBestEffort(() -> changes.serverPromptsChanged(updated));
            }
        }
        return GatewayResponse.json(
                200, serverJson(updated, request.principal()).toString());
    }

    private GatewayResponse changeAssociation(GatewayRequest request) throws Exception {
        ManagementSessionFence session;
        try {
            session = auth.requireLocalAdminSession(request);
        } catch (AuthenticationException denied) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:313", denied);
            return error(403, "An unrestricted local platform administrator session is required");
        }
        ServerRecord server = store.get(request.pathParam("id")).orElse(null);
        if (server == null
                || !AccessPolicy.canSee(request.principal(), server.visibility(), server.teamId(), server.ownerId()))
            return error(404, "Server not found");
        if (!PermissionPolicy.can(
                request.principal(), "servers.update", server.visibility(), server.teamId(), server.ownerId()))
            return error(403, "Missing permission for Server scope");
        ObjectNode body = objectBody(request);
        JsonNode version = body.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0)
            throw new IllegalArgumentException("version must be a non-negative integer");
        if (version.longValue() != server.version()) throw new OptimisticLockException("Server version changed");
        ServerAssociationSnapshot.EntityType type =
                switch (requiredText(body, "type")) {
                    case "tool" -> ServerAssociationSnapshot.EntityType.TOOL;
                    case "resource" -> ServerAssociationSnapshot.EntityType.RESOURCE;
                    case "prompt" -> ServerAssociationSnapshot.EntityType.PROMPT;
                    case "a2a" -> ServerAssociationSnapshot.EntityType.A2A;
                    case "grpc" -> ServerAssociationSnapshot.EntityType.GRPC;
                    default -> throw new IllegalArgumentException("Unknown association type");
                };
        if (!auth.supportsAssociationSessionFence(store) || !registry.sharesAssociationAuthority(store, type))
            return error(503, "Transactional association changes unavailable");
        String operation = requiredText(body, "operation");
        if (!"add".equals(operation) && !"remove".equals(operation))
            throw new IllegalArgumentException("operation must be add or remove");
        String id = requiredText(body, "id");
        try {
            long updated =
                    registry.changeAssociation(server, request.principal(), session, type, id, "add".equals(operation));
            return GatewayResponse.json(
                    200,
                    JSON.createObjectNode()
                            .put("id", server.id())
                            .put("version", updated)
                            .toString());
        } catch (UnsupportedOperationException unsupported) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:354", unsupported);
            return error(503, "Transactional association changes unavailable");
        }
    }

    static boolean toolsViewChanged(ServerRecord before, ServerRecord after) {
        return serverScopeChanged(before, after)
                || !before.toolIds().equals(after.toolIds())
                || !before.a2aAgentIds().equals(after.a2aAgentIds())
                || !before.grpcServiceIds().equals(after.grpcServiceIds());
    }

    private static boolean serverScopeChanged(ServerRecord before, ServerRecord after) {
        return before.enabled() != after.enabled()
                || before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private static void publishServerChangeBestEffort(CheckedChange change) {
        try {
            change.publish();
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:378", ignored);
            // The Server mutation is already committed; journal failure must not manufacture a false 5xx.
        }
    }

    @FunctionalInterface
    private interface CheckedChange {
        void publish() throws Exception;
    }

    private GatewayResponse deleteServer(GatewayRequest request) throws Exception {
        ServerRecord existing = store.get(request.pathParam("id")).orElse(null);
        if (existing == null
                || !AccessPolicy.canSee(
                        request.principal(), existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(404, "Server not found");
        }
        if (!PermissionPolicy.can(
                request.principal(), "servers.delete", existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(403, "Missing permission for Server scope");
        }
        var expected = ExpectedVersionQuery.parse(request);
        if (expected.isPresent()) {
            if (!(store instanceof JdbcServerStore jdbc) || !jdbc.supportsAuthoritativeVersionedDelete())
                return error(503, "Versioned Server delete unavailable");
            if (expected.getAsLong() != existing.version()) return error(409, "Server version conflict");
        }
        if (workloads != null && workloads.referencesServer(existing.id())) {
            return error(
                    409, "Server is referenced by a Workload; remove the Workload Server assignment before deletion");
        }
        if (!store.deleteIfVersion(existing.id(), existing.version())) {
            ServerRecord current = store.get(existing.id()).orElse(null);
            if (current != null) {
                if (expected.isPresent()
                        && (!AccessPolicy.canSee(
                                        request.principal(), current.visibility(), current.teamId(), current.ownerId())
                                || !PermissionPolicy.can(
                                        request.principal(),
                                        "servers.delete",
                                        current.visibility(),
                                        current.teamId(),
                                        current.ownerId()))) return error(404, "Server not found");
                throw new OptimisticLockException("Server was modified concurrently before delete: " + existing.id());
            }
            return error(404, "Server not found");
        }
        ObjectNode result = JSON.createObjectNode();
        result.put("message", "Server deleted successfully");
        return GatewayResponse.json(200, result.toString());
    }

    private GatewayResponse deleteServerSafely(GatewayRequest request) throws Exception {
        var expectedVersion = ExpectedVersionQuery.parse(request);
        if (expectedVersion.isEmpty()) throw new IllegalArgumentException("expected_version is required");
        var tokens = request.queryParams().get("expected_incarnation");
        if (tokens == null
                || tokens.size() != 1
                || !tokens.getFirst()
                        .matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
            throw new IllegalArgumentException("expected_incarnation must be a single canonical UUID");
        String incarnation = tokens.getFirst().toLowerCase(java.util.Locale.ROOT);
        if (!(store instanceof JdbcServerStore jdbc) || !jdbc.supportsAuthoritativeVersionedDelete())
            return error(503, "Safe Server delete unavailable");
        ServerRecord existing = store.get(request.pathParam("id")).orElse(null);
        if (existing == null
                || !AccessPolicy.canSee(
                        request.principal(), existing.visibility(), existing.teamId(), existing.ownerId()))
            return error(404, "Server not found");
        if (!PermissionPolicy.can(
                request.principal(), "servers.delete", existing.visibility(), existing.teamId(), existing.ownerId()))
            return error(403, "Missing permission for Server scope");
        if (existing.incarnation() == null) return error(503, "Safe Server delete unavailable");
        if (expectedVersion.getAsLong() != existing.version() || !incarnation.equals(existing.incarnation()))
            return error(409, "Server version conflict");
        if (workloads != null && workloads.referencesServer(existing.id()))
            return error(
                    409, "Server is referenced by a Workload; remove the Workload Server assignment before deletion");
        if (!jdbc.deleteIfVersionAndIncarnation(existing, incarnation)) return error(409, "Server version conflict");
        ObjectNode result = JSON.createObjectNode();
        result.put("message", "Server deleted successfully");
        return GatewayResponse.json(200, result.toString());
    }

    private ObjectNode serverJson(ServerRecord server, Principal principal) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", server.id());
        node.put("name", server.name());
        if (server.description() == null) node.putNull("description");
        else node.put("description", server.description());
        if (server.icon() == null) node.putNull("icon");
        else node.put("icon", server.icon());
        ArrayNode tags = node.putArray("tags");
        server.tags().forEach(tags::add);
        node.put("enabled", server.enabled());
        node.put("visibility", server.visibility().wireValue());
        if (server.teamId() == null) node.putNull("team_id");
        else node.put("team_id", server.teamId());
        if (server.ownerId() == null) {
            node.putNull("owner_id");
            node.putNull("owner_email");
        } else {
            node.put("owner_id", server.ownerId());
            Optional<UserRecord> owner = identities.findUserById(server.ownerId());
            if (owner.isPresent() && owner.get().email() != null)
                node.put("owner_email", owner.get().email());
            else node.putNull("owner_email");
        }
        Set<String> visibleTools = registry.visibleToolIds(server, principal);
        Set<String> visibleResources = registry.visibleResourceIds(server, principal);
        Set<String> visiblePrompts = registry.visiblePromptIds(server, principal);
        Set<String> visibleA2A = registry.visibleA2AAgentIds(server, principal);
        Set<String> visibleGrpc = registry.visibleGrpcServiceIds(server, principal);
        appendIds(node, "associated_tools", visibleTools);
        appendIds(node, "associated_tool_ids", visibleTools);
        appendIds(node, "associated_resources", visibleResources);
        appendIds(node, "associated_prompts", visiblePrompts);
        appendIds(node, "associated_a2a_agents", visibleA2A);
        appendIds(node, "associated_grpc_services", visibleGrpc);
        node.put("created_at", server.createdAt());
        node.put("updated_at", server.updatedAt());
        node.put("version", server.version());
        if (server.incarnation() == null) node.putNull("incarnation");
        else node.put("incarnation", server.incarnation());
        node.putNull("metrics");
        return node;
    }

    private String resolveOwner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullableText(body, "owner_id");
        if (body.has("owner_email")) {
            String login = nullableText(body, "owner_email");
            if (login == null) return null;
            return identities
                    .findUserByLogin(login)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    private static GatewayResponse paginated(GatewayRequest request, List<ObjectNode> values) {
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
        result.set("servers", page);
        if (nextCursor == null) result.putNull("nextCursor");
        else result.put("nextCursor", nextCursor);
        return GatewayResponse.json(200, result.toString());
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (!(body instanceof ObjectNode object)) throw new IllegalArgumentException("JSON object body required");
        return object;
    }

    private static JsonNode firstPresent(ObjectNode body, String first, String second) {
        return body.has(first) ? body.get(first) : body.get(second);
    }

    private static Set<String> idSet(JsonNode value, String field) {
        if (value == null || value.isNull()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (value.isTextual()) {
            for (String item : value.asText().split(",")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) result.add(validateUuid(trimmed, field));
            }
            return Set.copyOf(result);
        }
        if (!value.isArray())
            throw new IllegalArgumentException(field + " must be an array or comma-separated UUID string");
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " must contain UUID strings");
            }
            result.add(validateUuid(item.asText().trim(), field));
        }
        return Set.copyOf(result);
    }

    private static List<String> stringList(JsonNode value, String field) {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new IllegalArgumentException(field + " must be an array");
        List<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " must contain non-empty strings");
            }
            result.add(item.asText().trim());
        }
        return List.copyOf(result);
    }

    private static void appendIds(ObjectNode node, String field, Set<String> ids) {
        ArrayNode values = node.putArray(field);
        ids.stream().sorted().forEach(values::add);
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
        return value == null || value.isNull() ? null : blankToNull(value.asText());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean bool(ObjectNode body, String field, boolean fallback) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be a boolean");
        return value.asBoolean();
    }

    private static Visibility queryVisibility(GatewayRequest request) {
        String raw = blankToNull(request.queryParam("visibility"));
        return raw == null ? null : Visibility.parse(raw);
    }

    private static int queryLimit(GatewayRequest request) {
        String raw = blankToNull(request.queryParam("limit"));
        if (raw == null) return 0;
        try {
            int value = Integer.parseInt(raw);
            if (value < 0) throw new IllegalArgumentException("limit must be >= 0");
            return value;
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:641", e);
            throw new IllegalArgumentException("limit must be an integer");
        }
    }

    private static boolean queryBoolean(GatewayRequest request, String name, boolean fallback) {
        String raw = blankToNull(request.queryParam(name));
        if (raw == null) return fallback;
        if ("true".equalsIgnoreCase(raw)) return true;
        if ("false".equalsIgnoreCase(raw)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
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
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:665", e);
            throw new IllegalArgumentException("Invalid cursor");
        }
    }

    private static String validateUuid(String value, String field) {
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/servers/ServerManagementApi.java:675", e);
            throw new IllegalArgumentException(field + " must contain UUID values");
        }
    }

    private static void validateName(String name) {
        if (name.length() > 255) throw new IllegalArgumentException("name must not exceed 255 characters");
        if (name.indexOf('\u0000') >= 0) throw new IllegalArgumentException("name contains invalid characters");
    }

    private static GatewayResponse error(int status, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "error" : message);
        return GatewayResponse.json(status, body.toString());
    }

    private static GatewayResponse unauthorized(String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "Unauthorized" : message);
        return new GatewayResponse(
                401,
                java.util.Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "www-authenticate", "Bearer realm=\"clever-management\""),
                body.toString().getBytes(StandardCharsets.UTF_8));
    }
}
