from pathlib import Path

root = Path('.')

def require_replace(path, old, new, count=1):
    p = root / path
    text = p.read_text()
    actual = text.count(old)
    if actual != count:
        raise SystemExit(f'{path}: expected {count} occurrences, found {actual}')
    p.write_text(text.replace(old, new, count))

(root / 'core/src/main/java/icu/funkye/clever/audit/AuditExportQuery.java').write_text('''package icu.funkye.clever.audit;

/** Stable oldest-first keyset query for bounded compliance-audit export pages. */
public record AuditExportQuery(
        String userId,
        AuditAction action,
        String resourceType,
        String resourceId,
        Boolean success,
        Long fromTimestamp,
        long toTimestamp,
        Long afterTimestamp,
        String afterId,
        int limit) {

    public AuditExportQuery {
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("limit must be between 1 and 500");
        if (toTimestamp < 0) throw new IllegalArgumentException("to must be non-negative");
        if (fromTimestamp != null && fromTimestamp < 0) throw new IllegalArgumentException("from must be non-negative");
        if (fromTimestamp != null && fromTimestamp > toTimestamp) {
            throw new IllegalArgumentException("from must not be greater than to");
        }

        userId = blankToNull(userId);
        resourceType = blankToNull(resourceType);
        resourceId = blankToNull(resourceId);
        String cursorId = blankToNull(afterId);
        if ((afterTimestamp == null) != (cursorId == null)) {
            throw new IllegalArgumentException("after_timestamp and after_id must be provided together");
        }
        if (afterTimestamp != null) {
            if (afterTimestamp < 0) throw new IllegalArgumentException("after_timestamp must be non-negative");
            if (afterTimestamp > toTimestamp) {
                throw new IllegalArgumentException("after_timestamp must not be greater than to");
            }
            if (fromTimestamp != null && afterTimestamp < fromTimestamp) {
                throw new IllegalArgumentException("after_timestamp must not be less than from");
            }
            if (cursorId.length() > 64) throw new IllegalArgumentException("after_id must not exceed 64 characters");
        }
        afterId = cursorId;
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
''')

(root / 'core/src/main/java/icu/funkye/clever/audit/AuditExportPage.java').write_text('''package icu.funkye.clever.audit;

import java.util.List;

/** One bounded archival/export page plus an optional keyset continuation. */
public record AuditExportPage(List<AuditRecord> items, boolean hasMore) {
    public AuditExportPage {
        items = List.copyOf(items);
        if (items.size() > 500) throw new IllegalArgumentException("Audit export page exceeds 500 records");
        if (hasMore && items.isEmpty()) throw new IllegalArgumentException("hasMore requires at least one item");
    }

    public Long nextAfterTimestamp() {
        return hasMore ? items.get(items.size() - 1).timestamp() : null;
    }

    public String nextAfterId() {
        return hasMore ? items.get(items.size() - 1).id() : null;
    }
}
''')

store_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java'
store = store_path.read_text()
needle = '    List<AuditRecord> search(AuditQuery query) throws Exception;\n\n    /**\n     * Retention-only destructive operation; normal audit mutation remains append-only.\n'
replacement = '''    List<AuditRecord> search(AuditQuery query) throws Exception;

    /** Stable, read-only oldest-first export page. Implementations must not mutate audit state. */
    default AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        throw new UnsupportedOperationException("Audit export is not supported by this store");
    }

    /**
     * Retention-only destructive operation; normal audit mutation remains append-only.
'''
if needle not in store:
    raise SystemExit('AuditTrailStore export insertion point not found')
store_path.write_text(store.replace(needle, replacement, 1))

jdbc_path = root / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java'
jdbc = jdbc_path.read_text()
jdbc = jdbc.replace('import icu.funkye.clever.audit.AuditAction;\n',
                    'import icu.funkye.clever.audit.AuditAction;\nimport icu.funkye.clever.audit.AuditExportPage;\nimport icu.funkye.clever.audit.AuditExportQuery;\n', 1)
