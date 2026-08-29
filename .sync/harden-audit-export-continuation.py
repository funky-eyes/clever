from pathlib import Path

root = Path('.')
api_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditApi.java'
api = api_path.read_text()

old = '''    GatewayResponse export(GatewayRequest request) throws Exception {
        long requestStartedAt = clock.getAsLong();
        Long requestedTo = number(request.queryParam("to"), "to");
        long snapshotTo = requestedTo == null ? Math.max(0L, requestStartedAt - 1L) : requestedTo;
        if (snapshotTo >= requestStartedAt) {
            throw new IllegalArgumentException("to must be earlier than the export request start");
        }
        AuditExportQuery query = new AuditExportQuery(
                trim(request.queryParam("user_id")),
                action(request.queryParam("action")),
                trim(request.queryParam("resource_type")),
                trim(request.queryParam("resource_id")),
                bool(request.queryParam("success")),
                number(request.queryParam("from"), "from"),
                snapshotTo,
                number(request.queryParam("after_timestamp"), "after_timestamp"),
                trim(request.queryParam("after_id")),
                boundedInt(request.queryParam("limit"), "limit", 250, 1, 500));

        ObjectNode auditContext = AuditTrailService.context();
'''
new = '''    GatewayResponse export(GatewayRequest request) throws Exception {
        long requestStartedAt = clock.getAsLong();
        Long requestedTo = number(request.queryParam("to"), "to");
        Long afterTimestamp = number(request.queryParam("after_timestamp"), "after_timestamp");
        String afterId = trim(request.queryParam("after_id"));
        boolean continuation = afterTimestamp != null || afterId != null;
        if (continuation && requestedTo == null) {
            throw new IllegalArgumentException("to is required when continuing an audit export");
        }
        long snapshotTo = requestedTo == null ? Math.max(0L, requestStartedAt - 1L) : requestedTo;
        // Only a new export is constrained by this node's wall clock. A continuation must
        // accept the boundary returned by another replica even if clocks are temporarily skewed.
        if (!continuation && snapshotTo >= requestStartedAt) {
            throw new IllegalArgumentException("to must be earlier than the export request start");
        }
        AuditExportQuery query = new AuditExportQuery(
                trim(request.queryParam("user_id")),
                action(request.queryParam("action")),
                trim(request.queryParam("resource_type")),
                trim(request.queryParam("resource_id")),
                bool(request.queryParam("success")),
                number(request.queryParam("from"), "from"),
                snapshotTo,
                afterTimestamp,
                afterId,
                boundedInt(request.queryParam("limit"), "limit", 250, 1, 500));

        ObjectNode auditContext = AuditTrailService.context();
'''
if api.count(old) != 1:
    raise SystemExit('AuditApi continuation anchor mismatch')
api = api.replace(old, new, 1)
api = api.replace('''        auditContext.put("snapshot_to", query.toTimestamp());
        auditContext.put("limit", query.limit());
''', '''        auditContext.put("snapshot_to", query.toTimestamp());
        auditContext.put("limit", query.limit());
        auditContext.put("continuation", continuation);
''', 1)
api_path.write_text(api)

test_path = root / 'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java'
test = test_path.read_text()
anchor = '''    @Test
    void rejectsAnUpperBoundThatCouldIncludeTheCurrentExport() {
'''
addition = '''    @Test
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

'''
if test.count(anchor) != 1:
    raise SystemExit('AuditApiTest insertion anchor mismatch')
test_path.write_text(test.replace(anchor, addition + anchor, 1))
