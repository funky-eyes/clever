from pathlib import Path

root = Path('.')


def replace_once(path: str, old: str, new: str) -> None:
    p = root / path
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f'{path}: anchor mismatch ({text.count(old)}): {old[:100]!r}')
    p.write_text(text.replace(old, new, 1))


(root / 'core/src/main/java/icu/funkye/clever/audit/AuditRecordFingerprint.java').write_text('''package icu.funkye.clever.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Stable v1 fingerprint over the immutable audit-row fields, independent of JSON rendering order. */
public final class AuditRecordFingerprint {
    private static final String VERSION = "clever.audit.record.fingerprint.v1";

    private AuditRecordFingerprint() { }

    public static String sha256(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
        string(digest, VERSION);
        string(digest, record.id());
        number(digest, record.timestamp());
        string(digest, record.correlationId());
        string(digest, record.action().name());
        string(digest, record.resourceType());
        string(digest, record.resourceId());
        string(digest, record.resourceName());
        string(digest, record.userId());
        string(digest, record.userEmail());
        string(digest, record.teamId());
        string(digest, record.clientIp());
        string(digest, record.userAgent());
        string(digest, record.requestPath());
        string(digest, record.requestMethod());
        string(digest, record.authMethod());
        string(digest, record.dataClassification());
        bool(digest, record.requiresReview());
        bool(digest, record.success());
        string(digest, record.errorMessage());
        string(digest, record.contextJson());
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void string(MessageDigest digest, String value) {
        if (value == null) {
            integer(digest, -1);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        integer(digest, bytes.length);
        digest.update(bytes);
    }

    private static void integer(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void number(MessageDigest digest, long value) {
        digest.update((byte) (value >>> 56));
        digest.update((byte) (value >>> 48));
        digest.update((byte) (value >>> 40));
        digest.update((byte) (value >>> 32));
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void bool(MessageDigest digest, boolean value) {
        digest.update((byte) (value ? 1 : 0));
    }
}
''')

# Store batch-read capability for receipt validation.
store_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java'
store = store_path.read_text()
store = store.replace(
    '''import java.util.List;
import java.util.Optional;
''',
    '''import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
''', 1)
anchor = '''    Optional<AuditRecord> get(String id) throws Exception;
    List<AuditRecord> search(AuditQuery query) throws Exception;
'''
replacement = '''    Optional<AuditRecord> get(String id) throws Exception;

    /** Bounded batch lookup used to validate archive acknowledgements without widening read API semantics. */
    default Map<String, AuditRecord> getAll(List<String> ids) throws Exception {
        if (ids == null || ids.size() > 500) throw new IllegalArgumentException("audit id batch must contain at most 500 items");
        Map<String, AuditRecord> result = new LinkedHashMap<>();
        for (String id : ids) get(id).ifPresent(record -> result.put(record.id(), record));
        return Map.copyOf(result);
    }

    List<AuditRecord> search(AuditQuery query) throws Exception;
'''
if store.count(anchor) != 1:
    raise SystemExit('AuditTrailStore batch get anchor mismatch')
store_path.write_text(store.replace(anchor, replacement, 1))

jdbc_path = root / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java'
jdbc = jdbc_path.read_text()
insert_anchor = '''    @Override
    public List<AuditRecord> search(AuditQuery query) throws Exception {
'''
method = '''    @Override
    public Map<String, AuditRecord> getAll(List<String> ids) throws Exception {
        if (ids == null || ids.size() > 500) throw new IllegalArgumentException("audit id batch must contain at most 500 items");
        if (ids.isEmpty()) return Map.of();
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        for (String id : ids) {
            if (id == null || id.isBlank() || id.trim().length() > 64) {
                throw new IllegalArgumentException("audit id must be between 1 and 64 characters");
            }
            unique.add(id.trim());
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(unique.size(), "?"));
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT " + SELECT_COLUMNS + " FROM clever_audit_trail WHERE id IN (" + placeholders + ")")) {
            int i = 1;
            for (String id : unique) statement.setString(i++, id);
            try (ResultSet result = statement.executeQuery()) {
                Map<String, AuditRecord> records = new LinkedHashMap<>();
                while (result.next()) {
                    AuditRecord record = read(result);
                    records.put(record.id(), record);
                }
                return Map.copyOf(records);
            }
        }
    }

'''
if jdbc.count(insert_anchor) != 1:
    raise SystemExit('JdbcAuditTrailStore batch get anchor mismatch')
jdbc_path.write_text(jdbc.replace(insert_anchor, method + insert_anchor, 1))