insert_before = '    @Override\n    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {\n'
export_method = '''    @Override
    public AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM clever_audit_trail WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (query.userId() != null) { sql.append(" AND user_id=?"); params.add(query.userId()); }
        if (query.action() != null) { sql.append(" AND action=?"); params.add(query.action().name()); }
        if (query.resourceType() != null) { sql.append(" AND resource_type=?"); params.add(query.resourceType()); }
        if (query.resourceId() != null) { sql.append(" AND resource_id=?"); params.add(query.resourceId()); }
        if (query.success() != null) { sql.append(" AND success=?"); params.add(query.success()); }
        if (query.fromTimestamp() != null) { sql.append(" AND timestamp>=?"); params.add(query.fromTimestamp()); }
        sql.append(" AND timestamp<=?");
        params.add(query.toTimestamp());
        if (query.afterTimestamp() != null) {
            sql.append(" AND (timestamp>? OR (timestamp=? AND id>?))");
            params.add(query.afterTimestamp());
            params.add(query.afterTimestamp());
            params.add(query.afterId());
        }
        sql.append(" ORDER BY timestamp ASC,id ASC LIMIT ?");
        params.add(query.limit() + 1);

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) bind(statement, i + 1, params.get(i));
            try (ResultSet result = statement.executeQuery()) {
                List<AuditRecord> records = new ArrayList<>(query.limit() + 1);
                while (result.next()) records.add(read(result));
                boolean hasMore = records.size() > query.limit();
                if (hasMore) records.remove(records.size() - 1);
                return new AuditExportPage(records, hasMore);
            }
        }
    }

'''
if insert_before not in jdbc:
    raise SystemExit('JdbcAuditTrailStore export insertion point not found')
jdbc_path.write_text(jdbc.replace(insert_before, export_method + insert_before, 1))

api_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditApi.java'
api = api_path.read_text()
api = api.replace('    private final AuditTrailStore store;\n\n    public AuditApi(AuthService auth, AuditTrailStore store) {\n        this.auth = auth;\n        this.store = store;\n    }\n', '''    private final AuditTrailStore store;
    private final AuditTrailService audit;

    public AuditApi(AuthService auth, AuditTrailStore store, AuditTrailService audit) {
        this.auth = auth;
        this.store = store;
        this.audit = audit;
    }
''', 1)
api = api.replace('        router.get("/audit", ApiSecurity.permission(auth, "audit.read", this::search));\n        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));\n', '''        router.get("/audit", ApiSecurity.permission(auth, "audit.read", this::search));
        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));
        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));
''', 1)
search_needle = '    private GatewayResponse search(GatewayRequest request) throws Exception {\n'
export_method_api = '''    private GatewayResponse export(GatewayRequest request) throws Exception {
        long requestStartedAt = System.currentTimeMillis();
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
        if (query.fromTimestamp() != null) auditContext.put("from", query.fromTimestamp());
        auditContext.put("snapshot_to", query.toTimestamp());
        auditContext.put("limit", query.limit());
        try {
            AuditExportPage page = store.exportPage(query);
            ArrayNode items = JSON.createArrayNode();
            for (AuditRecord record : page.items()) items.add(json(record));
            ObjectNode response = JSON.createObjectNode();
            response.put("schema", "clever.audit.export.v1");
            response.put("order", "timestamp_asc_id_asc");
            response.put("snapshot_to", query.toTimestamp());
            response.set("items", items);
            response.put("count", items.size());
            response.put("limit", query.limit());
            response.put("has_more", page.hasMore());
            if (page.hasMore()) {
                ObjectNode next = response.putObject("next_cursor");
                next.put("to", query.toTimestamp());
                next.put("after_timestamp", page.nextAfterTimestamp());
                next.put("after_id", page.nextAfterId());
            } else {
                response.putNull("next_cursor");
            }
            auditContext.put("record_count", items.size());
            auditContext.put("has_more", page.hasMore());
            audit.log(request, AuditAction.EXPORT, "audit", null, "compliance-audit-export",
                    true, null, auditContext);
            return GatewayResponse.json(200, response.toString());
        } catch (Exception e) {
            auditContext.put("error_type", e.getClass().getSimpleName());
            audit.log(request, AuditAction.EXPORT, "audit", null, "compliance-audit-export",
                    false, "Audit export failed", auditContext);
            throw e;
        }
    }

'''
if search_needle not in api:
    raise SystemExit('AuditApi export insertion point not found')
