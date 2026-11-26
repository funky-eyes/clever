package icu.funkye.clever.audit;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditApiTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void exportsABoundedSnapshotAndAuditsTheExport() throws Exception {
        RecordingStore store =
                new RecordingStore(new AuditExportPage(List.of(record("a1", 200), record("a2", 300)), true));
        AuditTrailService audit = new AuditTrailService(store, null);
        AuditApi api = new AuditApi(null, store, audit, () -> 1_000L);
        GatewayRequest request = request("from=100&limit=2");

        GatewayResponse response = api.export(request);
        JsonNode body = JSON.readTree(response.body());

        assertThat(response.status()).isEqualTo(200);
        assertThat(body.path("schema").asText()).isEqualTo("clever.audit.export.v1");
        assertThat(body.path("order").asText()).isEqualTo("timestamp_asc_id_asc");
        assertThat(body.path("snapshot_to").asLong()).isEqualTo(999L);
        assertThat(body.path("count").asInt()).isEqualTo(2);
        assertThat(body.path("items").get(0).path("content_sha256").asText())
                .isEqualTo(AuditRecordFingerprint.sha256(record("a1", 200)));
        assertThat(body.path("has_more").asBoolean()).isTrue();
        assertThat(body.path("next_cursor").path("to").asLong()).isEqualTo(999L);
        assertThat(body.path("next_cursor").path("after_timestamp").asLong()).isEqualTo(300L);
        assertThat(body.path("next_cursor").path("after_id").asText()).isEqualTo("a2");

        assertThat(store.lastExportQuery).isNotNull();
        assertThat(store.lastExportQuery.fromTimestamp()).isEqualTo(100L);
        assertThat(store.lastExportQuery.toTimestamp()).isEqualTo(999L);
        assertThat(store.lastExportQuery.limit()).isEqualTo(2);

        assertThat(store.appended).hasSize(1);
        AuditRecord exportAudit = store.appended.getFirst();
        assertThat(exportAudit.action()).isEqualTo(AuditAction.EXPORT);
        assertThat(exportAudit.resourceType()).isEqualTo("audit");
        assertThat(exportAudit.success()).isTrue();
        JsonNode context = JSON.readTree(exportAudit.contextJson());
        assertThat(context.path("snapshot_to").asLong()).isEqualTo(999L);
        assertThat(context.path("record_count").asInt()).isEqualTo(2);
        assertThat(context.path("has_more").asBoolean()).isTrue();
    }

    @Test
    void carriesTheSnapshotAcrossAKeysetContinuation() throws Exception {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(record("a3", 400)), false));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 2_000L);

        GatewayResponse response = api.export(request("to=999&after_timestamp=300&after_id=a2&limit=10"));
        JsonNode body = JSON.readTree(response.body());

        assertThat(store.lastExportQuery.toTimestamp()).isEqualTo(999L);
        assertThat(store.lastExportQuery.afterTimestamp()).isEqualTo(300L);
        assertThat(store.lastExportQuery.afterId()).isEqualTo("a2");
        assertThat(body.path("snapshot_to").asLong()).isEqualTo(999L);
        assertThat(body.path("has_more").asBoolean()).isFalse();
        assertThat(body.get("next_cursor").isNull()).isTrue();
    }

    @Test
    void requiresTheOriginalSnapshotBoundaryForAContinuation() {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(), false));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 2_000L);

        assertThatThrownBy(() -> api.export(request("after_timestamp=300&after_id=a2")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("to is required");
        assertThat(store.lastExportQuery).isNull();
    }

    @Test
    void acceptsAContinuationBoundaryFromAReplicaWhoseClockIsAhead() throws Exception {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(record("a3", 400)), false));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 1_000L);

        GatewayResponse response = api.export(request("to=1500&after_timestamp=300&after_id=a2&limit=10"));
        JsonNode body = JSON.readTree(response.body());

        assertThat(response.status()).isEqualTo(200);
        assertThat(store.lastExportQuery.toTimestamp()).isEqualTo(1_500L);
        assertThat(store.lastExportQuery.afterTimestamp()).isEqualTo(300L);
        assertThat(body.path("snapshot_to").asLong()).isEqualTo(1_500L);
        JsonNode context = JSON.readTree(store.appended.getFirst().contextJson());
        assertThat(context.path("continuation").asBoolean()).isTrue();
    }

    @Test
    void rejectsAnUpperBoundThatCouldIncludeTheCurrentExport() {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(), false));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 1_000L);

        assertThatThrownBy(() -> api.export(request("to=1000")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("earlier than the export request start");
        assertThat(store.lastExportQuery).isNull();
        assertThat(store.appended).isEmpty();
    }

    @Test
    void acknowledgesOnlyReceiptsMatchingTheCurrentAuditFingerprint() throws Exception {
        ReceiptStore store = new ReceiptStore(List.of(record("a1", 200), record("a2", 300)));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 5_000L);
        ObjectNode body = JSON.createObjectNode();
        body.put("destination", "compliance-primary");
        ArrayNode items = body.putArray("items");
        items.addObject()
                .put("audit_id", "a1")
                .put("content_sha256", AuditRecordFingerprint.sha256(record("a1", 200)))
                .put("archive_ref", "objects/a1");
        items.addObject().put("audit_id", "a2").put("content_sha256", AuditRecordFingerprint.sha256(record("a2", 300)));

        GatewayResponse response = api.acknowledgeArchiveReceipts(post(body));
        JsonNode responseBody = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(responseBody.path("destination").asText()).isEqualTo("compliance-primary");
        assertThat(responseBody.path("acknowledged").asInt()).isEqualTo(2);
        assertThat(responseBody.path("existing").asInt()).isZero();
        assertThat(store.receipts).hasSize(2);
        assertThat(store.receipts).allMatch(receipt -> receipt.archivedAt() == 5_000L);
        assertThat(store.receipts).allMatch(receipt -> "bootstrap".equals(receipt.acknowledgedBy()));
        assertThat(store.receipts.getFirst().archiveRef()).isEqualTo("objects/a1");

        assertThat(store.appended).hasSize(1);
        AuditRecord acknowledgementAudit = store.appended.getFirst();
        assertThat(acknowledgementAudit.action()).isEqualTo(AuditAction.UPDATE);
        assertThat(acknowledgementAudit.resourceType()).isEqualTo("audit_archive_receipt");
        JsonNode context = JSON.readTree(acknowledgementAudit.contextJson());
        assertThat(context.path("destination").asText()).isEqualTo("compliance-primary");
        assertThat(context.path("requested_count").asInt()).isEqualTo(2);
        assertThat(context.has("content_sha256")).isFalse();
        assertThat(context.has("archive_ref")).isFalse();
    }

    @Test
    void rejectsMissingOrMismatchedArchiveReceiptRecordsWithoutPersistingReceipts() throws Exception {
        ReceiptStore store = new ReceiptStore(List.of(record("a1", 200)));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 5_000L);

        ObjectNode missing = JSON.createObjectNode();
        missing.put("destination", "primary");
        missing.putArray("items").addObject().put("audit_id", "missing").put("content_sha256", "1".repeat(64));
        assertThat(api.acknowledgeArchiveReceipts(post(missing)).status()).isEqualTo(404);
        assertThat(store.receipts).isEmpty();

        ObjectNode mismatch = JSON.createObjectNode();
        mismatch.put("destination", "primary");
        mismatch.putArray("items").addObject().put("audit_id", "a1").put("content_sha256", "f".repeat(64));
        assertThat(api.acknowledgeArchiveReceipts(post(mismatch)).status()).isEqualTo(409);
        assertThat(store.receipts).isEmpty();
    }

    @Test
    void registersTheExactExportRouteBeforeTheAuditIdRoute() {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(), false));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 1_000L);
        Router router = new Router();
        api.register(router);

        RouteMatch match = router.lookup("GET", "/audit/export");
        assertThat(match).isNotNull();
        assertThat(match.pathParams()).isEmpty();
    }

    private static GatewayRequest request(String query) {
        return new GatewayRequest("GET", "/audit/export", query, Map.of(), new byte[0], null)
                .withPrincipal(Principal.bootstrap());
    }

    private static GatewayRequest post(ObjectNode body) throws Exception {
        return new GatewayRequest("POST", "/audit/archive/receipts", null, Map.of(), JSON.writeValueAsBytes(body), null)
                .withPrincipal(Principal.bootstrap());
    }

    private static AuditRecord record(String id, long timestamp) {
        return new AuditRecord(
                id,
                timestamp,
                "corr-" + id,
                AuditAction.UPDATE,
                "gateway",
                "g-" + id,
                "gateway-" + id,
                "u1",
                "u1@example.test",
                null,
                "127.0.0.1",
                "test",
                "/gateways/g-" + id,
                "PUT",
                "session",
                "restricted",
                false,
                true,
                null,
                "{\"safe\":true}");
    }

    private static final class ReceiptStore implements AuditTrailStore {
        private final Map<String, AuditRecord> records = new LinkedHashMap<>();
        private final List<AuditRecord> appended = new ArrayList<>();
        private final List<AuditArchiveReceipt> receipts = new ArrayList<>();

        private ReceiptStore(List<AuditRecord> seedRecords) {
            for (AuditRecord record : seedRecords) records.put(record.id(), record);
        }

        @Override
        public void append(AuditRecord record) {
            appended.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.ofNullable(records.get(id));
        }

        @Override
        public Map<String, AuditRecord> getAll(List<String> ids) {
            Map<String, AuditRecord> found = new LinkedHashMap<>();
            for (String id : ids) {
                AuditRecord record = records.get(id);
                if (record != null) found.put(id, record);
            }
            return Map.copyOf(found);
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.of();
        }

        @Override
        public AuditArchiveReceiptWriteResult acknowledgeArchiveReceipts(List<AuditArchiveReceipt> values) {
            receipts.addAll(values);
            return new AuditArchiveReceiptWriteResult(values.size(), 0);
        }
    }

    private static final class RecordingStore implements AuditTrailStore {
        private final AuditExportPage exportPage;
        private final List<AuditRecord> appended = new ArrayList<>();
        private AuditExportQuery lastExportQuery;

        private RecordingStore(AuditExportPage exportPage) {
            this.exportPage = exportPage;
        }

        @Override
        public void append(AuditRecord record) {
            appended.add(record);
        }

        @Override
        public Optional<AuditRecord> get(String id) {
            return Optional.empty();
        }

        @Override
        public List<AuditRecord> search(AuditQuery query) {
            return List.of();
        }

        @Override
        public AuditExportPage exportPage(AuditExportQuery query) {
            lastExportQuery = query;
            return exportPage;
        }
    }
}
