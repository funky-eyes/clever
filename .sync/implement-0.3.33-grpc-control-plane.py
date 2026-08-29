from pathlib import Path


def write(path: str, content: str) -> None:
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding="utf-8")


def replace(path: str, old: str, new: str) -> None:
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    if old not in text:
        raise SystemExit(f"anchor not found in {path}: {old[:120]!r}")
    p.write_text(text.replace(old, new, 1), encoding="utf-8")


write("core/src/main/java/icu/funkye/clever/grpc/GrpcServiceRecord.java", r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;
import java.util.List;

/** Durable first-class registration for a gRPC upstream. Sensitive metadata is plaintext only in memory. */
public record GrpcServiceRecord(
        String id,
        String name,
        String target,
        String description,
        boolean reflectionEnabled,
        boolean tlsEnabled,
        String tlsCertPath,
        String tlsKeyPath,
        JsonNode grpcMetadata,
        List<String> tags,
        Long timeoutMs,
        Long maxMessageBytes,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
    public GrpcServiceRecord {
        tags = List.copyOf(tags == null ? List.of() : tags);
        grpcMetadata = grpcMetadata == null ? null : grpcMetadata.deepCopy();
    }

    public boolean metadataConfigured() {
        return grpcMetadata != null && !grpcMetadata.isNull() && !grpcMetadata.isEmpty();
    }
}
''')

write("core/src/main/java/icu/funkye/clever/grpc/GrpcServiceStore.java", r'''package icu.funkye.clever.grpc;

import java.util.List;
import java.util.Optional;

/** Durable storage boundary for gRPC registrations, independent from the concrete JDBC implementation. */
public interface GrpcServiceStore {
    List<GrpcServiceRecord> list(boolean includeInactive) throws Exception;
    Optional<GrpcServiceRecord> get(String id) throws Exception;
    Optional<GrpcServiceRecord> findByName(String name) throws Exception;
    GrpcServiceRecord create(GrpcServiceRecord service) throws Exception;
    GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) throws Exception;
    boolean delete(String id) throws Exception;
}
''')

write("core/src/main/java/icu/funkye/clever/grpc/GrpcTarget.java", r'''package icu.funkye.clever.grpc;

import java.util.Locale;

/** Strict parser for ContextForge-compatible gRPC host:port targets. */
public record GrpcTarget(String host, int port) {
    private static final int MAX_TARGET_LENGTH = 2048;

    public GrpcTarget {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("gRPC target host is required");
        if (port < 1 || port > 65535) throw new IllegalArgumentException("gRPC target port must be between 1 and 65535");
        host = canonicalHost(host);
    }