api_path.write_text(api.replace(search_needle, export_method_api + search_needle, 1))

require_replace(
    'core/src/main/java/icu/funkye/clever/CleverApplication.java',
    '        new AuditApi(auth, auditStore).register(router);\n',
    '        new AuditApi(auth, auditStore, audit).register(router);\n')

(root / 'core/src/test/java/icu/funkye/clever/audit/AuditExportQueryTest.java').write_text('''package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AuditExportQueryTest {
    @Test
    void normalizesFiltersAndAcceptsPairedCursor() {
        AuditExportQuery query = new AuditExportQuery(
                " u1 ", AuditAction.UPDATE, " gateway ", " g1 ", true,
                100L, 500L, 200L, " a2 ", 250);
        assertThat(query.userId()).isEqualTo("u1");
        assertThat(query.resourceType()).isEqualTo("gateway");
        assertThat(query.resourceId()).isEqualTo("g1");
        assertThat(query.afterTimestamp()).isEqualTo(200L);
        assertThat(query.afterId()).isEqualTo("a2");
    }

    @Test
    void rejectsUnpairedOrOutOfRangeCursor() {
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, null, 500L, 200L, null, 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("provided together");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 100L, 500L, 600L, "a", 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("greater than to");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 300L, 500L, 200L, "a", 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("less than from");
    }

    @Test
    void rejectsUnboundedPageSizesAndInvalidRange() {
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, null, 500L, null, null, 501))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 1 and 500");
        assertThatThrownBy(() -> new AuditExportQuery(
                null, null, null, null, null, 600L, 500L, null, null, 250))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("from must not be greater than to");
    }
}
''')

test_path = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java'
test = test_path.read_text()
test = test.replace('import icu.funkye.clever.audit.AuditAction;\n',
                    'import icu.funkye.clever.audit.AuditAction;\nimport icu.funkye.clever.audit.AuditExportPage;\nimport icu.funkye.clever.audit.AuditExportQuery;\n', 1)
insert_test_before = '    @Test\n    void deletesOnlyTheOldestBoundedAuditBatch() throws Exception {\n'
new_test = '''    @Test
    void exportsStableOldestFirstPagesWithAKeysetCursor() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:audit-export-store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);

        store.append(record("e1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("e2", 100, AuditAction.UPDATE, "gateway", "g2", "u1", true));
        store.append(record("e3", 200, AuditAction.UPDATE, "server", "s1", "u2", false));
        store.append(record("e4", 300, AuditAction.DELETE, "gateway", "g3", "u1", true));
        store.append(record("e5", 400, AuditAction.CREATE, "gateway", "g4", "u1", true));

        AuditExportPage first = store.exportPage(new AuditExportQuery(
                null, null, null, null, null, 100L, 300L, null, null, 2));
        assertThat(first.items()).extracting(AuditRecord::id).containsExactly("e1", "e2");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextAfterTimestamp()).isEqualTo(100L);
        assertThat(first.nextAfterId()).isEqualTo("e2");

        AuditExportPage second = store.exportPage(new AuditExportQuery(
                null, null, null, null, null, 100L, 300L,
                first.nextAfterTimestamp(), first.nextAfterId(), 2));
        assertThat(second.items()).extracting(AuditRecord::id).containsExactly("e3", "e4");
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextAfterTimestamp()).isNull();
        assertThat(second.nextAfterId()).isNull();

        AuditExportPage filtered = store.exportPage(new AuditExportQuery(
                "u1", AuditAction.UPDATE, "gateway", null, true,
                null, 300L, null, null, 10));
        assertThat(filtered.items()).extracting(AuditRecord::id).containsExactly("e2");
    }

'''
if insert_test_before not in test:
    raise SystemExit('JdbcAuditTrailStoreTest insertion point not found')
test_path.write_text(test.replace(insert_test_before, new_test + insert_test_before, 1))
