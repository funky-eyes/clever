from pathlib import Path

ROOT = Path('.')

api_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/SecretMaintenanceApi.java'
if api_path.exists():
    raise SystemExit('SecretMaintenanceApi already exists')
api_path.write_text(r'''package icu.funkye.clever.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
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
    private static final ObjectMapper JSON = new ObjectMapper();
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
        router.get("/security/secrets/rotation",
                ApiSecurity.globalPermission(auth, READ_PERMISSION, this::status));
        router.post("/security/secrets/rotation/reencrypt",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::reencrypt));
        router.post("/security/secrets/rotation/verify",
                ApiSecurity.globalPermission(auth, READ_PERMISSION, this::verify));
        router.post("/security/secrets/rotation/fence/keyring",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::widenFence));
        router.post("/security/secrets/rotation/fence/current",
                ApiSecurity.globalPermission(auth, ROTATE_PERMISSION, this::narrowFence));
    }

    GatewayResponse status(GatewayRequest request) {
        try {
            long stale = maintenance.staleSecretCount();
            ObjectNode body = JSON.createObjectNode();
            body.put("current_key_id", maintenance.currentKeyId());
            ArrayNode readable = body.putArray("readable_key_ids");
            for (String id : maintenance.readableKeyIds()) readable.add(id);
            body.put("historical_key_count", Math.max(0, maintenance.readableKeyIds().size() - 1));
            body.put("stale_secret_count", stale);
            body.put("migration_complete", stale == 0 && maintenance.migrationComplete());
            body.put("retirement_ready", false);
            body.put("retirement_note", "current-only database write fence must be installed and verified explicitly");
            GatewayResponse response = GatewayResponse.json(200, body.toString());
            audit(request, AuditAction.READ, "status", true, response.status(), null, null);
            return response;
        } catch (Exception e) {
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
            GatewayResponse response = ApiSecurity.error(400, e.getMessage());
            audit(request, AuditAction.UPDATE, "reencrypt", false, response.status(), e, context);
            return response;
        } catch (Exception e) {
            GatewayResponse response = ApiSecurity.error(409,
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
            GatewayResponse response = ApiSecurity.error(400, e.getMessage());
            audit(request, AuditAction.READ, "verify", false, response.status(), e, context);
            return response;
        } catch (Exception e) {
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
            // A current-only fence requested before stale=0 is an operational precondition conflict, not malformed input.
            int status = currentOnly ? 409 : 400;
            GatewayResponse response = ApiSecurity.error(status,
                    currentOnly ? "Secret migration must complete before installing the current-only write fence" : e.getMessage());
            audit(request, AuditAction.UPDATE, "fence-" + mode, false, response.status(), e, context);
            return response;
        } catch (Exception e) {
            GatewayResponse response = ApiSecurity.error(409,
                    "Secret write-fence transition failed; inspect rotation status and integrity before retrying");
            audit(request, AuditAction.UPDATE, "fence-" + mode, false, response.status(), e, context);
            return response;
        }
    }

    private void audit(GatewayRequest request, AuditAction action, String operation, boolean success,
                       int httpStatus, Exception failure, ObjectNode suppliedContext) {
        if (audit == null) return;
        ObjectNode context = suppliedContext == null ? AuditTrailService.context() : suppliedContext;
        context.put("operation", operation);
        context.put("permission", action == AuditAction.READ ? READ_PERMISSION : ROTATE_PERMISSION);
        context.put("http_status", httpStatus);
        if (failure != null) context.put("error_type", failure.getClass().getSimpleName());
        audit.log(request, action, "secret_rotation", null, operation, success,
                success ? null : "Secret rotation operation failed", context);
    }

    private static int boundedRows(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_ROWS_PER_COLUMN;
        try {
            int value = Integer.parseInt(raw.trim());
            if (value < 1 || value > MAX_ROWS_PER_COLUMN) throw new IllegalArgumentException(
                    "max_rows_per_column must be between 1 and " + MAX_ROWS_PER_COLUMN);
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("max_rows_per_column must be an integer");
        }
    }

    private static void requireEmptyBody(GatewayRequest request) {
        if (request.body() == null || request.body().length == 0) return;
        String body = new String(request.body(), StandardCharsets.UTF_8);
        if (!body.isBlank()) throw new IllegalArgumentException("Secret maintenance endpoints do not accept request bodies");
    }
}
''')

