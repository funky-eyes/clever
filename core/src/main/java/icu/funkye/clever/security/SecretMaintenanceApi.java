package icu.funkye.clever.security;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Explicit platform-admin secret rotation maintenance API.
 *
 * <p>The API deliberately accepts no key material, ciphertext, table names or column names. Re-encryption is
 * bounded by a row-count query parameter and every operation targets the compile-time SecretCipher inventory.
 * Key identifiers exposed here are one-way 12-hex fingerprints, never encryption material.</p>
 */
public final class SecretMaintenanceApi {
    static final String READ_PERMISSION = "security.secrets.read";
    static final String ROTATE_PERMISSION = "security.secrets.rotate";
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int DEFAULT_MAX_ROWS_PER_COLUMN = 250;
    private static final int MAX_ROWS_PER_COLUMN = 1_000;

    private final AuthService auth;
    private final SecretMaintenance maintenance;
    private final AuditTrailService audit;

    public SecretMaintenanceApi(AuthService auth, SecretMaintenance maintenance, AuditTrailService audit) {
        this.auth = auth;
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/security/secrets/rotation", ApiSecurity.globalPermission(auth, READ_PERMISSION, this::status));
        router.post(
                "/security/secrets/rotation/reencrypt",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::reencrypt));
        router.post(
                "/security/secrets/rotation/verify", ApiSecurity.globalPermission(auth, READ_PERMISSION, this::verify));
        router.post(
                "/security/secrets/rotation/fence/keyring",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::widenFence));
        router.post(
                "/security/secrets/rotation/fence/current",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::narrowFence));
    }

    GatewayResponse status(GatewayRequest request) {
        try {
            long stale = maintenance.staleSecretCount();
            ObjectNode body = JSON.createObjectNode();
            body.put("current_key_id", maintenance.currentKeyId());
            ArrayNode readable = body.putArray("readable_key_ids");
            for (String id : maintenance.readableKeyIds()) readable.add(id);
            body.put(
                    "historical_key_count",
                    Math.max(0, maintenance.readableKeyIds().size() - 1));
            body.put("stale_secret_count", stale);
            body.put("migration_complete", stale == 0 && maintenance.migrationComplete());
            body.put("retirement_ready", false);
            body.put("retirement_note", "current-only database write fence must be installed and verified explicitly");
            GatewayResponse response = GatewayResponse.json(200, body.toString());
            audit(request, AuditAction.READ, "status", true, response.status(), null, null);
            return response;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:75", e);
            GatewayResponse response = ApiSecurity.error(500, "Secret rotation status failed");
            audit(request, AuditAction.READ, "status", false, response.status(), e, null);
            return response;
        }
    }

    GatewayResponse reencrypt(GatewayRequest request) {
        ObjectNode context = AuditTrailService.context();
        try {
            requireEmptyBody(request);
            int maxRows = boundedRows(request.queryParam("max_rows_per_column"));
            context.put("max_rows_per_column", maxRows);
            SecretMaintenance.ReencryptSummary result = maintenance.reencrypt(maxRows);
            ObjectNode body = JSON.createObjectNode();
            body.put("stale_before", result.staleBefore());
            body.put("scanned", result.scanned());
            body.put("reencrypted", result.reencrypted());
            body.put("conflicts", result.conflicts());
            body.put("stale_after", result.staleAfter());
            body.put("migration_complete", result.complete());
            context.put("reencrypted", result.reencrypted());
            context.put("conflicts", result.conflicts());
            context.put("stale_after", result.staleAfter());
            GatewayResponse response = GatewayResponse.json(200, body.toString());
            audit(request, AuditAction.UPDATE, "reencrypt", true, response.status(), null, context);
            return response;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:104", e);
            GatewayResponse response = ApiSecurity.error(400, e.getMessage());
            audit(request, AuditAction.UPDATE, "reencrypt", false, response.status(), e, context);
            return response;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:110", e);
            GatewayResponse response = ApiSecurity.error(
                    409,
                    "Secret re-encryption could not complete; inspect rotation status and integrity before retrying");
            audit(request, AuditAction.UPDATE, "reencrypt", false, response.status(), e, context);
            return response;
        }
    }

    GatewayResponse verify(GatewayRequest request) {
        ObjectNode context = AuditTrailService.context();
        try {
            requireEmptyBody(request);
            long checked = maintenance.verifyDecryptableCount();
            context.put("encrypted_values_checked", checked);
            ObjectNode body = JSON.createObjectNode();
            body.put("decryptable", true);
            body.put("encrypted_values_checked", checked);
            GatewayResponse response = GatewayResponse.json(200, body.toString());
            audit(request, AuditAction.READ, "verify", true, response.status(), null, context);
            return response;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:133", e);
            GatewayResponse response = ApiSecurity.error(400, e.getMessage());
            audit(request, AuditAction.READ, "verify", false, response.status(), e, context);
            return response;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:139", e);
            GatewayResponse response = ApiSecurity.error(409, "Secret integrity verification failed");
            audit(request, AuditAction.READ, "verify", false, response.status(), e, context);
            return response;
        }
    }

    GatewayResponse widenFence(GatewayRequest request) {
        return fence(request, "keyring", false);
    }

    GatewayResponse narrowFence(GatewayRequest request) {
        return fence(request, "current", true);
    }

    private GatewayResponse fence(GatewayRequest request, String mode, boolean currentOnly) {
        ObjectNode context = AuditTrailService.context();
        context.put("fence_mode", mode);
        try {
            requireEmptyBody(request);
            SecretMaintenance.WriteFenceResult result = currentOnly
                    ? maintenance.narrowWriteFenceToCurrent()
                    : maintenance.widenWriteFenceToConfiguredKeyring();
            ObjectNode body = JSON.createObjectNode();
            body.put("mode", result.mode());
            ArrayNode allowed = body.putArray("allowed_key_ids");
            for (String id : result.allowedKeyIds()) allowed.add(id);
            body.put("legacy_v1_allowed", result.legacyV1Allowed());
            body.put("protected_columns", result.protectedColumns());
            body.put("encrypted_values_checked", result.encryptedValuesChecked());
            body.put("retirement_ready", result.retirementReady());
            context.put("protected_columns", result.protectedColumns());
            context.put("encrypted_values_checked", result.encryptedValuesChecked());
            context.put("retirement_ready", result.retirementReady());
            GatewayResponse response = GatewayResponse.json(200, body.toString());
            audit(request, AuditAction.UPDATE, "fence-" + mode, true, response.status(), null, context);
            return response;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:178", e);
            // A current-only fence requested before stale=0 is an operational precondition conflict, not malformed
            // input.
            int status = currentOnly ? 409 : 400;
            GatewayResponse response = ApiSecurity.error(
                    status,
                    currentOnly
                            ? "Secret migration must complete before installing the current-only write fence"
                            : e.getMessage());
            audit(request, AuditAction.UPDATE, "fence-" + mode, false, response.status(), e, context);
            return response;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:191", e);
            GatewayResponse response = ApiSecurity.error(
                    409, "Secret write-fence transition failed; inspect rotation status and integrity before retrying");
            audit(request, AuditAction.UPDATE, "fence-" + mode, false, response.status(), e, context);
            return response;
        }
    }

    private void audit(
            GatewayRequest request,
            AuditAction action,
            String operation,
            boolean success,
            int httpStatus,
            Exception failure,
            ObjectNode suppliedContext) {
        if (audit == null) return;
        ObjectNode context = suppliedContext == null ? AuditTrailService.context() : suppliedContext;
        context.put("operation", operation);
        context.put("permission", action == AuditAction.READ ? READ_PERMISSION : ROTATE_PERMISSION);
        context.put("http_status", httpStatus);
        if (failure != null) context.put("error_type", failure.getClass().getSimpleName());
        audit.log(
                request,
                action,
                "secret_rotation",
                null,
                operation,
                success,
                success ? null : "Secret rotation operation failed",
                context);
    }

    private static int boundedRows(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_ROWS_PER_COLUMN;
        try {
            int value = Integer.parseInt(raw.trim());
            if (value < 1 || value > MAX_ROWS_PER_COLUMN)
                throw new IllegalArgumentException("max_rows_per_column must be between 1 and " + MAX_ROWS_PER_COLUMN);
            return value;
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java:233", e);
            throw new IllegalArgumentException("max_rows_per_column must be an integer");
        }
    }

    private static void requireEmptyBody(GatewayRequest request) {
        if (request.body() == null || request.body().length == 0) return;
        String body = new String(request.body(), StandardCharsets.UTF_8);
        if (!body.isBlank())
            throw new IllegalArgumentException("Secret maintenance endpoints do not accept request bodies");
    }
}
