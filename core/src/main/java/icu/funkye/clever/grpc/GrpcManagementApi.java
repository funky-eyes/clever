package icu.funkye.clever.grpc;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** ContextForge-shaped gRPC service registration API. Discovery and invocation are added in later slices. */
public final class GrpcManagementApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_MAX_MESSAGE_BYTES = 4L * 1024 * 1024;
    private static final long MAX_TIMEOUT_MS = 5L * 60 * 1000;
    private static final long MAX_MESSAGE_BYTES = 64L * 1024 * 1024;
    private final GrpcServiceStore store;
    private final AuthService auth;
    private final IdentityStore identities;
    private final UpstreamTargetPolicy targetPolicy;
    private final GrpcReflectionService reflection;
    private final RegistryChangePublisher changes;
    private final AuditTrailService audit;

    public GrpcManagementApi(
            GrpcServiceStore store,
            AuthService auth,
            IdentityStore identities,
            UpstreamTargetPolicy targetPolicy,
            AuditTrailService audit) {
        this(store, null, auth, identities, targetPolicy, null, null, audit);
    }

    public GrpcManagementApi(
            GrpcServiceStore store,
            AuthService auth,
            IdentityStore identities,
            UpstreamTargetPolicy targetPolicy,
            GrpcReflectionService reflection,
            AuditTrailService audit) {
        this(store, null, auth, identities, targetPolicy, reflection, null, audit);
    }

    public GrpcManagementApi(
            GrpcServiceStore store,
            AuthService auth,
            IdentityStore identities,
            UpstreamTargetPolicy targetPolicy,
            GrpcReflectionService reflection,
            RegistryChangePublisher changes,
            AuditTrailService audit) {
        this(store, null, auth, identities, targetPolicy, reflection, changes, audit);
    }

    public GrpcManagementApi(
            GrpcServiceStore store,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            UpstreamTargetPolicy targetPolicy,
            GrpcReflectionService reflection,
            RegistryChangePublisher changes,
            AuditTrailService audit) {
        this.store = Objects.requireNonNull(store, "store");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.targetPolicy = Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.reflection = reflection;
        this.changes = changes;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/grpc", secure("grpc.read", this::list));
        router.post("/grpc", secure("grpc.create", AuditAction.CREATE, "grpc_service", this::create));
        router.get("/grpc/{id}", secure("grpc.read", this::get));
        router.put("/grpc/{id}", secure("grpc.update", AuditAction.UPDATE, "grpc_service", this::update));
        router.delete("/grpc/{id}", secure("grpc.delete", AuditAction.DELETE, "grpc_service", this::delete));
        router.post("/grpc/{id}/reflect", secure("grpc.update", AuditAction.UPDATE, "grpc_service", this::reflect));
        router.get("/grpc/{id}/methods", secure("grpc.read", this::methods));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(String permission, AuditAction action, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:120", e);
                return unauthorized(e.getMessage());
            }
            if (!principal.authenticated()) return unauthorized("Authentication required");
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, denied);
                return denied;
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:135", e);
                response = error(400, e.getMessage());
            } catch (IllegalStateException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:139", e);
                response = error(409, e.getMessage());
            } catch (SecurityException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:143", e);
                response = error(403, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:147", e);
                response = error(500, "gRPC management operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, response);
            return response;
        };
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        boolean includeInactive = boolQuery(request, "include_inactive", false);
        String team = blank(request.queryParam("team_id"));
        Visibility visibility =
                request.queryParam("visibility") == null ? null : Visibility.parse(request.queryParam("visibility"));
        ArrayNode values = JSON.createArrayNode();
        for (GrpcServiceRecord service : store.list(includeInactive)) {
            if (team != null && !Objects.equals(team, service.teamId())) continue;
            if (visibility != null && visibility != service.visibility()) continue;
            if (PermissionPolicy.can(
                    request.principal(), "grpc.read", service.visibility(), service.teamId(), service.ownerId())) {
                values.add(json(service));
            }
        }
        return GatewayResponse.json(200, values.toString());
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        GrpcServiceRecord service = findByIdOrName(request.pathParam("id"));
        if (service == null
                || !PermissionPolicy.can(
                        request.principal(), "grpc.read", service.visibility(), service.teamId(), service.ownerId())) {
            return error(404, "gRPC service not found");
        }
        return GatewayResponse.json(200, json(service).toString());
    }

    private GatewayResponse create(GatewayRequest request) throws Exception {
        ObjectNode body = body(request);
        String name = required(body, "name", 512);
        if (store.findByName(name).isPresent()) return error(409, "gRPC service name already exists: " + name);
        GrpcTarget target = validateTarget(required(body, "target", 2048));
        Scope scope = scope(request.principal(), body, null, null, null, "grpc.create");
        long now = System.currentTimeMillis();
        GrpcServiceRecord candidate = new GrpcServiceRecord(
                UUID.randomUUID().toString(),
                name,
                target.authority(),
                nullable(body, "description", 4096),
                bool(body, "reflection_enabled", true),
                bool(body, "tls_enabled", false),
                nullable(body, "tls_cert_path", 2048),
                nullable(body, "tls_key_path", 2048),
                grpcMetadata(body.get("grpc_metadata")),
                strings(body.get("tags"), "tags", 64, 128),
                boundedLong(body.get("timeout_ms"), "timeout_ms", 1, MAX_TIMEOUT_MS, DEFAULT_TIMEOUT_MS),
                boundedLong(
                        body.get("max_message_bytes"),
                        "max_message_bytes",
                        1,
                        MAX_MESSAGE_BYTES,
                        DEFAULT_MAX_MESSAGE_BYTES),
                bool(body, "enabled", bool(body, "is_active", true)),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                now,
                now,
                0L);
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        GrpcServiceRecord created =
                transactionalNotification ? store.createAndEnqueueNotification(candidate) : store.create(candidate);
        refreshBestEffort(created);
        if (!transactionalNotification) publishToolChange(created);
        return GatewayResponse.json(201, json(created).toString());
    }

    private GatewayResponse update(GatewayRequest request) throws Exception {
        GrpcServiceRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null
                || !PermissionPolicy.can(
                        request.principal(),
                        "grpc.update",
                        existing.visibility(),
                        existing.teamId(),
                        existing.ownerId())) {
            return error(404, "gRPC service not found");
        }
        ObjectNode body = body(request);
        if (body.has("version")
                && boundedLong(body.get("version"), "version", 0, Long.MAX_VALUE, null) != existing.version()) {
            return error(409, "gRPC service version conflict");
        }
        Scope scope = scope(
                request.principal(), body, existing.visibility(), existing.teamId(), existing.ownerId(), "grpc.update");
        String name = body.has("name") ? required(body, "name", 512) : existing.name();
        Optional<GrpcServiceRecord> collision = store.findByName(name);
        if (collision.isPresent() && !collision.get().id().equals(existing.id())) {
            return error(409, "gRPC service name already exists: " + name);
        }
        String targetValue = body.has("target") ? required(body, "target", 2048) : existing.target();
        GrpcTarget target = validateTarget(targetValue);
        GrpcServiceRecord candidate = new GrpcServiceRecord(
                existing.id(),
                name,
                target.authority(),
                body.has("description") ? nullable(body, "description", 4096) : existing.description(),
                bool(body, "reflection_enabled", existing.reflectionEnabled()),
                bool(body, "tls_enabled", existing.tlsEnabled()),
                body.has("tls_cert_path") ? nullable(body, "tls_cert_path", 2048) : existing.tlsCertPath(),
                body.has("tls_key_path") ? nullable(body, "tls_key_path", 2048) : existing.tlsKeyPath(),
                grpcMetadataForUpdate(body, existing.grpcMetadata()),
                body.has("tags") ? strings(body.get("tags"), "tags", 64, 128) : existing.tags(),
                body.has("timeout_ms")
                        ? boundedLong(body.get("timeout_ms"), "timeout_ms", 1, MAX_TIMEOUT_MS, null)
                        : existing.timeoutMs(),
                body.has("max_message_bytes")
                        ? boundedLong(body.get("max_message_bytes"), "max_message_bytes", 1, MAX_MESSAGE_BYTES, null)
                        : existing.maxMessageBytes(),
                bool(body, "enabled", existing.enabled()),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        GrpcServiceRecord updated = transactionalNotification
                ? store.updateAndEnqueueNotification(candidate, existing.version())
                : store.update(candidate, existing.version());
        refreshBestEffort(updated);
        if (!transactionalNotification) {
            if (scopeChanged(existing, updated)) publishToolChange(existing);
            publishToolChange(updated);
        }
        return GatewayResponse.json(200, json(updated).toString());
    }

    private GatewayResponse reflect(GatewayRequest request) throws Exception {
        GrpcServiceRecord service = findByIdOrName(request.pathParam("id"));
        if (service == null
                || !PermissionPolicy.can(
                        request.principal(),
                        "grpc.update",
                        service.visibility(),
                        service.teamId(),
                        service.ownerId())) {
            return error(404, "gRPC service not found");
        }
        if (!service.enabled()) return error(409, "gRPC service is disabled");
        if (!service.reflectionEnabled()) return error(409, "gRPC reflection is disabled");
        if (reflection == null) return error(503, "gRPC reflection runtime is unavailable");
        try {
            GrpcDiscoverySnapshot snapshot = reflection.refresh(service);
            if (!store.supportsTransactionalNotifications()) publishToolChange(service);
            return GatewayResponse.json(200, discoveryJson(service, snapshot).toString());
        } catch (GrpcReflectionException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:303", e);
            // refresh() persists an unreachable snapshot best-effort, which can remove previously exposed MCP tools.
            if (!store.supportsTransactionalNotifications()) publishToolChange(service);
            return error(502, "gRPC reflection failed");
        }
    }

    private GatewayResponse methods(GatewayRequest request) throws Exception {
        GrpcServiceRecord service = findByIdOrName(request.pathParam("id"));
        if (service == null
                || !PermissionPolicy.can(
                        request.principal(), "grpc.read", service.visibility(), service.teamId(), service.ownerId())) {
            return error(404, "gRPC service not found");
        }
        ArrayNode methods = JSON.createArrayNode();
        Optional<GrpcDiscoverySnapshot> snapshot = store.discovery(service.id());
        if (snapshot.isPresent() && snapshot.get().configVersion() == service.version()) {
            for (GrpcMethodDefinition method : snapshot.get().methods()) methods.add(methodJson(method));
        }
        return GatewayResponse.json(
                200, JSON.createObjectNode().set("methods", methods).toString());
    }

    private GatewayResponse delete(GatewayRequest request) throws Exception {
        GrpcServiceRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null
                || !PermissionPolicy.can(
                        request.principal(),
                        "grpc.delete",
                        existing.visibility(),
                        existing.teamId(),
                        existing.ownerId())) {
            return error(404, "gRPC service not found");
        }
        boolean transactionalNotification = changes != null && store.supportsTransactionalNotifications();
        boolean deleted = transactionalNotification
                ? store.deleteIfVersionAndEnqueueNotification(existing)
                : store.deleteIfVersion(existing.id(), existing.version());
        if (!deleted) {
            return error(404, "gRPC service not found");
        }
        if (!transactionalNotification) publishToolChange(existing);
        return GatewayResponse.json(
                200,
                JSON.createObjectNode()
                        .put("message", "gRPC service deleted successfully")
                        .toString());
    }

    static String associatedServerId(ServerStore servers, String grpcServiceId) throws Exception {
        if (servers == null || grpcServiceId == null) return null;
        for (ServerRecord server : servers.list()) {
            if (server.grpcServiceIds().contains(grpcServiceId)) return server.id();
        }
        return null;
    }

    private GrpcServiceRecord findByIdOrName(String value) throws Exception {
        Optional<GrpcServiceRecord> byId = store.get(value);
        return byId.isPresent() ? byId.get() : store.findByName(value).orElse(null);
    }

    private GrpcTarget validateTarget(String value) {
        GrpcTarget target = GrpcTarget.parse(value);
        targetPolicy.validateHostPort(target.host(), target.port());
        return target;
    }

    private Scope scope(
            Principal principal,
            ObjectNode body,
            Visibility current,
            String currentTeam,
            String currentOwner,
            String permission)
            throws Exception {
        Visibility visibility = body.has("visibility")
                ? Visibility.parse(body.path("visibility").asText())
                : current == null ? Visibility.PUBLIC : current;
        String teamId = body.has("team_id") ? nullable(body, "team_id", 64) : currentTeam;
        String ownerId = body.has("owner_id") || body.has("owner_email") ? owner(body, currentOwner) : currentOwner;
        if (visibility == Visibility.PRIVATE && ownerId == null) ownerId = principal.subject();
        ServerRegistryService.validateScope(visibility, teamId, ownerId);
        PermissionPolicy.requireForTarget(principal, permission, visibility, teamId, ownerId);
        return new Scope(visibility, teamId, ownerId);
    }

    private String owner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullable(body, "owner_id", 64);
        if (body.has("owner_email")) {
            String value = nullable(body, "owner_email", 512);
            if (value == null) return null;
            return identities
                    .findUserByLogin(value)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    private ObjectNode json(GrpcServiceRecord service) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", service.id());
        node.put("name", service.name());
        node.put("target", service.target());
        if (service.description() == null) node.putNull("description");
        else node.put("description", service.description());
        node.put("reflection_enabled", service.reflectionEnabled());
        node.put("tls_enabled", service.tlsEnabled());
        if (service.tlsCertPath() == null) node.putNull("tls_cert_path");
        else node.put("tls_cert_path", service.tlsCertPath());
        if (service.tlsKeyPath() == null) node.putNull("tls_key_path");
        else node.put("tls_key_path", service.tlsKeyPath());
        node.put("grpc_metadata_configured", service.metadataConfigured());
        ArrayNode metadataNames = node.putArray("grpc_metadata_names");
        JsonNode metadata = service.grpcMetadata();
        if (metadata != null && metadata.isObject()) {
            metadata.properties().iterator().forEachRemaining(entry -> metadataNames.add(entry.getKey()));
        }
        node.set("tags", JSON.valueToTree(service.tags()));
        node.put("timeout_ms", service.timeoutMs());
        node.put("max_message_bytes", service.maxMessageBytes());
        node.put("enabled", service.enabled());
        node.put("is_active", service.enabled());
        node.put("visibility", service.visibility().wireValue());
        if (service.teamId() == null) node.putNull("team_id");
        else node.put("team_id", service.teamId());
        if (service.ownerId() == null) {
            node.putNull("owner_id");
            node.putNull("owner_email");
        } else {
            node.put("owner_id", service.ownerId());
            Optional<UserRecord> owner = identities.findUserById(service.ownerId());
            if (owner.isPresent() && owner.get().email() != null)
                node.put("owner_email", owner.get().email());
            else node.putNull("owner_email");
        }
        Optional<GrpcDiscoverySnapshot> discovery = store.discovery(service.id());
        if (discovery.isPresent() && discovery.get().configVersion() == service.version()) {
            GrpcDiscoverySnapshot value = discovery.get();
            node.put("reachable", value.reachable());
            node.put("service_count", value.serviceCount());
            node.put("method_count", value.methodCount());
            node.put("last_reflection", value.lastReflection());
        } else {
            node.put("reachable", false);
            node.put("service_count", 0);
            node.put("method_count", 0);
            node.putNull("last_reflection");
        }
        node.put("created_at", service.createdAt());
        node.put("updated_at", service.updatedAt());
        node.put("version", service.version());
        return node;
    }

    private void publishToolChange(GrpcServiceRecord service) {
        if (changes == null || service == null) return;
        try {
            changes.grpcServiceChanged(service);
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:465", ignored);
            // Never turn a successful catalog mutation/reflection state change into a management-plane failure.
        }
    }

    private static boolean scopeChanged(GrpcServiceRecord before, GrpcServiceRecord after) {
        return before.visibility() != after.visibility()
                || !Objects.equals(before.teamId(), after.teamId())
                || !Objects.equals(before.ownerId(), after.ownerId());
    }

    private void refreshBestEffort(GrpcServiceRecord service) {
        if (reflection != null) reflection.refreshBestEffort(service);
    }

    private static ObjectNode discoveryJson(GrpcServiceRecord service, GrpcDiscoverySnapshot snapshot) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", service.id());
        node.put("name", service.name());
        node.put("reachable", snapshot.reachable());
        node.put("service_count", snapshot.serviceCount());
        node.put("method_count", snapshot.methodCount());
        node.put("last_reflection", snapshot.lastReflection());
        return node;
    }

    private static ObjectNode methodJson(GrpcMethodDefinition method) {
        ObjectNode node = JSON.createObjectNode();
        node.put("service", method.serviceName());
        node.put("method", method.methodName());
        node.put("full_name", method.fullName());
        node.put("input_type", method.inputType());
        node.put("output_type", method.outputType());
        node.put("client_streaming", method.clientStreaming());
        node.put("server_streaming", method.serverStreaming());
        if (method.inputSchema() != null) node.set("input_schema", method.inputSchema());
        if (method.outputSchema() != null) node.set("output_schema", method.outputSchema());
        return node;
    }

    private static JsonNode grpcMetadata(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isObject()) throw new IllegalArgumentException("grpc_metadata must be an object");
        if (value.size() > 64) throw new IllegalArgumentException("grpc_metadata may contain at most 64 entries");
        ObjectNode out = JSON.createObjectNode();
        var fields = value.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!validGrpcMetadataName(key)) {
                throw new IllegalArgumentException(
                        "grpc_metadata keys must be lowercase gRPC metadata names and must not use the grpc- reserved prefix");
            }
            JsonNode rawValue = entry.getValue();
            if (rawValue == null || !rawValue.isTextual())
                throw new IllegalArgumentException("grpc_metadata values must be strings");
            String text = rawValue.asText();
            if (text.length() > 8192) throw new IllegalArgumentException("grpc_metadata value is too long: " + key);
            if (key.endsWith("-bin")) {
                try {
                    Base64.getDecoder().decode(text);
                } catch (IllegalArgumentException e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:528", e);
                    throw new IllegalArgumentException("binary grpc_metadata values must be base64: " + key);
                }
            } else {
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c < 0x20 || c > 0x7e)
                        throw new IllegalArgumentException("ASCII grpc_metadata contains invalid characters: " + key);
                }
            }
            out.put(key, text);
        }
        return out.isEmpty() ? null : out;
    }

    private static JsonNode grpcMetadataForUpdate(ObjectNode body, JsonNode existing) {
        boolean patchRequested = body.has("grpc_metadata_patch") || body.has("grpc_metadata_remove");
        if (!patchRequested) return body.has("grpc_metadata") ? grpcMetadata(body.get("grpc_metadata")) : existing;
        if (body.has("grpc_metadata")) {
            throw new IllegalArgumentException(
                    "grpc_metadata cannot be combined with grpc_metadata_patch or grpc_metadata_remove");
        }

        ObjectNode merged =
                existing != null && existing.isObject() ? ((ObjectNode) existing).deepCopy() : JSON.createObjectNode();
        JsonNode removalNode = body.get("grpc_metadata_remove");
        if (body.has("grpc_metadata_remove") && (removalNode == null || !removalNode.isArray())) {
            throw new IllegalArgumentException("grpc_metadata_remove must be an array");
        }
        List<String> removals = strings(removalNode, "grpc_metadata_remove", 64, 128);
        for (String name : removals) {
            if (!validGrpcMetadataName(name))
                throw new IllegalArgumentException("grpc_metadata_remove contains an invalid metadata name");
            merged.remove(name);
        }

        JsonNode patch = body.get("grpc_metadata_patch");
        if (patch != null) {
            if (!patch.isObject()) throw new IllegalArgumentException("grpc_metadata_patch must be an object");
            JsonNode validated = grpcMetadata(patch);
            if (validated != null) {
                validated
                        .properties()
                        .iterator()
                        .forEachRemaining(entry ->
                                merged.set(entry.getKey(), entry.getValue().deepCopy()));
            }
        }
        if (merged.size() > 64) throw new IllegalArgumentException("grpc_metadata may contain at most 64 entries");
        return merged.isEmpty() ? null : merged;
    }

    private static boolean validGrpcMetadataName(String key) {
        return key != null
                && key.equals(key.toLowerCase(Locale.ROOT))
                && key.length() <= 128
                && key.matches("[0-9a-z_.-]+")
                && !key.startsWith("grpc-");
    }

    private static ObjectNode body(GatewayRequest request) {
        try {
            JsonNode node = JSON.readTree(request.body());
            if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON object body required");
            return (ObjectNode) node;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:595", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java:599", e);
            throw new IllegalArgumentException("Invalid JSON body", e);
        }
    }

    private static String required(ObjectNode body, String name, int maxLength) {
        JsonNode value = body.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new IllegalArgumentException(name + " is required");
        String text = value.asText().trim();
        if (text.length() > maxLength) throw new IllegalArgumentException(name + " is too long");
        return text;
    }

    private static String nullable(ObjectNode body, String name, int maxLength) {
        JsonNode value = body.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(name + " must be a string or null");
        String text = value.asText().trim();
        if (text.isEmpty()) return null;
        if (text.length() > maxLength) throw new IllegalArgumentException(name + " is too long");
        return text;
    }

    private static List<String> strings(JsonNode value, String field, int maxEntries, int maxLength) {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray()) throw new IllegalArgumentException(field + " must be an array");
        if (value.size() > maxEntries)
            throw new IllegalArgumentException(field + " may contain at most " + maxEntries + " entries");
        ArrayList<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank())
                throw new IllegalArgumentException(field + " entries must be non-blank strings");
            String text = item.asText().trim();
            if (text.length() > maxLength) throw new IllegalArgumentException(field + " entry is too long");
            if (!out.contains(text)) out.add(text);
        }
        return List.copyOf(out);
    }

    private static Long boundedLong(JsonNode value, String field, long min, long max, Long fallback) {
        if (value == null || (value.isNull() && fallback != null)) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToLong())
            throw new IllegalArgumentException(field + " must be an integer");
        long result = value.asLong();
        if (result < min || result > max)
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        return result;
    }

    private static boolean bool(ObjectNode body, String field, boolean fallback) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.asBoolean();
    }

    private static boolean boolQuery(GatewayRequest request, String field, boolean fallback) {
        String value = request.queryParam(field);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value);
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(
                status,
                JSON.createObjectNode()
                        .put("detail", message == null ? "gRPC request failed" : message)
                        .toString());
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of("content-type", "application/json; charset=utf-8", "www-authenticate", "Bearer"),
                JSON.createObjectNode()
                        .put("detail", message == null ? "Unauthorized" : message)
                        .toString()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private record Scope(Visibility visibility, String teamId, String ownerId) {}
}