# Wire the optional storage capability into the application only when JDBC + encryption registered it.
app_path = ROOT / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
app = app_path.read_text()
# Add imports near other security/import groups using a stable existing import.
needle = 'import icu.funkye.clever.search.SearchApi;\n'
replacement = 'import icu.funkye.clever.search.SearchApi;\nimport icu.funkye.clever.security.SecretMaintenance;\nimport icu.funkye.clever.security.SecretMaintenanceApi;\n'
if needle not in app:
    raise SystemExit('CleverApplication security import point changed')
app = app.replace(needle, replacement, 1)
needle = '''        AuditTrailService audit = new AuditTrailService(auditStore, identities, platformMetrics);\n        AuditRetentionService auditRetention = new AuditRetentionService(auditStore, AuditRetentionSettings.fromSystem());\n'''
replacement = '''        AuditTrailService audit = new AuditTrailService(auditStore, identities, platformMetrics);\n        AuditRetentionService auditRetention = new AuditRetentionService(auditStore, AuditRetentionSettings.fromSystem());\n        SecretMaintenance secretMaintenance = stores.find(SecretMaintenance.class).orElse(null);\n'''
if needle not in app:
    raise SystemExit('CleverApplication maintenance capability point changed')
app = app.replace(needle, replacement, 1)
needle = '''        new MetricsApi(auth, platformMetrics, oauthMetrics).register(router);\n        new AuditApi(auth, auditStore, audit).register(router);\n'''
replacement = '''        new MetricsApi(auth, platformMetrics, oauthMetrics).register(router);\n        new AuditApi(auth, auditStore, audit).register(router);\n        if (secretMaintenance != null) new SecretMaintenanceApi(auth, secretMaintenance, audit).register(router);\n'''
if needle not in app:
    raise SystemExit('CleverApplication API registration point changed')
app_path.write_text(app)

# Focused contract/audit tests using a semantic fake; DB write-fence behavior is covered separately on H2/MySQL/Postgres.
test_path = ROOT / 'core/src/test/java/icu/funkye/clever/security/SecretMaintenanceApiTest.java'
if test_path.exists():
    raise SystemExit('SecretMaintenanceApiTest already exists')