api_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditApi.java'
api = api_path.read_text()
api = api.replace(
    '''import java.util.Locale;
import java.util.Objects;
import java.util.function.LongSupplier;
''',
    '''import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
''', 1)
api = api.replace(
    '''        router.get("/audit", ApiSecurity.permission(auth, "audit.read", this::search));
        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));
        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));
''',
    '''        router.get("/audit", ApiSecurity.permission(auth, "audit.read", this::search));
        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));
        router.post("/audit/archive/receipts",
                ApiSecurity.permission(auth, "audit.archive.ack", this::acknowledgeArchiveReceipts));
        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));
''', 1)
api = api.replace(
    '''            ArrayNode items = JSON.createArrayNode();
            for (AuditRecord record : page.items()) items.add(json(record));
''',
    '''            ArrayNode items = JSON.createArrayNode();
            for (AuditRecord record : page.items()) {
                ObjectNode item = json(record);
                item.put("content_sha256", AuditRecordFingerprint.sha256(record));
                items.add(item);
            }
''', 1)
search_anchor = '''    private GatewayResponse search(GatewayRequest request) throws Exception {
'''
ack_method = '''    GatewayResponse acknowledgeArchiveReceipts(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String destination = AuditArchiveReceipt.normalizeDestination(requiredText(body, "destination"));
        JsonNode itemsNode = body.get("items");
        if (itemsNode == null || !itemsNode.isArray() || itemsNode.isEmpty() || itemsNode.size() > 500) {
            throw new IllegalArgumentException("items must be an array containing between 1 and 500 receipts");
        }

        List<AuditArchiveReceipt> seeds = new ArrayList<>(itemsNode.size());
        List<String> auditIds = new ArrayList<>(itemsNode.size());
        Set<String> seen = new HashSet<>();
        for (JsonNode node : itemsNode) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("each receipt must be an object");
            String auditId = requiredText(node, "audit_id");
            String hash = requiredText(node, "content_sha256");
            String archiveRef = nullableText(node, "archive_ref");
            AuditArchiveReceipt seed = new AuditArchiveReceipt(destination, auditId, hash, archiveRef, 0L);
            if (!seen.add(seed.auditId())) throw new IllegalArgumentException("duplicate audit_id in receipt batch: " + seed.auditId());
            seeds.add(seed);
            auditIds.add(seed.auditId());
        }

        Map<String, AuditRecord> records = store.getAll(auditIds);
        if (records.size() != seeds.size()) {
            return ApiSecurity.error(404, "One or more audit records were not found");
        }
        for (AuditArchiveReceipt seed : seeds) {
            AuditRecord record = records.get(seed.auditId());
            if (record == null) return ApiSecurity.error(404, "One or more audit records were not found");
            if (!seed.contentSha256().equals(AuditRecordFingerprint.sha256(record))) {
                return ApiSecurity.error(409, "content_sha256 does not match the current audit record");
            }
        }

        long archivedAt = clock.getAsLong();
        List<AuditArchiveReceipt> receipts = new ArrayList<>(seeds.size());
        for (AuditArchiveReceipt seed : seeds) {
            receipts.add(new AuditArchiveReceipt(
                    seed.destination(), seed.auditId(), seed.contentSha256(), seed.archiveRef(), archivedAt));
        }

        ObjectNode auditContext = AuditTrailService.context();
        auditContext.put("destination", destination);
        auditContext.put("requested_count", receipts.size());
        try {
            AuditArchiveReceiptWriteResult result = store.acknowledgeArchiveReceipts(receipts);
            auditContext.put("acknowledged_count", result.acknowledged());
            auditContext.put("existing_count", result.existing());
            audit.log(request, AuditAction.UPDATE, "audit_archive_receipt", null, destination,
                    true, null, auditContext);
            ObjectNode response = JSON.createObjectNode();
            response.put("destination", destination);
            response.put("acknowledged", result.acknowledged());
            response.put("existing", result.existing());
            response.put("total", result.total());
            return GatewayResponse.json(200, response.toString());
        } catch (Exception e) {
            auditContext.put("error_type", e.getClass().getSimpleName());
            audit.log(request, AuditAction.UPDATE, "audit_archive_receipt", null, destination,
                    false, "Archive receipt acknowledgement failed", auditContext);
            throw e;
        }
    }

'''
if api.count(search_anchor) != 1:
    raise SystemExit('AuditApi ack insertion anchor mismatch')
api = api.replace(search_anchor, ack_method + search_anchor, 1)
helper_anchor = '''    private static void put(ObjectNode node, String name, String value) {
'''
helpers = '''    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) body;
    }

    private static String requiredText(JsonNode body, String field) {
        String value = nullableText(body, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String nullableText(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return value.asText();
    }

'''
if api.count(helper_anchor) != 1:
    raise SystemExit('AuditApi helper anchor mismatch')
api_path.write_text(api.replace(helper_anchor, helpers + helper_anchor, 1))

(root / 'core/src/test/java/icu/funkye/clever/audit/AuditRecordFingerprintTest.java').write_text('''package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AuditRecordFingerprintTest {
    @Test
    void fingerprintHasAStableV1GoldenValue() {
        AuditRecord record = record("a1", 200L, "{\\"safe\\":true}");
        assertThat(AuditRecordFingerprint.sha256(record))
                .isEqualTo("1da2e9f93ea247f69a8ddbc5a9bb3f065279e7603768de7c1732aef1d113e5fe");
    }

    @Test
    void fingerprintChangesWhenImmutableRecordContentChanges() {
        assertThat(AuditRecordFingerprint.sha256(record("a1", 200L, "{\\"safe\\":true}")))
                .isNotEqualTo(AuditRecordFingerprint.sha256(record("a1", 201L, "{\\"safe\\":true}")))
                .isNotEqualTo(AuditRecordFingerprint.sha256(record("a1", 200L, "{\\"safe\\":false}")));
    }

    private static AuditRecord record(String id, long timestamp, String context) {
        return new AuditRecord(id, timestamp, "corr-" + id, AuditAction.UPDATE,
                "gateway", "g-" + id, "gateway-" + id, "u1", "u1@example.test", null,
                "127.0.0.1", "test", "/gateways/g-" + id, "PUT", "session",
                "restricted", false, true, null, context);
    }
}
''')

