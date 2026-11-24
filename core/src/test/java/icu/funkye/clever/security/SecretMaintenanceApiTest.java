package icu.funkye.clever.security;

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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

final class SecretMaintenanceApiTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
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
        JsonNode readable = body.path("readable_key_ids");
        assertThat(readable.isArray()).isTrue();
        assertThat(readable.size()).isEqualTo(2);
        assertThat(readable.get(0).asText()).isEqualTo(CURRENT);
        assertThat(readable.get(1).asText()).isEqualTo(OLD);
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

        GatewayResponse response = api.reencrypt(
                request("POST", "/security/secrets/rotation/reencrypt", "max_rows_per_column=17", new byte[0]));
        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(maintenance.lastBatch).isEqualTo(17);
        assertThat(body.path("reencrypted").asLong()).isEqualTo(2);
        assertThat(store.records).hasSize(1);
        AuditRecord audit = store.records.getFirst();
        assertThat(audit.action()).isEqualTo(AuditAction.UPDATE);
        assertThat(audit.resourceType()).isEqualTo("secret_rotation");
        assertThat(audit.success()).isTrue();
        assertThat(audit.contextJson())
                .contains("max_rows_per_column")
                .contains("reencrypted")
                .doesNotContain(CURRENT)
                .doesNotContain(OLD);

        GatewayResponse oversized = api.reencrypt(
                request("POST", "/security/secrets/rotation/reencrypt", "max_rows_per_column=1001", new byte[0]));
        assertThat(oversized.status()).isEqualTo(400);
        GatewayResponse bodyRejected = api.reencrypt(request(
                "POST",
                "/security/secrets/rotation/reencrypt",
                null,
                "{\"secret\":\"must-not-enter-api\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(bodyRejected.status()).isEqualTo(400);
        assertThat(store.records.getLast().contextJson()).doesNotContain("must-not-enter-api");
    }

    @Test
    void currentFenceUsesConflictSemanticsAndOnlySuccessfulFenceCanClaimRetirementReady() throws Exception {
        FakeMaintenance maintenance = new FakeMaintenance();
        RecordingAuditStore store = new RecordingAuditStore();
        SecretMaintenanceApi api = new SecretMaintenanceApi(null, maintenance, new AuditTrailService(store, null));

        maintenance.narrowConflict = true;
        GatewayResponse blocked =
                api.narrowFence(request("POST", "/security/secrets/rotation/fence/current", null, new byte[0]));
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(new String(blocked.body(), java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("SQL")
                .doesNotContain("ciphertext");
        assertThat(store.records.getLast().success()).isFalse();

        maintenance.narrowConflict = false;
        GatewayResponse allowed =
                api.narrowFence(request("POST", "/security/secrets/rotation/fence/current", null, new byte[0]));
        JsonNode body = JSON.readTree(allowed.body());
        assertThat(allowed.status()).isEqualTo(200);
        assertThat(body.path("mode").asText()).isEqualTo("current");
        assertThat(body.path("retirement_ready").asBoolean()).isTrue();
        assertThat(body.path("legacy_v1_allowed").asBoolean()).isFalse();
        JsonNode allowedIds = body.path("allowed_key_ids");
        assertThat(allowedIds.isArray()).isTrue();
        assertThat(allowedIds.size()).isEqualTo(1);
        assertThat(allowedIds.get(0).asText()).isEqualTo(CURRENT);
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
        assertThat(router.lookup("POST", "/security/secrets/rotation/table/clever_gateway"))
                .isNull();
    }

    private static GatewayRequest request(String method, String path, String query, byte[] body) {
        return new GatewayRequest(method, path, query, Map.of(), body, null).withPrincipal(Principal.bootstrap());
    }

    private static final class FakeMaintenance implements SecretMaintenance {
        private long stale;
        private int lastBatch;
        private boolean narrowConflict;

        @Override
        public String currentKeyId() {
            return CURRENT;
        }

        @Override
        public List<String> readableKeyIds() {
            return List.of(CURRENT, OLD);
        }

        @Override
        public long staleSecretCount() {
            return stale;
        }

        @Override
        public boolean migrationComplete() {
            return stale == 0;
        }

        @Override
        public long verifyDecryptableCount() {
            return 9;
        }

        @Override
        public ReencryptSummary reencrypt(int maxRowsPerColumn) {
            lastBatch = maxRowsPerColumn;
            return new ReencryptSummary(3, 3, 2, 1, 0);
        }

        @Override
        public WriteFenceResult widenWriteFenceToConfiguredKeyring() {
            return new WriteFenceResult("keyring", List.of(CURRENT, OLD), true, 17, 0, false);
        }

        @Override
        public WriteFenceResult narrowWriteFenceToCurrent() {
            if (narrowConflict) throw new IllegalArgumentException("stale rows remain");
            return new WriteFenceResult("current", List.of(CURRENT), false, 17, 9, true);
        }
    }

    private static final class RecordingAuditStore implements AuditTrailStore {
        private final List<AuditRecord> records = new ArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.of();
        }
    }
}