test_path.write_text(r'''package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class SecretMaintenanceApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CURRENT = "aaaaaaaaaaaa";
    private static final String OLD = "bbbbbbbbbbbb";

    @Test
    void statusExposesOnlyOperationalFingerprintsAndNeverClaimsRetirementReady() throws Exception {
        FakeMaintenance maintenance = new FakeMaintenance();
        maintenance.stale = 3;
        SecretMaintenanceApi api = new SecretMaintenanceApi(null, maintenance, null);

        GatewayResponse response = api.status(request("GET", "/security/secrets/rotation", null, new byte[0]));
        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(body.path("current_key_id").asText()).isEqualTo(CURRENT);
        assertThat(body.path("readable_key_ids")).extracting(JsonNode::asText)
                .containsExactly(CURRENT, OLD);
        assertThat(body.path("historical_key_count").asInt()).isEqualTo(1);
        assertThat(body.path("stale_secret_count").asLong()).isEqualTo(3);
        assertThat(body.path("migration_complete").asBoolean()).isFalse();
        assertThat(body.path("retirement_ready").asBoolean()).isFalse();
        assertThat(body.toString()).doesNotContain("plaintext").doesNotContain("ciphertext");
    }

    @Test
    void reencryptIsBoundedBodylessAndAuditedWithoutSecretMaterial() throws Exception {
        FakeMaintenance maintenance = new FakeMaintenance();
        RecordingAuditStore store = new RecordingAuditStore();
        SecretMaintenanceApi api = new SecretMaintenanceApi(null, maintenance, new AuditTrailService(store, null));

        GatewayResponse response = api.reencrypt(request("POST", "/security/secrets/rotation/reencrypt",
                "max_rows_per_column=17", new byte[0]));
        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(maintenance.lastBatch).isEqualTo(17);
        assertThat(body.path("reencrypted").asLong()).isEqualTo(2);
        assertThat(store.records).hasSize(1);
        AuditRecord audit = store.records.getFirst();
        assertThat(audit.action()).isEqualTo(AuditAction.UPDATE);
        assertThat(audit.resourceType()).isEqualTo("secret_rotation");
        assertThat(audit.success()).isTrue();
        assertThat(audit.contextJson()).contains("max_rows_per_column").contains("reencrypted")
                .doesNotContain(CURRENT).doesNotContain(OLD);

        GatewayResponse oversized = api.reencrypt(request("POST", "/security/secrets/rotation/reencrypt",
                "max_rows_per_column=1001", new byte[0]));
        assertThat(oversized.status()).isEqualTo(400);
        GatewayResponse bodyRejected = api.reencrypt(request("POST", "/security/secrets/rotation/reencrypt",
                null, "{\"secret\":\"must-not-enter-api\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(bodyRejected.status()).isEqualTo(400);
        assertThat(store.records.getLast().contextJson()).doesNotContain("must-not-enter-api");
    }

    @Test
    void currentFenceUsesConflictSemanticsAndOnlySuccessfulFenceCanClaimRetirementReady() throws Exception {
        FakeMaintenance maintenance = new FakeMaintenance();
        RecordingAuditStore store = new RecordingAuditStore();
        SecretMaintenanceApi api = new SecretMaintenanceApi(null, maintenance, new AuditTrailService(store, null));

        maintenance.narrowConflict = true;
        GatewayResponse blocked = api.narrowFence(request("POST", "/security/secrets/rotation/fence/current", null, new byte[0]));
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(new String(blocked.body(), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("SQL").doesNotContain("ciphertext");
        assertThat(store.records.getLast().success()).isFalse();

        maintenance.narrowConflict = false;
        GatewayResponse allowed = api.narrowFence(request("POST", "/security/secrets/rotation/fence/current", null, new byte[0]));
        JsonNode body = JSON.readTree(allowed.body());
        assertThat(allowed.status()).isEqualTo(200);
        assertThat(body.path("mode").asText()).isEqualTo("current");
        assertThat(body.path("retirement_ready").asBoolean()).isTrue();
        assertThat(body.path("legacy_v1_allowed").asBoolean()).isFalse();
        assertThat(body.path("allowed_key_ids")).extracting(JsonNode::asText).containsExactly(CURRENT);
    }

    @Test
    void registersOnlyFixedSecretMaintenanceRoutes() {
        SecretMaintenanceApi api = new SecretMaintenanceApi(null, new FakeMaintenance(), null);
        Router router = new Router();
        api.register(router);

        for (String route : List.of(
                "/security/secrets/rotation",
                "/security/secrets/rotation/reencrypt",
                "/security/secrets/rotation/verify",
                "/security/secrets/rotation/fence/keyring",
                "/security/secrets/rotation/fence/current")) {
            String method = route.equals("/security/secrets/rotation") ? "GET" : "POST";
            RouteMatch match = router.lookup(method, route);
            assertThat(match).as(route).isNotNull();
            assertThat(match.pathParams()).isEmpty();
        }
        assertThat(router.lookup("POST", "/security/secrets/rotation/table/clever_gateway")).isNull();
    }

    private static GatewayRequest request(String method, String path, String query, byte[] body) {
        return new GatewayRequest(method, path, query, Map.of(), body, null).withPrincipal(Principal.bootstrap());
    }

    private static final class FakeMaintenance implements SecretMaintenance {
        private long stale;
        private int lastBatch;
        private boolean narrowConflict;

        @Override public String currentKeyId() { return CURRENT; }
        @Override public List<String> readableKeyIds() { return List.of(CURRENT, OLD); }
        @Override public long staleSecretCount() { return stale; }
        @Override public boolean migrationComplete() { return stale == 0; }
        @Override public long verifyDecryptableCount() { return 9; }
        @Override public ReencryptSummary reencrypt(int maxRowsPerColumn) {
            lastBatch = maxRowsPerColumn;
            return new ReencryptSummary(3, 3, 2, 1, 0);
        }
        @Override public WriteFenceResult widenWriteFenceToConfiguredKeyring() {
            return new WriteFenceResult("keyring", List.of(CURRENT, OLD), true, 17, 0, false);
        }
        @Override public WriteFenceResult narrowWriteFenceToCurrent() {
            if (narrowConflict) throw new IllegalArgumentException("stale rows remain");
            return new WriteFenceResult("current", List.of(CURRENT), false, 17, 9, true);
        }
    }

    private static final class RecordingAuditStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();
        @Override public void append(AuditRecord record) { records.add(record); }
        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }
    }
}
''')

print('implemented fixed-surface audited SecretMaintenance API and optional application wiring')