    public static GrpcTarget parse(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("target is required");
        String value = raw.trim();
        if (value.length() > MAX_TARGET_LENGTH) throw new IllegalArgumentException("target is too long");
        if (value.contains("://") || containsForbidden(value)) {
            throw new IllegalArgumentException("gRPC target must be host:port without scheme, path, credentials, query, or fragment");
        }

        String host;
        String portText;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close <= 1 || close + 2 > value.length() || close + 1 >= value.length()
                    || value.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("IPv6 gRPC targets must use [host]:port");
            }
            host = value.substring(1, close);
            portText = value.substring(close + 2);
            if (portText.isEmpty()) throw new IllegalArgumentException("gRPC target port is required");
        } else {
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || colon == value.length() - 1) {
                throw new IllegalArgumentException("gRPC target must be host:port");
            }
            host = value.substring(0, colon);
            if (host.indexOf(':') >= 0) throw new IllegalArgumentException("IPv6 gRPC targets must use [host]:port");
            portText = value.substring(colon + 1);
        }
        if (!portText.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException("gRPC target port must be numeric");
        }
        final int port;
        try { port = Integer.parseInt(portText); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("gRPC target port is invalid", e); }
        return new GrpcTarget(host, port);
    }

    public String authority() {
        return host.indexOf(':') >= 0 ? "[" + host + "]:" + port : host + ":" + port;
    }

    private static boolean containsForbidden(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') return true;
        }
        return false;
    }

    private static String canonicalHost(String raw) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        while (value.endsWith(".") && value.length() > 1) value = value.substring(0, value.length() - 1);
        if (value.isBlank() || containsForbidden(value) || value.indexOf('[') >= 0 || value.indexOf(']') >= 0) {
            throw new IllegalArgumentException("gRPC target host is invalid");
        }
        return value;
    }
}
''')

write("core/src/main/java/icu/funkye/clever/grpc/GrpcManagementApi.java", r'''package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_TIMEOUT_MS = 30_000L;
    private static final long DEFAULT_MAX_MESSAGE_BYTES = 4L * 1024 * 1024;
    private static final long MAX_TIMEOUT_MS = 5L * 60 * 1000;
    private static final long MAX_MESSAGE_BYTES = 64L * 1024 * 1024;
    private final GrpcServiceStore store;
    private final AuthService auth;
    private final IdentityStore identities;
    private final UpstreamTargetPolicy targetPolicy;
    private final AuditTrailService audit;

    public GrpcManagementApi(GrpcServiceStore store, AuthService auth, IdentityStore identities,
                             UpstreamTargetPolicy targetPolicy, AuditTrailService audit) {
        this.store = Objects.requireNonNull(store, "store");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.targetPolicy = Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/grpc", secure("grpc.read", this::list));
        router.post("/grpc", secure("grpc.create", AuditAction.CREATE, "grpc_service", this::create));
        router.get("/grpc/{id}", secure("grpc.read", this::get));
        router.put("/grpc/{id}", secure("grpc.update", AuditAction.UPDATE, "grpc_service", this::update));
        router.delete("/grpc/{id}", secure("grpc.delete", AuditAction.DELETE, "grpc_service", this::delete));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(String permission, AuditAction action, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try { principal = auth.authenticate(request); }
            catch (AuthenticationException e) { return unauthorized(e.getMessage()); }
            if (!principal.authenticated()) return unauthorized("Authentication required");
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, denied);
                return denied;
            }
            GatewayResponse response;
            try { response = delegate.handle(authenticated); }
            catch (IllegalArgumentException e) { response = error(400, e.getMessage()); }
            catch (IllegalStateException e) { response = error(409, e.getMessage()); }
            catch (SecurityException e) { response = error(403, e.getMessage()); }
            catch (Exception e) { response = error(500, "gRPC management operation failed"); }
            ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, response);
            return response;
        };
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        boolean includeInactive = boolQuery(request, "include_inactive", false);
        String team = blank(request.queryParam("team_id"));
        Visibility visibility = request.queryParam("visibility") == null ? null : Visibility.parse(request.queryParam("visibility"));
        ArrayNode values = JSON.createArrayNode();
        for (GrpcServiceRecord service : store.list(includeInactive)) {
            if (team != null && !Objects.equals(team, service.teamId())) continue;
            if (visibility != null && visibility != service.visibility()) continue;
            if (PermissionPolicy.can(request.principal(), "grpc.read", service.visibility(), service.teamId(), service.ownerId())) {
                values.add(json(service));
            }
        }
        return GatewayResponse.json(200, values.toString());
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        GrpcServiceRecord service = findByIdOrName(request.pathParam("id"));
        if (service == null || !PermissionPolicy.can(request.principal(), "grpc.read", service.visibility(), service.teamId(), service.ownerId())) {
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
        GrpcServiceRecord created = store.create(new GrpcServiceRecord(
                UUID.randomUUID().toString(), name, target.authority(), nullable(body, "description", 4096),
                bool(body, "reflection_enabled", true), bool(body, "tls_enabled", false),
                nullable(body, "tls_cert_path", 2048), nullable(body, "tls_key_path", 2048),
                grpcMetadata(body.get("grpc_metadata")), strings(body.get("tags"), "tags", 64, 128),
                boundedLong(body.get("timeout_ms"), "timeout_ms", 1, MAX_TIMEOUT_MS, DEFAULT_TIMEOUT_MS),
                boundedLong(body.get("max_message_bytes"), "max_message_bytes", 1, MAX_MESSAGE_BYTES, DEFAULT_MAX_MESSAGE_BYTES),
                bool(body, "enabled", bool(body, "is_active", true)), scope.visibility(), scope.teamId(), scope.ownerId(),
                now, now, 0L));
        return GatewayResponse.json(201, json(created).toString());
    }

    private GatewayResponse update(GatewayRequest request) throws Exception {
        GrpcServiceRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null || !PermissionPolicy.can(request.principal(), "grpc.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(404, "gRPC service not found");
        }
        ObjectNode body = body(request);
        if (body.has("version") && body.path("version").asLong(-1) != existing.version()) {
            return error(409, "gRPC service version conflict");
        }
        Scope scope = scope(request.principal(), body, existing.visibility(), existing.teamId(), existing.ownerId(), "grpc.update");
        String name = body.has("name") ? required(body, "name", 512) : existing.name();
        Optional<GrpcServiceRecord> collision = store.findByName(name);
        if (collision.isPresent() && !collision.get().id().equals(existing.id())) {
            return error(409, "gRPC service name already exists: " + name);
        }
        String targetValue = body.has("target") ? required(body, "target", 2048) : existing.target();
        GrpcTarget target = validateTarget(targetValue);
        GrpcServiceRecord updated = store.update(new GrpcServiceRecord(
                existing.id(), name, target.authority(),
                body.has("description") ? nullable(body, "description", 4096) : existing.description(),
                bool(body, "reflection_enabled", existing.reflectionEnabled()),
                bool(body, "tls_enabled", existing.tlsEnabled()),
                body.has("tls_cert_path") ? nullable(body, "tls_cert_path", 2048) : existing.tlsCertPath(),
                body.has("tls_key_path") ? nullable(body, "tls_key_path", 2048) : existing.tlsKeyPath(),
                body.has("grpc_metadata") ? grpcMetadata(body.get("grpc_metadata")) : existing.grpcMetadata(),
                body.has("tags") ? strings(body.get("tags"), "tags", 64, 128) : existing.tags(),
                body.has("timeout_ms") ? boundedLong(body.get("timeout_ms"), "timeout_ms", 1, MAX_TIMEOUT_MS, null) : existing.timeoutMs(),
                body.has("max_message_bytes") ? boundedLong(body.get("max_message_bytes"), "max_message_bytes", 1, MAX_MESSAGE_BYTES, null) : existing.maxMessageBytes(),
                bool(body, "enabled", existing.enabled()), scope.visibility(), scope.teamId(), scope.ownerId(),
                existing.createdAt(), System.currentTimeMillis(), existing.version()), existing.version());
        return GatewayResponse.json(200, json(updated).toString());
    }

    private GatewayResponse delete(GatewayRequest request) throws Exception {
        GrpcServiceRecord existing = findByIdOrName(request.pathParam("id"));
        if (existing == null || !PermissionPolicy.can(request.principal(), "grpc.delete", existing.visibility(), existing.teamId(), existing.ownerId())) {
            return error(404, "gRPC service not found");
        }
        if (!store.delete(existing.id())) return error(404, "gRPC service not found");
        return GatewayResponse.json(200, JSON.createObjectNode().put("message", "gRPC service deleted successfully").toString());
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

    private Scope scope(Principal principal, ObjectNode body, Visibility current, String currentTeam, String currentOwner,
                        String permission) throws Exception {
        Visibility visibility = body.has("visibility") ? Visibility.parse(body.path("visibility").asText())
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
            return identities.findUserByLogin(value).orElseThrow(() -> new IllegalArgumentException("Unknown owner_email")).id();
        }
        return fallback;
    }

    private ObjectNode json(GrpcServiceRecord service) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", service.id());
        node.put("name", service.name());
        node.put("target", service.target());
        if (service.description() == null) node.putNull("description"); else node.put("description", service.description());
        node.put("reflection_enabled", service.reflectionEnabled());
        node.put("tls_enabled", service.tlsEnabled());
        if (service.tlsCertPath() == null) node.putNull("tls_cert_path"); else node.put("tls_cert_path", service.tlsCertPath());
        if (service.tlsKeyPath() == null) node.putNull("tls_key_path"); else node.put("tls_key_path", service.tlsKeyPath());
        node.put("grpc_metadata_configured", service.metadataConfigured());
        node.set("tags", JSON.valueToTree(service.tags()));
        node.put("timeout_ms", service.timeoutMs());
        node.put("max_message_bytes", service.maxMessageBytes());
        node.put("enabled", service.enabled());
        node.put("is_active", service.enabled());
        node.put("visibility", service.visibility().wireValue());
        if (service.teamId() == null) node.putNull("team_id"); else node.put("team_id", service.teamId());
        if (service.ownerId() == null) {
            node.putNull("owner_id"); node.putNull("owner_email");
        } else {
            node.put("owner_id", service.ownerId());
            Optional<UserRecord> owner = identities.findUserById(service.ownerId());
            if (owner.isPresent() && owner.get().email() != null) node.put("owner_email", owner.get().email());
            else node.putNull("owner_email");
        }
        node.put("created_at", service.createdAt());
        node.put("updated_at", service.updatedAt());
        node.put("version", service.version());
        return node;
    }

    private static JsonNode grpcMetadata(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isObject()) throw new IllegalArgumentException("grpc_metadata must be an object");
        if (value.size() > 64) throw new IllegalArgumentException("grpc_metadata may contain at most 64 entries");
        ObjectNode out = JSON.createObjectNode();
        var fields = value.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!key.equals(key.toLowerCase(Locale.ROOT)) || key.length() > 128
                    || !key.matches("[0-9a-z_.-]+") || key.startsWith("grpc-")) {
                throw new IllegalArgumentException("grpc_metadata keys must be lowercase gRPC metadata names and must not use the grpc- reserved prefix");
            }
            JsonNode rawValue = entry.getValue();
            if (rawValue == null || !rawValue.isTextual()) throw new IllegalArgumentException("grpc_metadata values must be strings");
            String text = rawValue.asText();
            if (text.length() > 8192) throw new IllegalArgumentException("grpc_metadata value is too long: " + key);
            if (key.endsWith("-bin")) {
                try { Base64.getDecoder().decode(text); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("binary grpc_metadata values must be base64: " + key); }
            }
            out.put(key, text);
        }
        return out.isEmpty() ? null : out;
    }

    private static ObjectNode body(GatewayRequest request) {
        try {
            JsonNode node = JSON.readTree(request.body());
            if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON object body required");
            return (ObjectNode) node;
        } catch (IllegalArgumentException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException("Invalid JSON body", e); }
    }

    private static String required(ObjectNode body, String name, int maxLength) {
        JsonNode value = body.get(name);
        if (value == null || !value.isTextual() || value.asText().isBlank()) throw new IllegalArgumentException(name + " is required");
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
        if (value.size() > maxEntries) throw new IllegalArgumentException(field + " may contain at most " + maxEntries + " entries");
        ArrayList<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) throw new IllegalArgumentException(field + " entries must be non-blank strings");
            String text = item.asText().trim();
            if (text.length() > maxLength) throw new IllegalArgumentException(field + " entry is too long");
            if (!out.contains(text)) out.add(text);
        }
        return List.copyOf(out);
    }

    private static Long boundedLong(JsonNode value, String field, long min, long max, Long fallback) {
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToLong()) throw new IllegalArgumentException(field + " must be an integer");
        long result = value.asLong();
        if (result < min || result > max) throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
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

    private static String blank(String value) { return value == null || value.isBlank() ? null : value.trim(); }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status, JSON.createObjectNode().put("detail", message == null ? "gRPC request failed" : message).toString());
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(401, Map.of("content-type", "application/json; charset=utf-8", "www-authenticate", "Bearer"),
                JSON.createObjectNode().put("detail", message == null ? "Unauthorized" : message).toString()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private record Scope(Visibility visibility, String teamId, String ownerId) {}
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/GrpcJdbcModule.java", r'''package icu.funkye.clever.persistence;

import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Portable JDBC extension module for gRPC service registrations. */
public final class GrpcJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "grpc"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(GrpcServiceStore.class, new JdbcGrpcServiceStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "gRPC service registrations", GrpcJdbcModule::createTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_grpc_service (
                      id VARCHAR(36) PRIMARY KEY,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      target VARCHAR(2048) NOT NULL,
                      description TEXT,
                      reflection_enabled BOOLEAN NOT NULL,
                      tls_enabled BOOLEAN NOT NULL,
                      tls_cert_path VARCHAR(2048),
                      tls_key_path VARCHAR(2048),
                      grpc_metadata_enc TEXT,
                      tags_json TEXT NOT NULL,
                      timeout_ms BIGINT NOT NULL,
                      max_message_bytes BIGINT NOT NULL,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcGrpcServiceStore.java", r'''package icu.funkye.clever.persistence.jdbc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** MySQL/PostgreSQL/H2-portable gRPC registry; authentication metadata is encrypted at rest. */
public final class JdbcGrpcServiceStore implements GrpcServiceStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private final DataSource dataSource;
    private final SecretCipher cipher;

    public JdbcGrpcServiceStore(DataSource dataSource, SecretCipher cipher) {
        this.dataSource = dataSource;
        this.cipher = cipher;
    }

    @Override
    public List<GrpcServiceRecord> list(boolean includeInactive) throws Exception {
        String sql = "SELECT * FROM clever_grpc_service" + (includeInactive ? "" : " WHERE enabled=TRUE") + " ORDER BY name,id";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            ArrayList<GrpcServiceRecord> out = new ArrayList<>();
            while (rs.next()) out.add(read(rs));
            return List.copyOf(out);
        }
    }

    @Override public Optional<GrpcServiceRecord> get(String id) throws Exception {
        return one("SELECT * FROM clever_grpc_service WHERE id=?", id, null);
    }

    @Override public Optional<GrpcServiceRecord> findByName(String name) throws Exception {
        return one("SELECT * FROM clever_grpc_service WHERE name_hash=?", StableKeyHash.sha256(name), name);
    }

    @Override
    public GrpcServiceRecord create(GrpcServiceRecord service) throws Exception {
        String sql = """
                INSERT INTO clever_grpc_service
                (id,name,name_hash,target,description,reflection_enabled,tls_enabled,tls_cert_path,tls_key_path,
                 grpc_metadata_enc,tags_json,timeout_ms,max_message_bytes,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, service.id());
            int i = bindMutable(ps, service, 2);
            ps.setLong(i++, service.createdAt());
            ps.setLong(i++, service.updatedAt());
            ps.setLong(i, service.version());
            ps.executeUpdate();
        }
        return get(service.id()).orElseThrow();
    }

    @Override
    public GrpcServiceRecord update(GrpcServiceRecord service, long expectedVersion) throws Exception {
        String sql = """
                UPDATE clever_grpc_service SET name=?,name_hash=?,target=?,description=?,reflection_enabled=?,tls_enabled=?,
                tls_cert_path=?,tls_key_path=?,grpc_metadata_enc=?,tags_json=?,timeout_ms=?,max_message_bytes=?,enabled=?,
                visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?
                """;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            int i = bindMutable(ps, service, 1);
            ps.setLong(i++, service.updatedAt());
            ps.setString(i++, service.id());
            ps.setLong(i, expectedVersion);
            if (ps.executeUpdate() != 1) throw new IllegalStateException(
                    "gRPC service version conflict or missing entity: id=" + service.id() + ", expectedVersion=" + expectedVersion);
        }
        return get(service.id()).orElseThrow();
    }

    @Override public boolean delete(String id) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement("DELETE FROM clever_grpc_service WHERE id=?")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        }
    }

    private Optional<GrpcServiceRecord> one(String sql, String value, String exactName) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                GrpcServiceRecord record = read(rs);
                return exactName == null || exactName.equals(record.name()) ? Optional.of(record) : Optional.empty();
            }
        }
    }

    private int bindMutable(PreparedStatement ps, GrpcServiceRecord service, int i) throws Exception {
        ps.setString(i++, service.name());
        ps.setString(i++, StableKeyHash.sha256(service.name()));
        ps.setString(i++, service.target());
        ps.setString(i++, service.description());
        ps.setBoolean(i++, service.reflectionEnabled());
        ps.setBoolean(i++, service.tlsEnabled());
        ps.setString(i++, service.tlsCertPath());
        ps.setString(i++, service.tlsKeyPath());
        ps.setString(i++, encryptJson(service.grpcMetadata()));
        ps.setString(i++, JSON.writeValueAsString(service.tags()));
        ps.setLong(i++, service.timeoutMs());
        ps.setLong(i++, service.maxMessageBytes());
        ps.setBoolean(i++, service.enabled());
        ps.setString(i++, service.visibility().wireValue());
        ps.setString(i++, service.teamId());
        ps.setString(i++, service.ownerId());
        return i;
    }

    private GrpcServiceRecord read(ResultSet rs) throws Exception {
        return new GrpcServiceRecord(
                rs.getString("id"), rs.getString("name"), rs.getString("target"), rs.getString("description"),
                rs.getBoolean("reflection_enabled"), rs.getBoolean("tls_enabled"), rs.getString("tls_cert_path"),
                rs.getString("tls_key_path"), decryptJson(rs.getString("grpc_metadata_enc")),
                JSON.readValue(rs.getString("tags_json"), STRING_LIST), rs.getLong("timeout_ms"),
                rs.getLong("max_message_bytes"), rs.getBoolean("enabled"), Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"), rs.getString("owner_id"), rs.getLong("created_at"), rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private String encryptJson(JsonNode value) throws Exception {
        return value == null || value.isNull() || value.isEmpty() ? null : cipher.encrypt(JSON.writeValueAsString(value));
    }

    private JsonNode decryptJson(String value) throws Exception {
        return value == null || value.isBlank() ? null : JSON.readTree(cipher.decrypt(value));
    }
}
''')

write("core/src/test/java/icu/funkye/clever/grpc/GrpcTargetTest.java", r'''package icu.funkye.clever.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class GrpcTargetTest {
    @Test
    void parsesAndCanonicalizesDnsAndIpv6Targets() {
        assertThat(GrpcTarget.parse("Payments.Example.COM.:443").authority()).isEqualTo("payments.example.com:443");
        assertThat(GrpcTarget.parse("[2001:db8::1]:50051").authority()).isEqualTo("[2001:db8::1]:50051");
    }

    @Test
    void rejectsUrlsCredentialsPathsAndAmbiguousIpv6() {
        assertThatThrownBy(() -> GrpcTarget.parse("https://example.com:443")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("user@example.com:443")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:443/path")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("2001:db8::1:50051")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingOrOutOfRangePorts() {
        assertThatThrownBy(() -> GrpcTarget.parse("example.com")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GrpcTarget.parse("example.com:65536")).isInstanceOf(IllegalArgumentException.class);
    }
}
''')

write("core/src/test/java/icu/funkye/clever/persistence/JdbcGrpcServiceStoreTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcGrpcServiceStoreTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void grpcModuleIsMysqlPortableEncryptsMetadataAndUsesOptimisticLocking() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:grpc_store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new GrpcJdbcModule())).migrate();
        SecretCipher cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcGrpcServiceStore store = new JdbcGrpcServiceStore(ds, cipher);
        var metadata = JSON.createObjectNode().put("authorization", "Bearer grpc-secret").put("x-tenant", "tenant-a");
        GrpcServiceRecord service = new GrpcServiceRecord(
                "grpc-1", "Payments", "payments.example.com:443", "payments", true, true,
                "/etc/certs/client.pem", "/etc/certs/client.key", metadata, List.of("payments", "prod"),
                30_000L, 4L * 1024 * 1024, true, Visibility.PRIVATE, null, "u1", 10L, 10L, 0L);

        GrpcServiceRecord created = store.create(service);
        assertThat(created.grpcMetadata().path("authorization").asText()).isEqualTo("Bearer grpc-secret");
        assertThat(store.findByName("Payments")).get().extracting(GrpcServiceRecord::id).isEqualTo("grpc-1");
        assertThat(store.findByName("payments")).isEmpty();
        assertThat(store.list(false)).hasSize(1);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT grpc_metadata_enc FROM clever_grpc_service WHERE id='grpc-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("v1:").doesNotContain("grpc-secret").doesNotContain("tenant-a");
        }
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='grpc' AND version=1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        GrpcServiceRecord disabled = new GrpcServiceRecord(
                created.id(), created.name(), created.target(), "changed", created.reflectionEnabled(), created.tlsEnabled(),
                created.tlsCertPath(), created.tlsKeyPath(), created.grpcMetadata(), created.tags(), created.timeoutMs(),
                created.maxMessageBytes(), false, created.visibility(), created.teamId(), created.ownerId(), created.createdAt(),
                11L, created.version());
        GrpcServiceRecord updated = store.update(disabled, 0L);
        assertThat(updated.version()).isEqualTo(1L);
        assertThat(store.list(false)).isEmpty();
        assertThat(store.list(true)).hasSize(1);
        assertThatThrownBy(() -> store.update(disabled, 0L)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");
        assertThat(store.delete("grpc-1")).isTrue();
        assertThat(store.get("grpc-1")).isEmpty();
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
''')

replace(
    "core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java",
    '''    public UpstreamTargetPolicy(Set<String> allowedPrivateHosts, boolean allowPrivateNetworks) {\n        this.allowedPrivateHosts = Set.copyOf(allowedPrivateHosts == null ? Set.of() : allowedPrivateHosts).stream()\n                .map(UpstreamTargetPolicy::canonicalHostPattern)\n                .collect(java.util.stream.Collectors.toUnmodifiableSet());\n        this.allowPrivateNetworks = allowPrivateNetworks;\n    }\n\n    public URI validate(String value) {''',
    '''    public UpstreamTargetPolicy(Set<String> allowedPrivateHosts, boolean allowPrivateNetworks) {\n        this.allowedPrivateHosts = Set.copyOf(allowedPrivateHosts == null ? Set.of() : allowedPrivateHosts).stream()\n                .map(UpstreamTargetPolicy::canonicalHostPattern)\n                .collect(java.util.stream.Collectors.toUnmodifiableSet());\n        this.allowPrivateNetworks = allowPrivateNetworks;\n    }\n\n    /** Applies the same SSRF policy to non-HTTP upstreams addressed as host + port, such as gRPC. */\n    public void validateHostPort(String host, int port) {\n        if (host == null || host.isBlank()) throw new IllegalArgumentException("Upstream host is required");\n        if (port < 1 || port > 65535) throw new IllegalArgumentException("Upstream port must be between 1 and 65535");\n        String value = host.trim();\n        if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {\n            value = value.substring(1, value.length() - 1);\n        }\n        for (int i = 0; i < value.length(); i++) {\n            char c = value.charAt(i);\n            if (Character.isWhitespace(c) || c == '/' || c == '\\\\' || c == '@' || c == '?' || c == '#') {\n                throw new IllegalArgumentException("Upstream host is invalid");\n            }\n        }\n        String authority = value.indexOf(':') >= 0 ? "[" + value + "]:" + port : value + ":" + port;\n        validate("http://" + authority);\n    }\n\n    public URI validate(String value) {''')

replace(
    "core/src/test/java/icu/funkye/clever/upstream/UpstreamTargetPolicyTest.java",
    '''    @Test\n    void rejectsCredentialBearingAndFragmentUrls() {''',
    '''    @Test\n    void hostPortValidationReusesPrivateNetworkPolicyForGrpcTargets() {\n        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("10.0.0.1", "localhost"), false);\n        policy.validateHostPort("10.0.0.1", 50051);\n        policy.validateHostPort("localhost", 50051);\n        assertThatThrownBy(() -> policy.validateHostPort("10.0.0.2", 50051)).isInstanceOf(IllegalArgumentException.class);\n        assertThatThrownBy(() -> policy.validateHostPort("0.0.0.0", 50051)).isInstanceOf(IllegalArgumentException.class);\n        assertThatThrownBy(() -> policy.validateHostPort("example.com/path", 50051)).isInstanceOf(IllegalArgumentException.class);\n        assertThatThrownBy(() -> policy.validateHostPort("example.com", 0)).isInstanceOf(IllegalArgumentException.class);\n    }\n\n    @Test\n    void rejectsCredentialBearingAndFragmentUrls() {''')

replace(
    "core/src/main/java/icu/funkye/clever/auth/RoleCatalog.java",
    '''            "a2a.read", "a2a.create", "a2a.update", "a2a.delete", "a2a.invoke",\n            "llm.read", "llm.invoke",''',
    '''            "a2a.read", "a2a.create", "a2a.update", "a2a.delete", "a2a.invoke",\n            "grpc.read", "grpc.create", "grpc.update", "grpc.delete", "grpc.invoke",\n            "llm.read", "llm.invoke",''')
replace(
    "core/src/main/java/icu/funkye/clever/auth/RoleCatalog.java",
    '''            "a2a.read", "a2a.create", "a2a.update", "a2a.delete", "a2a.invoke",\n            "llm.read", "llm.invoke",''',
    '''            "a2a.read", "a2a.create", "a2a.update", "a2a.delete", "a2a.invoke",\n            "grpc.read", "grpc.create", "grpc.update", "grpc.delete", "grpc.invoke",\n            "llm.read", "llm.invoke",''')
replace(
    "core/src/main/java/icu/funkye/clever/auth/RoleCatalog.java",
    '''            "a2a.read", "llm.read", "tokens.create", "tokens.read", "tokens.update", "tokens.revoke");''',
    '''            "a2a.read", "grpc.read", "llm.read", "tokens.create", "tokens.read", "tokens.update", "tokens.revoke");''')
replace(
    "core/src/main/java/icu/funkye/clever/auth/RoleCatalog.java",
    '''            "a2a.read", "llm.read", "tokens.create", "tokens.read", "tokens.update", "tokens.revoke");''',
    '''            "a2a.read", "grpc.read", "llm.read", "tokens.create", "tokens.read", "tokens.update", "tokens.revoke");''')

replace(
    "core/src/test/java/icu/funkye/clever/auth/RoleCatalogTest.java",
    '''        assertThat(RoleCatalog.require("developer").permissions()).doesNotContain("teams.manage_members");''',
    '''        assertThat(RoleCatalog.require("developer").permissions()).doesNotContain("teams.manage_members");\n        assertThat(RoleCatalog.require("team_admin").permissions()).contains("grpc.read", "grpc.create", "grpc.update", "grpc.delete", "grpc.invoke");\n        assertThat(RoleCatalog.require("developer").permissions()).contains("grpc.read", "grpc.invoke");\n        assertThat(RoleCatalog.require("viewer").permissions()).contains("grpc.read").doesNotContain("grpc.invoke");\n        assertThat(RoleCatalog.require("platform_viewer").permissions()).contains("grpc.read").doesNotContain("grpc.invoke");''')

replace(
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcStoreModule",
    "icu.funkye.clever.persistence.A2AJdbcModule\n",
    "icu.funkye.clever.persistence.A2AJdbcModule\nicu.funkye.clever.persistence.GrpcJdbcModule\n")
replace(
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcMigrationModule",
    "icu.funkye.clever.persistence.A2AJdbcModule\n",
    "icu.funkye.clever.persistence.A2AJdbcModule\nicu.funkye.clever.persistence.GrpcJdbcModule\n")

replace(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''import icu.funkye.clever.configuration.ImportStatusStore;\nimport icu.funkye.clever.localcatalog.LocalCatalogStore;''',
    '''import icu.funkye.clever.configuration.ImportStatusStore;\nimport icu.funkye.clever.grpc.GrpcManagementApi;\nimport icu.funkye.clever.grpc.GrpcServiceStore;\nimport icu.funkye.clever.localcatalog.LocalCatalogStore;''')
replace(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        A2AAgentStore a2aAgents = stores.find(A2AAgentStore.class).orElse(null);\n        ServerRegistryService serverRegistry = new ServerRegistryService(serverStore, store, localCatalog, a2aAgents);''',
    '''        A2AAgentStore a2aAgents = stores.find(A2AAgentStore.class).orElse(null);\n        GrpcServiceStore grpcServices = stores.find(GrpcServiceStore.class).orElse(null);\n        ServerRegistryService serverRegistry = new ServerRegistryService(serverStore, store, localCatalog, a2aAgents);''')
replace(
    "core/src/main/java/icu/funkye/clever/CleverApplication.java",
    '''        if (a2aAgents != null) {\n            UpstreamTargetPolicy a2aTargets = new UpstreamTargetPolicy(\n                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());\n            new A2AManagementApi(a2aAgents, serverStore, auth, identities, a2aExecutor, a2aTargets, registryChanges, audit).register(router);\n        }\n        new ServerManagementApi''',
    '''        if (a2aAgents != null) {\n            UpstreamTargetPolicy a2aTargets = new UpstreamTargetPolicy(\n                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());\n            new A2AManagementApi(a2aAgents, serverStore, auth, identities, a2aExecutor, a2aTargets, registryChanges, audit).register(router);\n        }\n        if (grpcServices != null) {\n            UpstreamTargetPolicy grpcTargets = new UpstreamTargetPolicy(\n                    config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks());\n            new GrpcManagementApi(grpcServices, auth, identities, grpcTargets, audit).register(router);\n        }\n        new ServerManagementApi''')
