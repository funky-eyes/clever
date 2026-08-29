package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AuditApiTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void exportsABoundedSnapshotAndAuditsTheExport() throws Exception {
        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(
                record("a1", 200), record("a2", 300)), true));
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

    private static AuditRecord record(String id, long timestamp) {
        return new AuditRecord(id, timestamp, "corr-" + id, AuditAction.UPDATE,
                "gateway", "g-" + id, "gateway-" + id, "u1", "u1@example.test", null,
                "127.0.0.1", "test", "/gateways/g-" + id, "PUT", "session",
                "restricted", false, true, null, "{\"safe\":true}");
    }

    private static final class RecordingStore implements AuditTrailStore {
        private final AuditExportPage exportPage;
        private final List<AuditRecord> appended = new ArrayList<>();
        private AuditExportQuery lastExportQuery;

        private RecordingStore(AuditExportPage exportPage) {
            this.exportPage = exportPage;
        }

        @Override public void append(AuditRecord record) { appended.add(record); }
        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }
        @Override public AuditExportPage exportPage(AuditExportQuery query) {
            lastExportQuery = query;
            return exportPage;
        }
    }
}