# Extend AuditApi contract tests with export fingerprint and receipt ack validation.
test_path = root / 'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java'
test = test_path.read_text()
test = test.replace(
    '''import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
''',
    '''import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
''', 1)
test = test.replace(
    '''        assertThat(body.path("count").asInt()).isEqualTo(2);
        assertThat(body.path("has_more").asBoolean()).isTrue();
''',
    '''        assertThat(body.path("count").asInt()).isEqualTo(2);
        assertThat(body.path("items").get(0).path("content_sha256").asText())
                .isEqualTo(AuditRecordFingerprint.sha256(record("a1", 200)));
        assertThat(body.path("has_more").asBoolean()).isTrue();
''', 1)
insert_anchor = '''    @Test
    void registersTheExactExportRouteBeforeTheAuditIdRoute() {
'''
new_tests = '''    @Test
    void acknowledgesOnlyReceiptsMatchingTheCurrentAuditFingerprint() throws Exception {
        ReceiptStore store = new ReceiptStore(List.of(record("a1", 200), record("a2", 300)));
        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 5_000L);
        ObjectNode body = JSON.createObjectNode();
        body.put("destination", "compliance-primary");
        ArrayNode items = body.putArray("items");
        items.addObject().put("audit_id", "a1")
                .put("content_sha256", AuditRecordFingerprint.sha256(record("a1", 200)))
                .put("archive_ref", "objects/a1");
        items.addObject().put("audit_id", "a2")
                .put("content_sha256", AuditRecordFingerprint.sha256(record("a2", 300)));

        GatewayResponse response = api.acknowledgeArchiveReceipts(post(body));
        JsonNode responseBody = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(responseBody.path("destination").asText()).isEqualTo("compliance-primary");
        assertThat(responseBody.path("acknowledged").asInt()).isEqualTo(2);
        assertThat(responseBody.path("existing").asInt()).isZero();
        assertThat(store.receipts).hasSize(2);
        assertThat(store.receipts).allMatch(receipt -> receipt.archivedAt() == 5_000L);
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

'''
if test.count(insert_anchor) != 1:
    raise SystemExit('AuditApiTest archive ack insertion anchor mismatch')
test = test.replace(insert_anchor, new_tests + insert_anchor, 1)
request_anchor = '''    private static GatewayRequest request(String query) {
        return new GatewayRequest("GET", "/audit/export", query, Map.of(), new byte[0], null)
                .withPrincipal(Principal.bootstrap());
    }
'''
request_new = '''    private static GatewayRequest request(String query) {
        return new GatewayRequest("GET", "/audit/export", query, Map.of(), new byte[0], null)
                .withPrincipal(Principal.bootstrap());
    }

    private static GatewayRequest post(ObjectNode body) throws Exception {
        return new GatewayRequest("POST", "/audit/archive/receipts", null, Map.of(),
                JSON.writeValueAsBytes(body), null).withPrincipal(Principal.bootstrap());
    }
'''
if test.count(request_anchor) != 1:
    raise SystemExit('AuditApiTest request helper anchor mismatch')
test = test.replace(request_anchor, request_new, 1)
class_anchor = '''    private static final class RecordingStore implements AuditTrailStore {
'''
receipt_store = '''    private static final class ReceiptStore implements AuditTrailStore {
        private final Map<String, AuditRecord> records = new LinkedHashMap<>();
        private final List<AuditRecord> appended = new ArrayList<>();
        private final List<AuditArchiveReceipt> receipts = new ArrayList<>();

        private ReceiptStore(List<AuditRecord> seedRecords) {
            for (AuditRecord record : seedRecords) records.put(record.id(), record);
        }

        @Override public void append(AuditRecord record) { appended.add(record); }
        @Override public Optional<AuditRecord> get(String id) { return Optional.ofNullable(records.get(id)); }
        @Override public Map<String, AuditRecord> getAll(List<String> ids) {
            Map<String, AuditRecord> found = new LinkedHashMap<>();
            for (String id : ids) {
                AuditRecord record = records.get(id);
                if (record != null) found.put(id, record);
            }
            return Map.copyOf(found);
        }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }
        @Override public AuditArchiveReceiptWriteResult acknowledgeArchiveReceipts(List<AuditArchiveReceipt> values) {
            receipts.addAll(values);
            return new AuditArchiveReceiptWriteResult(values.size(), 0);
        }
    }

'''
if test.count(class_anchor) != 1:
    raise SystemExit('AuditApiTest RecordingStore anchor mismatch')
test_path.write_text(test.replace(class_anchor, receipt_store + class_anchor, 1))
