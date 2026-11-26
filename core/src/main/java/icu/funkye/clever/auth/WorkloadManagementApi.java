package icu.funkye.clever.auth;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.configuration.WorkloadConfigurationService;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** JSON management API for workload/agent identities and revocable bearer credentials. */
public final class WorkloadManagementApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long DEFAULT_CREDENTIAL_TTL_SECONDS =
            Duration.ofDays(30).toSeconds();
    private static final long MAX_CREDENTIAL_TTL_SECONDS = Duration.ofDays(3650).toSeconds();
    private final AuthService auth;
    private final WorkloadStore workloads;
    private final WorkloadCredentialService credentials;
    private final WorkloadConfigurationService configuration;
    private final AuditTrailService audit;

    public WorkloadManagementApi(
            AuthService auth, WorkloadStore workloads, WorkloadCredentialService credentials, AuditTrailService audit) {
        this.auth = java.util.Objects.requireNonNull(auth, "auth");
        this.workloads = java.util.Objects.requireNonNull(workloads, "workloads");
        this.credentials = java.util.Objects.requireNonNull(credentials, "credentials");
        this.configuration = new WorkloadConfigurationService(workloads);
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/workloads", secure("workloads.read", null, null, this::list));
        router.post("/workloads", secure("workloads.create", AuditAction.CREATE, "workload", this::create));
        router.get(
                "/workloads/configuration/export",
                secure("workloads.read", AuditAction.EXPORT, "workload_configuration", this::exportConfiguration));
        router.post(
                "/workloads/configuration/import",
                secure("workloads.create", AuditAction.IMPORT, "workload_configuration", this::importConfiguration));
        router.get("/workloads/{id}", secure("workloads.read", null, null, this::get));
        router.put("/workloads/{id}", secure("workloads.update", AuditAction.UPDATE, "workload", this::update));
        router.delete("/workloads/{id}", secure("workloads.delete", AuditAction.DELETE, "workload", this::delete));
        router.get(
                "/workloads/{id}/credentials", secure("workloads.credentials.read", null, null, this::listCredentials));
        router.post(
                "/workloads/{id}/credentials",
                secure(
                        "workloads.credentials.create",
                        AuditAction.CREATE,
                        "workload_credential",
                        this::issueCredential));
        router.post(
                "/workloads/{id}/credentials/issue-versioned",
                secure(
                        "workloads.credentials.create",
                        AuditAction.CREATE,
                        "workload_credential",
                        this::issueCredentialVersioned));
        router.delete(
                "/workloads/{id}/credentials/{credentialId}",
                secure(
                        "workloads.credentials.revoke",
                        AuditAction.DELETE,
                        "workload_credential",
                        this::revokeCredential));
    }

    private GatewayHandler secure(String permission, AuditAction action, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:89", e);
                return error(401, "authentication_failed", e.getMessage()).withNoStore();
            } catch (AuthenticationStoreUnavailableException unavailable) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:93", unavailable);
                return error(503, "authentication_store_unavailable", unavailable.getMessage())
                        .withNoStore();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:98", e);
                return error(500, "workload_management_failed", "Workload management operation failed")
                        .withNoStore();
            }
            if (!principal.authenticated())
                return error(401, "authentication_required", "Authentication required")
                        .withNoStore();
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasGlobalPermission(permission)) {
                GatewayResponse denied = error(403, "permission_denied", "Missing global permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, denied);
                return denied.withNoStore();
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:116", e);
                response = error(400, "invalid_request", e.getMessage());
            } catch (IllegalStateException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:120", e);
                response = error(409, "conflict", e.getMessage());
            } catch (SecurityException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:124", e);
                response = error(403, "permission_denied", e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:128", e);
                response = error(500, "workload_management_failed", "Workload management operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, action, resourceType, permission, response);
            return response.withNoStore();
        };
    }

    private GatewayResponse list(GatewayRequest request) throws Exception {
        boolean includeDisabled = boolQuery(request.queryParam("include_disabled"), false);
        ArrayNode result = JSON.createArrayNode();
        for (WorkloadRecord workload : workloads.list(includeDisabled)) result.add(json(workload));
        return GatewayResponse.json(200, result.toString());
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        WorkloadRecord workload = find(request.pathParam("id"));
        if (workload == null) return error(404, "workload_not_found", "Workload not found");
        return GatewayResponse.json(200, json(workload).toString());
    }

    private GatewayResponse create(GatewayRequest request) throws Exception {
        ObjectNode body = body(request);
        String name = requiredText(body, "name", 512);
        if (workloads.findByName(name).isPresent())
            return error(409, "workload_name_exists", "Workload name already exists");
        WorkloadKind kind = kind(body.path("kind").asText(null));
        Set<String> permissions = stringSet(body.get("permissions"), "permissions", 256, 256, Set.of());
        Set<String> teams = teamScope(body, null, true);
        Set<String> serverIds = serverScope(body, null, true);
        workloads.validateServerScope(serverIds);
        long now = Instant.now().getEpochSecond();
        WorkloadRecord created = workloads.create(new WorkloadRecord(
                UUID.randomUUID().toString(),
                kind,
                name,
                permissions,
                teams,
                serverIds,
                bool(body.get("enabled"), true),
                principalId(request.principal()),
                now,
                now,
                0L));
        return GatewayResponse.json(201, json(created).toString());
    }

    private GatewayResponse update(GatewayRequest request) throws Exception {
        WorkloadRecord existing = find(request.pathParam("id"));
        if (existing == null) return error(404, "workload_not_found", "Workload not found");
        ObjectNode body = body(request);
        long expectedVersion = body.has("version") ? body.path("version").asLong(-1) : existing.version();
        if (expectedVersion != existing.version())
            return error(409, "workload_version_conflict", "Workload version conflict");
        String name = body.has("name") ? requiredText(body, "name", 512) : existing.name();
        Optional<WorkloadRecord> collision = workloads.findByName(name);
        if (collision.isPresent() && !collision.get().id().equals(existing.id()))
            return error(409, "workload_name_exists", "Workload name already exists");
        WorkloadKind kind = body.has("kind") ? kind(body.path("kind").asText(null)) : existing.kind();
        Set<String> permissions = body.has("permissions")
                ? stringSet(body.get("permissions"), "permissions", 256, 256, Set.of())
                : existing.permissions();
        Set<String> teams = teamScope(body, existing.teams(), false);
        Set<String> serverIds = serverScope(body, existing.serverIds(), false);
        workloads.validateServerScope(serverIds);
        WorkloadRecord updated = workloads.update(
                new WorkloadRecord(
                        existing.id(),
                        kind,
                        name,
                        permissions,
                        teams,
                        serverIds,
                        body.has("enabled") ? bool(body.get("enabled"), existing.enabled()) : existing.enabled(),
                        existing.createdBy(),
                        existing.createdAt(),
                        Instant.now().getEpochSecond(),
                        existing.version()),
                existing.version());
        return GatewayResponse.json(200, json(updated).toString());
    }

    private GatewayResponse delete(GatewayRequest request) throws Exception {
        WorkloadRecord existing = find(request.pathParam("id"));
        if (existing == null) return error(404, "workload_not_found", "Workload not found");
        workloads.delete(existing.id());
        return GatewayResponse.empty(204);
    }

    private GatewayResponse listCredentials(GatewayRequest request) throws Exception {
        WorkloadRecord workload = find(request.pathParam("id"));
        if (workload == null) return error(404, "workload_not_found", "Workload not found");
        ArrayNode values = JSON.createArrayNode();
        for (WorkloadCredentialService.Metadata value : credentials.list(workload.id()))
            values.add(credentialJson(value));
        return GatewayResponse.json(200, values.toString());
    }

    private GatewayResponse issueCredential(GatewayRequest request) throws Exception {
        return issueCredential(request, false);
    }

    private GatewayResponse issueCredentialVersioned(GatewayRequest request) throws Exception {
        return issueCredential(request, true);
    }

    private GatewayResponse issueCredential(GatewayRequest request, boolean requireVersion) throws Exception {
        if (requireVersion && !credentials.supportsVersionedIssuance(workloads))
            return error(503, "versioned_issuance_unavailable", "Versioned credential issuance unavailable");
        WorkloadRecord workload = find(request.pathParam("id"));
        if (workload == null) return error(404, "workload_not_found", "Workload not found");
        ObjectNode body = body(request);
        String name = requiredText(body, "name", 255);
        long ttlSeconds = boundedLong(
                body.get("ttl_seconds"), "ttl_seconds", 1, MAX_CREDENTIAL_TTL_SECONDS, DEFAULT_CREDENTIAL_TTL_SECONDS);
        JsonNode version = body.get("expected_version");
        if (requireVersion && version == null) throw new IllegalArgumentException("expected_version is required");
        if (version != null && (!version.isIntegralNumber() || !version.canConvertToLong() || version.asLong() < 0))
            throw new IllegalArgumentException("expected_version must be a non-negative integer");
        if (version != null && !credentials.supportsVersionedIssuance(workloads))
            return error(503, "versioned_issuance_unavailable", "Versioned credential issuance unavailable");
        WorkloadCredentialService.IssuedCredential issued = credentials.issue(
                workload.id(),
                name,
                Duration.ofSeconds(ttlSeconds),
                Instant.now().getEpochSecond(),
                version == null ? null : version.asLong());
        ObjectNode response = credentialJson(issued.credential());
        response.put("token", issued.token());
        response.put("token_type", "Bearer");
        return GatewayResponse.json(201, response.toString());
    }

    private GatewayResponse revokeCredential(GatewayRequest request) throws Exception {
        WorkloadRecord workload = find(request.pathParam("id"));
        if (workload == null) return error(404, "workload_not_found", "Workload not found");
        credentials.revoke(
                workload.id(), request.pathParam("credentialId"), Instant.now().getEpochSecond());
        return GatewayResponse.empty(204);
    }

    private GatewayResponse exportConfiguration(GatewayRequest request) throws Exception {
        return GatewayResponse.json(
                200,
                configuration
                        .export(boolQuery(request.queryParam("include_disabled"), false))
                        .toString());
    }

    private GatewayResponse importConfiguration(GatewayRequest request) throws Exception {
        ObjectNode body = body(request);
        JsonNode rawImport = body.get("import_data");
        if (!(rawImport instanceof ObjectNode importData))
            return error(400, "invalid_import_data", "import_data must be a JSON object");
        boolean dryRun = bool(body.get("dry_run"), false);
        String rawStrategy =
                body.hasNonNull("conflict_strategy") ? requiredText(body, "conflict_strategy", 32) : "update";
        WorkloadConfigurationService.ConflictStrategy strategy =
                WorkloadConfigurationService.ConflictStrategy.parse(rawStrategy);
        if (dryRun) {
            WorkloadConfigurationService.Plan plan = configuration.dryRun(request.principal(), importData, strategy);
            return GatewayResponse.json(plan.valid() ? 200 : 400, plan.toJson().toString());
        }
        WorkloadConfigurationService.ApplyResult result =
                configuration.apply(request.principal(), importData, strategy);
        return GatewayResponse.json(
                "failed".equals(result.status()) ? 400 : 200, result.toJson().toString());
    }

    private WorkloadRecord find(String idOrName) throws Exception {
        if (idOrName == null || idOrName.isBlank()) return null;
        Optional<WorkloadRecord> byId = workloads.get(idOrName);
        return byId.isPresent() ? byId.get() : workloads.findByName(idOrName).orElse(null);
    }

    private static ObjectNode json(WorkloadRecord workload) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", workload.id());
        node.put("kind", workload.kind().name().toLowerCase(Locale.ROOT));
        node.put("name", workload.name());
        node.set("permissions", JSON.valueToTree(workload.permissions()));
        scopeJson(node, "all_teams", "teams", workload.teams());
        scopeJson(node, "all_servers", "servers", workload.serverIds());
        node.put("enabled", workload.enabled());
        node.put("created_by", workload.createdBy());
        node.put("created_at", workload.createdAt());
        node.put("updated_at", workload.updatedAt());
        node.put("version", workload.version());
        return node;
    }

    private static void scopeJson(ObjectNode node, String allField, String valuesField, Set<String> values) {
        if (values == null) {
            node.put(allField, true);
            node.putNull(valuesField);
        } else {
            node.put(allField, false);
            node.set(valuesField, JSON.valueToTree(values));
        }
    }

    private static ObjectNode credentialJson(WorkloadCredentialService.Metadata credential) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", credential.id());
        node.put("workload_id", credential.workloadId());
        node.put("name", credential.name());
        node.put("issued_at", credential.issuedAt());
        node.put("expires_at", credential.expiresAt());
        if (credential.revokedAt() == null) node.putNull("revoked_at");
        else node.put("revoked_at", credential.revokedAt());
        return node;
    }

    private static ObjectNode body(GatewayRequest request) {
        try {
            JsonNode parsed = JSON.readTree(request.body());
            if (!(parsed instanceof ObjectNode object)) throw new IllegalArgumentException("JSON object body required");
            return object;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:348", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:352", e);
            throw new IllegalArgumentException("Invalid JSON request body");
        }
    }

    private static WorkloadKind kind(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("kind is required");
        try {
            return WorkloadKind.valueOf(value.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/WorkloadManagementApi.java:363", e);
            throw new IllegalArgumentException("kind must be agent, application, or service_account");
        }
    }

    private static Set<String> teamScope(ObjectNode body, Set<String> current, boolean create) {
        return scopedIds(body, "all_teams", "teams", current, create);
    }

    private static Set<String> serverScope(ObjectNode body, Set<String> current, boolean create) {
        return scopedIds(body, "all_servers", "servers", current, create);
    }

    private static Set<String> scopedIds(
            ObjectNode body, String allField, String valuesField, Set<String> current, boolean create) {
        boolean hasAll = body.has(allField) && !body.get(allField).isNull();
        boolean all = hasAll && bool(body.get(allField), false);
        boolean hasValues = body.has(valuesField) && !body.get(valuesField).isNull();
        if (all && hasValues) throw new IllegalArgumentException(allField + "=true conflicts with " + valuesField);
        if (all) return null;
        if (hasValues) return stringSet(body.get(valuesField), valuesField, 256, 64, Set.of());
        if (hasAll) return Set.of();
        return create ? Set.of() : current;
    }

    private static Set<String> stringSet(
            JsonNode value, String field, int maxEntries, int maxLength, Set<String> fallback) {
        if (value == null || value.isNull()) return fallback;
        if (!value.isArray()) throw new IllegalArgumentException(field + " must be an array of strings");
        if (value.size() > maxEntries) throw new IllegalArgumentException(field + " exceeds maximum entries");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode item : value) {
            if (!item.isTextual()) throw new IllegalArgumentException(field + " must contain only strings");
            String text = item.asText().trim();
            if (text.isEmpty() || text.length() > maxLength)
                throw new IllegalArgumentException("invalid " + field + " value");
            result.add(text);
        }
        return Set.copyOf(result);
    }

    private static String requiredText(ObjectNode body, String field, int maxLength) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual()) throw new IllegalArgumentException(field + " is required");
        String text = value.asText().trim();
        if (text.isEmpty() || text.length() > maxLength) throw new IllegalArgumentException("invalid " + field);
        return text;
    }

    private static boolean bool(JsonNode value, boolean fallback) {
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException("boolean value required");
        return value.asBoolean();
    }

    private static boolean boolQuery(String value, boolean fallback) {
        if (value == null || value.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException("boolean query value required");
    }

    private static long boundedLong(JsonNode value, String field, long min, long max, long fallback) {
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToLong()) throw new IllegalArgumentException(field + " must be an integer");
        long result = value.asLong();
        if (result < min || result > max) throw new IllegalArgumentException(field + " is out of range");
        return result;
    }

    private static String principalId(Principal principal) {
        if (principal.subject() == null || principal.subject().isBlank())
            throw new IllegalArgumentException("authenticated principal subject is required");
        return principal.subject();
    }

    private static GatewayResponse error(int status, String code, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("error", code);
        body.put("status", status);
        body.put("message", message == null || message.isBlank() ? code : message);
        return GatewayResponse.json(status, body.toString());
    }
}
