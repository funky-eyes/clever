package icu.funkye.clever.auth;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** ContextForge-like API token catalog with a hard Management Plane credential gate. */
public final class TokenApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final java.util.regex.Pattern MODEL_ID =
            java.util.regex.Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Set<String> CALLER_UPDATE_FIELDS = Set.of("version", "allowed_model_ids", "suspended");
    private static final ObjectReader INPUT = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    // JWT numeric dates, JSON numbers and browser Date must all represent the exact value.
    private static final long MAX_EXPIRY_EPOCH_SECONDS = 8_640_000_000_000L;
    private final AuthService auth;
    private final ApiTokenStore store;
    private final LocalJwtService jwt;
    private final AuditTrailService audit;

    private final LlmCallerStore modelGrants;

    public TokenApi(AuthService auth, ApiTokenStore store, LocalJwtService jwt) {
        this(auth, store, jwt, null);
    }

    public TokenApi(AuthService auth, ApiTokenStore store, LocalJwtService jwt, AuditTrailService audit) {
        this(auth, store, jwt, audit, null);
    }

    public TokenApi(
            AuthService auth,
            ApiTokenStore store,
            LocalJwtService jwt,
            AuditTrailService audit,
            LlmCallerStore modelGrants) {
        this.modelGrants = modelGrants;
        this.auth = auth;
        this.store = store;
        this.jwt = jwt;
        this.audit = audit;
    }

    public void register(Router router) {
        router.post("/tokens", management("tokens.create", AuditAction.CREATE, "api_token", this::create));
        router.get("/tokens", management("tokens.read", this::list));
        router.get("/tokens/{id}", management("tokens.read", this::get));
        router.patch("/tokens/{id}", management("tokens.create", AuditAction.UPDATE, "api_token", this::updateCaller));
        router.delete("/tokens/{id}", management("tokens.revoke", AuditAction.DELETE, "api_token", this::revoke));
    }

    private GatewayHandler management(String permission, GatewayHandler delegate) {
        return management(permission, null, null, delegate);
    }

    private GatewayHandler management(
            String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationStoreUnavailableException e) {
                return error(503, "Authentication store unavailable").withNoStore();
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/TokenApi.java:61", e);
                return unauthorized(e.getMessage()).withNoStore();
            }
            if (!principal.authenticated())
                return unauthorized("Authentication required").withNoStore();
            GatewayRequest authenticated = request.withPrincipal(principal);
            // Critical token-chaining defense: permissions alone are insufficient.
            if (!principal.managementSession() || principal.workloadIdentity() != null) {
                GatewayResponse denied = error(
                        403, "Token management requires an interactive session; API tokens cannot manage other tokens");
                ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, denied);
                return denied.withNoStore();
            }
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, denied);
                return denied.withNoStore();
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/TokenApi.java:84", e);
                response = error(400, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/TokenApi.java:88", e);
                response = error(500, "Token operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response.withNoStore();
        };
    }

    private GatewayResponse create(GatewayRequest request) throws Exception {
        if (!jwt.configured()) return error(503, "CLEVER_JWT_SECRET is required before API tokens can be issued");
        JsonNode body = input(request);
        JsonNode nameNode = body.get("name");
        if (nameNode == null || !nameNode.isTextual() || nameNode.asText().isBlank()) {
            throw new IllegalArgumentException("name is required and must be a non-empty string");
        }
        String name = nameNode.asText();

        Set<String> permissions = permissions(body);
        Principal caller = request.principal();
        Set<String> teams = teams(body);
        if (!body.has("teams")
                && !body.has("team_id")
                && !caller.adminBypass()
                && caller.teams() != null
                && caller.teams().size() == 1) {
            teams = caller.teams();
        }
        Set<String> delegable = caller.delegablePermissions(teams);
        if (!delegable.contains("*") && !delegable.containsAll(permissions)) {
            return error(403, "API token permissions must be a subset of caller permissions in the delegated scope");
        }
        if (!caller.adminBypass() && teams == null)
            return error(403, "Only an unrestricted admin session may issue an admin-bypass token");
        if (teams != null && caller.teams() != null && !caller.teams().containsAll(teams)) {
            return error(403, "API token team scope must be a subset of caller scope");
        }

        long now = Instant.now().getEpochSecond();
        if (body.has("expires_in_days") && body.has("expires_in_seconds")) {
            throw new IllegalArgumentException("expires_in_days and expires_in_seconds are mutually exclusive");
        }
        String ttlField = body.has("expires_in_seconds") ? "expires_in_seconds" : "expires_in_days";
        JsonNode ttlNode = body.get(ttlField);
        long ttl = ttlNode == null ? 30 : checkedDuration(ttlNode, ttlField);
        long expires;
        try {
            long seconds = ttlField.equals("expires_in_seconds") ? ttl : Math.multiplyExact(ttl, 86_400L);
            expires = Math.addExact(now, seconds);
            if (expires > MAX_EXPIRY_EPOCH_SECONDS) throw new ArithmeticException();
        } catch (ArithmeticException overflow) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/TokenApi.java:140", overflow);
            throw new IllegalArgumentException("Token expiry exceeds the supported time range");
        }
        String jti = UUID.randomUUID().toString();
        boolean admin = caller.adminBypass();
        ApiTokenRecord record =
                new ApiTokenRecord(jti, caller.subject(), name, permissions, teams, admin, now, expires, null);
        Set<String> ids = modelIds(body);
        if (!ids.isEmpty() && teams != null && teams.isEmpty() && !auth.hasUnscopedPermission(request, "llm.manage"))
            return error(403, "Global LLM management permission required for platform model grants");
        String bearer = jwt.issueApiToken(record);
        try {
            if (ids.isEmpty()) store.create(record);
            else if (modelGrants == null) return error(503, "LLM model grants unavailable");
            else modelGrants.issue(record, ids);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/TokenApi.java:151", e);
            if (e.getMessage() != null && e.getMessage().toLowerCase().contains("unique"))
                return error(409, "A token with this name already exists");
            throw e;
        }
        ObjectNode response = JSON.createObjectNode();
        ObjectNode metadata = tokenJson(record);
        if (body.has("allowed_model_ids")) metadata.set("allowed_model_ids", JSON.valueToTree(ids));
        response.set("token", metadata);
        response.put("access_token", bearer);
        return GatewayResponse.json(201, response.toString());
    }

    private static JsonNode input(GatewayRequest request) {
        JsonNode body;
        try {
            body = INPUT.readValue(request.body());
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException("Invalid token request JSON");
        }
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        return body;
    }

    private static Set<String> modelIds(JsonNode body) {
        JsonNode values = body.get("allowed_model_ids");
        if (values == null) return Set.of();
        if (!values.isArray() || values.size() > LlmCallerStore.MAX_GRANTS)
            throw new IllegalArgumentException("allowed_model_ids must be an array of at most 100 model IDs");
        Set<String> ids = new HashSet<>();
        for (JsonNode value : values) {
            if (!value.isTextual() || !MODEL_ID.matcher(value.asText()).matches() || !ids.add(value.asText()))
                throw new IllegalArgumentException("Expected unique canonical model IDs");
        }
        return ids;
    }

    private static long checkedDuration(JsonNode node, String field) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new IllegalArgumentException(field + " must be a positive integer in the supported range");
        }
        long value = node.longValue();
        long minimum = field.equals("expires_in_seconds") ? 60 : 1;
        if (value < minimum) throw new IllegalArgumentException(field + " must be at least " + minimum);
        return value;
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        Principal caller = request.principal();
        ArrayNode values = JSON.createArrayNode();
        var teamFilter = request.queryParams().get("team_id");
        Set<String> teams = null;
        if (teamFilter != null) {
            if (teamFilter.size() != 1 || teamFilter.getFirst().isBlank()) return error(400, "Expected one team_id");
            String team = teamFilter.getFirst();
            if (!PermissionPolicy.can(caller, "tokens.read", Visibility.TEAM, team, null))
                return error(403, "Team token access denied");
            teams = Set.of(team);
        }
        for (ApiTokenRecord record : store.list(caller.subject(), caller.adminBypass())) {
            if (teams == null || teams.equals(record.teams())) values.add(tokenJson(record));
        }
        ObjectNode body = JSON.createObjectNode();
        body.set("tokens", values);
        body.put("total", values.size());
        body.put("limit", values.size());
        body.put("offset", 0);
        return GatewayResponse.json(200, body.toString());
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        ApiTokenRecord record = ownedToken(request);
        if (record == null) return error(404, "Token not found");
        ObjectNode metadata = tokenJson(record);
        if (modelGrants != null) {
            var settings = modelGrants.settings(record.jti());
            metadata.set("allowed_model_ids", JSON.valueToTree(settings.modelIds()));
            if (isLlmCaller(record)) metadata.put("version", settings.version());
            putStatus(metadata, record.expiresAt(), settings.revokedAt() != null, settings.suspended());
            if (settings.revokedAt() != null) metadata.put("revoked_at", settings.revokedAt());
        }
        return GatewayResponse.json(200, metadata.toString());
    }

    private GatewayResponse updateCaller(GatewayRequest request) throws Exception {
        ApiTokenRecord record = ownedToken(request);
        if (record == null || !isLlmCaller(record)) return error(404, "Caller token not found");
        if (modelGrants == null) return error(503, "LLM model grants unavailable");

        JsonNode body = input(request);
        for (String field : body.propertyNames()) {
            if (!CALLER_UPDATE_FIELDS.contains(field))
                throw new IllegalArgumentException("Unknown caller update field");
        }
        JsonNode version = body.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0)
            throw new IllegalArgumentException("version must be a non-negative integer");
        Set<String> ids = body.has("allowed_model_ids") ? modelIds(body) : null;
        JsonNode state = body.get("suspended");
        if (state != null && !state.isBoolean()) throw new IllegalArgumentException("suspended must be a boolean");
        Boolean suspend = state == null ? null : state.booleanValue();
        if (ids == null && suspend == null) throw new IllegalArgumentException("No caller token changes supplied");

        Principal caller = request.principal();
        String team = record.teams().stream().findFirst().orElse(null);
        if (team == null) {
            if (!auth.hasUnscopedPermission(request, "llm.manage"))
                return error(403, "Global LLM management permission required for platform callers");
        } else if (!PermissionPolicy.can(caller, "tokens.create", Visibility.TEAM, team, null)) {
            return error(403, "Team token access denied");
        }
        if (Boolean.TRUE.equals(suspend) && !caller.hasPermission("tokens.revoke", team))
            return error(403, "Permission tokens.revoke required to suspend a caller token");
        if (ids != null || Boolean.FALSE.equals(suspend)) {
            Set<String> delegable = caller.delegablePermissions(record.teams());
            if (!delegable.contains("*") && !delegable.containsAll(record.permissions()))
                return error(
                        403, "API token permissions must be a subset of caller permissions in the delegated scope");
        }

        try {
            modelGrants.update(record, version.longValue(), ids, suspend);
            return GatewayResponse.empty(204);
        } catch (LlmRegistry.Conflict e) {
            return error(409, "Caller token changed, expired or was revoked");
        }
    }

    private ApiTokenRecord ownedToken(GatewayRequest request) throws Exception {
        Principal caller = request.principal();
        ApiTokenRecord record = store.find(request.pathParam("id")).orElse(null);
        if (record == null || (!caller.adminBypass() && !caller.subject().equals(record.subject()))) return null;
        return record;
    }

    private static boolean isLlmCaller(ApiTokenRecord record) {
        return record.teams() != null
                && record.teams().size() <= 1
                && !record.teams().contains(LlmRegistry.PLATFORM)
                && (record.permissions().contains("llm.invoke")
                        || record.permissions().contains("*"));
    }

    private GatewayResponse revoke(GatewayRequest request) throws Exception {
        Principal caller = request.principal();
        boolean changed = store.revoke(
                request.pathParam("id"),
                caller.subject(),
                caller.adminBypass(),
                Instant.now().getEpochSecond());
        return changed ? GatewayResponse.empty(204) : error(404, "Token not found or already revoked");
    }

    private static Set<String> permissions(JsonNode body) {
        JsonNode node = body.path("permissions");
        if (!node.isArray()) node = body.path("scope").path("permissions");
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("permissions or scope.permissions must be a non-empty array");
        Set<String> result = new HashSet<>();
        for (JsonNode value : node) {
            if (!value.isTextual() || value.asText().isBlank())
                throw new IllegalArgumentException("permissions must contain non-empty strings");
            result.add(value.asText());
        }
        return Set.copyOf(result);
    }

    /** Missing team scope means public-only; explicit teams:null requests admin bypass. */
    private static Set<String> teams(JsonNode body) {
        if (body.has("teams")) {
            if (body.get("teams").isNull()) return null;
            if (!body.get("teams").isArray()) throw new IllegalArgumentException("teams must be an array or null");
            Set<String> result = new HashSet<>();
            for (JsonNode value : body.get("teams")) {
                if (!value.isTextual() || value.asText().isBlank()) {
                    throw new IllegalArgumentException("teams must contain non-empty strings");
                }
                result.add(value.asText());
            }
            return Set.copyOf(result);
        }
        if (body.has("team_id") && !body.get("team_id").isNull()) {
            JsonNode value = body.get("team_id");
            if (!value.isTextual() || value.asText().isBlank())
                throw new IllegalArgumentException("team_id must be a non-empty string");
            return Set.of(value.asText());
        }
        return Set.of();
    }

    private static ObjectNode tokenJson(ApiTokenRecord record) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", record.jti());
        node.put("name", record.name());
        node.put("subject", record.subject());
        node.set("permissions", JSON.valueToTree(record.permissions()));
        if (record.teams() == null) node.putNull("teams");
        else node.set("teams", JSON.valueToTree(record.teams()));
        node.put("is_admin", record.admin());
        node.put("created_at", record.issuedAt());
        node.put("expires_at", record.expiresAt());
        putStatus(node, record.expiresAt(), record.revoked(), record.suspended());
        if (record.revokedAt() != null) node.put("revoked_at", record.revokedAt());
        return node;
    }

    private static void putStatus(ObjectNode node, long expiresAt, boolean revoked, boolean suspended) {
        node.put(
                "is_active", !revoked && !suspended && expiresAt > Instant.now().getEpochSecond());
        node.put("is_revoked", revoked);
        node.put("suspended", suspended);
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever\""),
                errorJson(message));
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status, new String(errorJson(message), java.nio.charset.StandardCharsets.UTF_8));
    }

    private static byte[] errorJson(String message) {
        ObjectNode node = JSON.createObjectNode().put("detail", message);
        return node.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
