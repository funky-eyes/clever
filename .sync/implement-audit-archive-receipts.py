from pathlib import Path

root = Path('.')


def replace_once(path, old, new):
    p = root / path
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'{path}: expected one anchor, found {count}')
    p.write_text(text.replace(old, new, 1))


def write(path, content):
    p = root / path
    if p.exists():
        raise SystemExit(f'{path}: already exists')
    p.write_text(content)


write('core/src/main/java/icu/funkye/clever/audit/AuditArchiveReceipt.java', '''package icu.funkye.clever.audit;

import java.util.Locale;

/** Durable evidence that one exact audit record was persisted to a named external archive destination. */
public record AuditArchiveReceipt(
        String destination,
        String auditId,
        String recordSha256,
        String archiveRef,
        long archivedAt,
        String acknowledgedBy) {

    public AuditArchiveReceipt {
        destination = required(destination, "destination", 128);
        if (!destination.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {
            throw new IllegalArgumentException("destination contains unsupported characters");
        }
        auditId = required(auditId, "auditId", 64);
        recordSha256 = required(recordSha256, "recordSha256", 64).toLowerCase(Locale.ROOT);
        if (!recordSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("recordSha256 must be a 64-character SHA-256 hex value");
        }
        archiveRef = optional(archiveRef, "archiveRef", 2048);
        if (archivedAt < 0) throw new IllegalArgumentException("archivedAt must be non-negative");
        acknowledgedBy = required(acknowledgedBy, "acknowledgedBy", 512);
    }

    private static String required(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) throw new IllegalArgumentException(name + " is too long");
        return trimmed;
    }

    private static String optional(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) throw new IllegalArgumentException(name + " is too long");
        return trimmed;
    }
}
''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditAction.java',
    '''    EXPORT,\n    IMPORT\n''',
    '''    EXPORT,\n    ARCHIVE,\n    IMPORT\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java',
    '''    /**\n     * Retention-only destructive operation; normal audit mutation remains append-only.\n''',
    '''    /** Persist an immutable archive receipt. Empty means the same destination/audit ID already has conflicting evidence. */\n    default Optional<AuditArchiveReceipt> acknowledgeArchive(AuditArchiveReceipt receipt) throws Exception {\n        throw new UnsupportedOperationException("Audit archive receipts are not supported by this store");\n    }\n\n    /** Read durable archive evidence even after the source audit row has been removed by retention. */\n    default Optional<AuditArchiveReceipt> findArchiveReceipt(String destination, String auditId) throws Exception {\n        throw new UnsupportedOperationException("Audit archive receipts are not supported by this store");\n    }\n\n    /**\n     * Archive-gated retention. Delete at most {@code limit} expired rows that have durable evidence for the\n     * required destination. Receipt rows themselves must survive source-row deletion.\n     */\n    default int deleteOlderThanArchived(long cutoffExclusive, int limit, String destination) throws Exception {\n        throw new UnsupportedOperationException("Archive-gated audit retention is not supported by this store");\n    }\n\n    /**\n     * Retention-only destructive operation; normal audit mutation remains append-only.\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''import java.util.Locale;\nimport java.util.Objects;\nimport java.util.function.LongSupplier;\n''',
    '''import java.nio.charset.StandardCharsets;\nimport java.security.MessageDigest;\nimport java.security.NoSuchAlgorithmException;\nimport java.util.HexFormat;\nimport java.util.Locale;\nimport java.util.Objects;\nimport java.util.Optional;\nimport java.util.function.LongSupplier;\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));\n        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));\n''',
    '''        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));\n        router.post("/audit/archive/ack", ApiSecurity.permission(auth, "audit.archive.ack", this::acknowledgeArchive));\n        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''            ArrayNode items = JSON.createArrayNode();\n            for (AuditRecord record : page.items()) items.add(json(record));\n''',
    '''            ArrayNode items = JSON.createArrayNode();\n            for (AuditRecord record : page.items()) {\n                ObjectNode item = json(record);\n                item.put("record_sha256", recordSha256(record));\n                items.add(item);\n            }\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''    private GatewayResponse search(GatewayRequest request) throws Exception {\n''',
    '''    GatewayResponse acknowledgeArchive(GatewayRequest request) throws Exception {\n        ObjectNode body = objectBody(request);\n        String destination = requiredText(body, "destination");\n        String auditId = requiredText(body, "audit_id");\n        String suppliedHash = requiredText(body, "record_sha256");\n        String archiveRef = optionalText(body, "archive_ref");\n        String acknowledgedBy = request.principal() == null ? null : request.principal().subject();\n        if (acknowledgedBy == null || acknowledgedBy.isBlank()) {\n            throw new SecurityException("Authenticated principal required");\n        }\n\n        AuditArchiveReceipt candidate = new AuditArchiveReceipt(\n                destination, auditId, suppliedHash, archiveRef, clock.getAsLong(), acknowledgedBy);\n        ObjectNode context = AuditTrailService.context();\n        context.put("destination", candidate.destination());\n        context.put("record_sha256", candidate.recordSha256());\n\n        AuditRecord record = store.get(candidate.auditId()).orElse(null);\n        if (record == null) {\n            audit.log(request, AuditAction.ARCHIVE, "audit", candidate.auditId(), "compliance-audit-archive",\n                    false, "Audit archive acknowledgment failed", context);\n            return ApiSecurity.error(404, "Audit record not found");\n        }\n        String expectedHash = recordSha256(record);\n        if (!expectedHash.equals(candidate.recordSha256())) {\n            audit.log(request, AuditAction.ARCHIVE, "audit", candidate.auditId(), "compliance-audit-archive",\n                    false, "Audit archive hash mismatch", context);\n            return ApiSecurity.error(409, "record_sha256 does not match the current audit export projection");\n        }\n\n        try {\n            Optional<AuditArchiveReceipt> acknowledged = store.acknowledgeArchive(candidate);\n            if (acknowledged.isEmpty()) {\n                audit.log(request, AuditAction.ARCHIVE, "audit", candidate.auditId(), "compliance-audit-archive",\n                        false, "Conflicting audit archive receipt", context);\n                return ApiSecurity.error(409, "Conflicting archive receipt already exists");\n            }\n            AuditArchiveReceipt receipt = acknowledged.orElseThrow();\n            audit.log(request, AuditAction.ARCHIVE, "audit", candidate.auditId(), "compliance-audit-archive",\n                    true, null, context);\n            return GatewayResponse.json(200, receiptJson(receipt).toString());\n        } catch (Exception e) {\n            context.put("error_type", e.getClass().getSimpleName());\n            audit.log(request, AuditAction.ARCHIVE, "audit", candidate.auditId(), "compliance-audit-archive",\n                    false, "Audit archive acknowledgment failed", context);\n            throw e;\n        }\n    }\n\n    private GatewayResponse search(GatewayRequest request) throws Exception {\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''    private static void put(ObjectNode node, String name, String value) {\n        if (value == null) node.putNull(name); else node.put(name, value);\n    }\n\n    private static AuditAction action(String value) {\n''',
    '''    static String recordSha256(AuditRecord record) {\n        try {\n            byte[] bytes = json(record).toString().getBytes(StandardCharsets.UTF_8);\n            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));\n        } catch (NoSuchAlgorithmException e) {\n            throw new IllegalStateException("SHA-256 is unavailable", e);\n        }\n    }\n\n    private static ObjectNode receiptJson(AuditArchiveReceipt receipt) {\n        ObjectNode node = JSON.createObjectNode();\n        node.put("destination", receipt.destination());\n        node.put("audit_id", receipt.auditId());\n        node.put("record_sha256", receipt.recordSha256());\n        put(node, "archive_ref", receipt.archiveRef());\n        node.put("archived_at", receipt.archivedAt());\n        node.put("acknowledged_by", receipt.acknowledgedBy());\n        return node;\n    }\n\n    private static ObjectNode objectBody(GatewayRequest request) throws Exception {\n        JsonNode body = JSON.readTree(request.body());\n        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");\n        return (ObjectNode) body;\n    }\n\n    private static String requiredText(JsonNode body, String field) {\n        String value = optionalText(body, field);\n        if (value == null) throw new IllegalArgumentException(field + " is required");\n        return value;\n    }\n\n    private static String optionalText(JsonNode body, String field) {\n        JsonNode value = body.get(field);\n        if (value == null || value.isNull()) return null;\n        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");\n        return trim(value.asText());\n    }\n\n    private static void put(ObjectNode node, String name, String value) {\n        if (value == null) node.putNull(name); else node.put(name, value);\n    }\n\n    private static AuditAction action(String value) {\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditApi.java',
    '''            throw new IllegalArgumentException("action must be one of create,read,update,delete,execute,access,export,import");\n''',
    '''            throw new IllegalArgumentException("action must be one of create,read,update,delete,execute,access,export,archive,import");\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java',
    '''        Duration interval,\n        int batchSize,\n        int maxBatchesPerRun) {\n''',
    '''        Duration interval,\n        int batchSize,\n        int maxBatchesPerRun,\n        String archiveDestination) {\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java',
    '''    private static final Duration MAX_INTERVAL = Duration.ofDays(1);\n\n    public AuditRetentionSettings {\n''',
    '''    private static final Duration MAX_INTERVAL = Duration.ofDays(1);\n\n    public AuditRetentionSettings(boolean enabled, Duration retention, Duration interval, int batchSize, int maxBatchesPerRun) {\n        this(enabled, retention, interval, batchSize, maxBatchesPerRun, null);\n    }\n\n    public AuditRetentionSettings {\n        archiveDestination = normalizeDestination(archiveDestination);\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java',
    '''        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);\n        return new AuditRetentionSettings(true, Duration.ofDays(days), Duration.ofSeconds(intervalSeconds),\n                batchSize, maxBatches);\n''',
    '''        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);\n        String archiveDestination = normalizeDestination(env.get("CLEVER_AUDIT_RETENTION_REQUIRE_ARCHIVE_DESTINATION"));\n        return new AuditRetentionSettings(true, Duration.ofDays(days), Duration.ofSeconds(intervalSeconds),\n                batchSize, maxBatches, archiveDestination);\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java',
    '''        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20);\n''',
    '''        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20, null);\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java',
    '''    private static int integer(Map<String, String> env, String name, int fallback) {\n''',
    '''    private static String normalizeDestination(String value) {\n        String destination = nonBlank(value);\n        if (destination == null) return null;\n        if (destination.length() > 128 || !destination.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) {\n            throw new IllegalArgumentException(\n                    "CLEVER_AUDIT_RETENTION_REQUIRE_ARCHIVE_DESTINATION must be a safe destination identifier");\n        }\n        return destination;\n    }\n\n    private static int integer(Map<String, String> env, String name, int fallback) {\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java',
    '''            int deleted = store.deleteOlderThan(cutoff, settings.batchSize());\n''',
    '''            int deleted = settings.archiveDestination() == null\n                    ? store.deleteOlderThan(cutoff, settings.batchSize())\n                    : store.deleteOlderThanArchived(cutoff, settings.batchSize(), settings.archiveDestination());\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java',
    '''        LOG.info("Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}",\n                settings.retention(), settings.interval(), settings.batchSize(), settings.maxBatchesPerRun());\n''',
    '''        LOG.info("Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}, archiveGate={}",\n                settings.retention(), settings.interval(), settings.batchSize(), settings.maxBatchesPerRun(),\n                settings.archiveDestination() == null ? "disabled" : settings.archiveDestination());\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java',
    '''import icu.funkye.clever.audit.AuditAction;\n''',
    '''import icu.funkye.clever.audit.AuditAction;\nimport icu.funkye.clever.audit.AuditArchiveReceipt;\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java',
    '''import java.sql.ResultSet;\nimport java.util.ArrayList;\nimport java.util.List;\nimport java.util.Optional;\n''',
    '''import java.sql.ResultSet;\nimport java.sql.SQLException;\nimport java.util.ArrayList;\nimport java.util.List;\nimport java.util.Objects;\nimport java.util.Optional;\n''')

old_delete = '''    @Override\n    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {\n        if (cutoffExclusive < 0) throw new IllegalArgumentException("cutoffExclusive must be >= 0");\n        if (limit <= 0 || limit > 5000) throw new IllegalArgumentException("limit must be between 1 and 5000");\n        try (Connection connection = dataSource.getConnection()) {\n            boolean originalAutoCommit = connection.getAutoCommit();\n            if (originalAutoCommit) connection.setAutoCommit(false);\n            try {\n                List<String> ids = new ArrayList<>(limit);\n                try (PreparedStatement select = connection.prepareStatement(\n                        "SELECT id FROM clever_audit_trail WHERE timestamp<? ORDER BY timestamp ASC,id ASC LIMIT ?")) {\n                    select.setLong(1, cutoffExclusive);\n                    select.setInt(2, limit);\n                    try (ResultSet rows = select.executeQuery()) {\n                        while (rows.next()) ids.add(rows.getString(1));\n                    }\n                }\n                if (ids.isEmpty()) {\n                    connection.commit();\n                    return 0;\n                }\n                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));\n                String deleteSql = "DELETE FROM clever_audit_trail WHERE timestamp<? AND id IN (" + placeholders + ")";\n                int deleted;\n                try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {\n                    delete.setLong(1, cutoffExclusive);\n                    for (int i = 0; i < ids.size(); i++) delete.setString(i + 2, ids.get(i));\n                    deleted = delete.executeUpdate();\n                }\n                connection.commit();\n                return deleted;\n            } catch (Exception e) {\n                try {\n                    connection.rollback();\n                } catch (Exception rollbackFailure) {\n                    e.addSuppressed(rollbackFailure);\n                }\n                throw e;\n            } finally {\n                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);\n            }\n        }\n    }\n'''

new_delete = '''    @Override\n    public Optional<AuditArchiveReceipt> acknowledgeArchive(AuditArchiveReceipt receipt) throws Exception {\n        Objects.requireNonNull(receipt, "receipt");\n        try (Connection connection = dataSource.getConnection()) {\n            boolean originalAutoCommit = connection.getAutoCommit();\n            if (originalAutoCommit) connection.setAutoCommit(false);\n            try {\n                Optional<AuditArchiveReceipt> existing = findArchiveReceipt(connection, receipt.destination(), receipt.auditId());\n                if (existing.isPresent()) {\n                    connection.commit();\n                    return compatible(existing.orElseThrow(), receipt) ? existing : Optional.empty();\n                }\n                try (PreparedStatement insert = connection.prepareStatement("""\n                        INSERT INTO clever_audit_archive_receipt(\n                          destination,audit_id,record_sha256,archive_ref,archived_at,acknowledged_by\n                        ) VALUES (?,?,?,?,?,?)\n                        """)) {\n                    insert.setString(1, receipt.destination());\n                    insert.setString(2, receipt.auditId());\n                    insert.setString(3, receipt.recordSha256());\n                    insert.setString(4, receipt.archiveRef());\n                    insert.setLong(5, receipt.archivedAt());\n                    insert.setString(6, receipt.acknowledgedBy());\n                    insert.executeUpdate();\n                } catch (SQLException insertFailure) {\n                    connection.rollback();\n                    Optional<AuditArchiveReceipt> winner = findArchiveReceipt(\n                            connection, receipt.destination(), receipt.auditId());\n                    if (winner.isPresent()) return compatible(winner.orElseThrow(), receipt) ? winner : Optional.empty();\n                    throw insertFailure;\n                }\n                connection.commit();\n                return Optional.of(receipt);\n            } catch (Exception e) {\n                try {\n                    connection.rollback();\n                } catch (Exception rollbackFailure) {\n                    e.addSuppressed(rollbackFailure);\n                }\n                throw e;\n            } finally {\n                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);\n            }\n        }\n    }\n\n    @Override\n    public Optional<AuditArchiveReceipt> findArchiveReceipt(String destination, String auditId) throws Exception {\n        if (destination == null || destination.isBlank() || auditId == null || auditId.isBlank()) return Optional.empty();\n        try (Connection connection = dataSource.getConnection()) {\n            return findArchiveReceipt(connection, destination.trim(), auditId.trim());\n        }\n    }\n\n    @Override\n    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {\n        return deleteOlderThanInternal(cutoffExclusive, limit, null);\n    }\n\n    @Override\n    public int deleteOlderThanArchived(long cutoffExclusive, int limit, String destination) throws Exception {\n        if (destination == null || destination.isBlank()) throw new IllegalArgumentException("destination is required");\n        return deleteOlderThanInternal(cutoffExclusive, limit, destination.trim());\n    }\n\n    private int deleteOlderThanInternal(long cutoffExclusive, int limit, String archiveDestination) throws Exception {\n        if (cutoffExclusive < 0) throw new IllegalArgumentException("cutoffExclusive must be >= 0");\n        if (limit <= 0 || limit > 5000) throw new IllegalArgumentException("limit must be between 1 and 5000");\n        try (Connection connection = dataSource.getConnection()) {\n            boolean originalAutoCommit = connection.getAutoCommit();\n            if (originalAutoCommit) connection.setAutoCommit(false);\n            try {\n                List<String> ids = new ArrayList<>(limit);\n                String selectSql = archiveDestination == null\n                        ? "SELECT id FROM clever_audit_trail WHERE timestamp<? ORDER BY timestamp ASC,id ASC LIMIT ?"\n                        : "SELECT a.id FROM clever_audit_trail a WHERE a.timestamp<? AND EXISTS ("\n                                + "SELECT 1 FROM clever_audit_archive_receipt r WHERE r.destination=? AND r.audit_id=a.id) "\n                                + "ORDER BY a.timestamp ASC,a.id ASC LIMIT ?";\n                try (PreparedStatement select = connection.prepareStatement(selectSql)) {\n                    select.setLong(1, cutoffExclusive);\n                    int limitIndex;\n                    if (archiveDestination == null) {\n                        limitIndex = 2;\n                    } else {\n                        select.setString(2, archiveDestination);\n                        limitIndex = 3;\n                    }\n                    select.setInt(limitIndex, limit);\n                    try (ResultSet rows = select.executeQuery()) {\n                        while (rows.next()) ids.add(rows.getString(1));\n                    }\n                }\n                if (ids.isEmpty()) {\n                    connection.commit();\n                    return 0;\n                }\n                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));\n                String deleteSql = "DELETE FROM clever_audit_trail WHERE timestamp<? AND id IN (" + placeholders + ")";\n                int deleted;\n                try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {\n                    delete.setLong(1, cutoffExclusive);\n                    for (int i = 0; i < ids.size(); i++) delete.setString(i + 2, ids.get(i));\n                    deleted = delete.executeUpdate();\n                }\n                connection.commit();\n                return deleted;\n            } catch (Exception e) {\n                try {\n                    connection.rollback();\n                } catch (Exception rollbackFailure) {\n                    e.addSuppressed(rollbackFailure);\n                }\n                throw e;\n            } finally {\n                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);\n            }\n        }\n    }\n\n    private static Optional<AuditArchiveReceipt> findArchiveReceipt(\n            Connection connection, String destination, String auditId) throws Exception {\n        try (PreparedStatement statement = connection.prepareStatement("""\n                SELECT destination,audit_id,record_sha256,archive_ref,archived_at,acknowledged_by\n                FROM clever_audit_archive_receipt WHERE destination=? AND audit_id=?\n                """)) {\n            statement.setString(1, destination);\n            statement.setString(2, auditId);\n            try (ResultSet result = statement.executeQuery()) {\n                if (!result.next()) return Optional.empty();\n                return Optional.of(new AuditArchiveReceipt(\n                        result.getString("destination"), result.getString("audit_id"),\n                        result.getString("record_sha256"), result.getString("archive_ref"),\n                        result.getLong("archived_at"), result.getString("acknowledged_by")));\n            }\n        }\n    }\n\n    private static boolean compatible(AuditArchiveReceipt existing, AuditArchiveReceipt requested) {\n        return existing.recordSha256().equals(requested.recordSha256())\n                && Objects.equals(existing.archiveRef(), requested.archiveRef());\n    }\n'''
replace_once('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java', old_delete, new_delete)

replace_once(
    'core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java',
    '''                        new JdbcMigration(4, "provider-neutral virtual server associations",\n                                JdbcSchemaMigrator.this::migrateProviderNeutralServerAssociations));\n''',
    '''                        new JdbcMigration(4, "provider-neutral virtual server associations",\n                                JdbcSchemaMigrator.this::migrateProviderNeutralServerAssociations),\n                        new JdbcMigration(5, "durable audit archive receipts",\n                                JdbcSchemaMigrator.this::createAuditArchiveReceiptTable));\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java',
    '''    private static void copyLegacyServerAssociations(Connection connection, String table, String column, String type)\n''',
    '''    private void createAuditArchiveReceiptTable(Connection connection) throws SQLException {\n        execute(connection, """\n                CREATE TABLE IF NOT EXISTS clever_audit_archive_receipt (\n                  destination VARCHAR(128) NOT NULL,\n                  audit_id VARCHAR(64) NOT NULL,\n                  record_sha256 CHAR(64) NOT NULL,\n                  archive_ref VARCHAR(2048),\n                  archived_at BIGINT NOT NULL,\n                  acknowledged_by VARCHAR(512) NOT NULL,\n                  PRIMARY KEY(destination,audit_id)\n                )\n                """);\n        ensureIndex(connection, "idx_clever_audit_archive_audit", "clever_audit_archive_receipt", false, "audit_id");\n    }\n\n    private static void copyLegacyServerAssociations(Connection connection, String table, String column, String type)\n''')

# API tests: verify hashes and archive acknowledgment behavior.
replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java',
    '''        assertThat(body.path("count").asInt()).isEqualTo(2);\n        assertThat(body.path("has_more").asBoolean()).isTrue();\n''',
    '''        assertThat(body.path("count").asInt()).isEqualTo(2);\n        assertThat(body.path("items").get(0).path("record_sha256").asText()).hasSize(64);\n        assertThat(body.path("items").get(0).path("record_sha256").asText()).isEqualTo(AuditApi.recordSha256(record("a1", 200)));\n        assertThat(body.path("has_more").asBoolean()).isTrue();\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java',
    '''    @Test\n    void registersTheExactExportRouteBeforeTheAuditIdRoute() {\n''',
    '''    @Test\n    void acknowledgesOnlyTheExactExportedRecordHashAndAuditsTheReceipt() throws Exception {\n        AuditRecord record = record("a1", 200);\n        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(record), false));\n        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 5_000L);\n        String hash = AuditApi.recordSha256(record);\n\n        GatewayResponse response = api.acknowledgeArchive(archiveRequest(\n                "{\\\"destination\\\":\\\"s3-prod\\\",\\\"audit_id\\\":\\\"a1\\\",\\\"record_sha256\\\":\\\""\n                        + hash + "\\\",\\\"archive_ref\\\":\\\"bucket/a1.json\\\"}"));\n        JsonNode body = JSON.readTree(response.body());\n\n        assertThat(response.status()).isEqualTo(200);\n        assertThat(body.path("destination").asText()).isEqualTo("s3-prod");\n        assertThat(body.path("audit_id").asText()).isEqualTo("a1");\n        assertThat(body.path("record_sha256").asText()).isEqualTo(hash);\n        assertThat(store.archiveReceipt).isNotNull();\n        assertThat(store.archiveReceipt.archiveRef()).isEqualTo("bucket/a1.json");\n        assertThat(store.appended).hasSize(1);\n        assertThat(store.appended.getFirst().action()).isEqualTo(AuditAction.ARCHIVE);\n        assertThat(store.appended.getFirst().success()).isTrue();\n    }\n\n    @Test\n    void rejectsAnArchiveReceiptWhoseHashDoesNotMatchTheCurrentRecord() throws Exception {\n        RecordingStore store = new RecordingStore(new AuditExportPage(List.of(record("a1", 200)), false));\n        AuditApi api = new AuditApi(null, store, new AuditTrailService(store, null), () -> 5_000L);\n\n        GatewayResponse response = api.acknowledgeArchive(archiveRequest(\n                "{\\\"destination\\\":\\\"s3-prod\\\",\\\"audit_id\\\":\\\"a1\\\",\\\"record_sha256\\\":\\\""\n                        + "0".repeat(64) + "\\\"}"));\n\n        assertThat(response.status()).isEqualTo(409);\n        assertThat(store.archiveReceipt).isNull();\n        assertThat(store.appended).hasSize(1);\n        assertThat(store.appended.getFirst().action()).isEqualTo(AuditAction.ARCHIVE);\n        assertThat(store.appended.getFirst().success()).isFalse();\n    }\n\n    @Test\n    void registersTheExactExportRouteBeforeTheAuditIdRoute() {\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java',
    '''    private static AuditRecord record(String id, long timestamp) {\n''',
    '''    private static GatewayRequest archiveRequest(String body) {\n        return new GatewayRequest("POST", "/audit/archive/ack", null, Map.of(),\n                body.getBytes(StandardCharsets.UTF_8), null).withPrincipal(Principal.bootstrap());\n    }\n\n    private static AuditRecord record(String id, long timestamp) {\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java',
    '''        private AuditExportQuery lastExportQuery;\n''',
    '''        private AuditExportQuery lastExportQuery;\n        private AuditArchiveReceipt archiveReceipt;\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditApiTest.java',
    '''        @Override public void append(AuditRecord record) { appended.add(record); }\n        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }\n        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }\n        @Override public AuditExportPage exportPage(AuditExportQuery query) {\n''',
    '''        @Override public void append(AuditRecord record) { appended.add(record); }\n        @Override public Optional<AuditRecord> get(String id) {\n            return exportPage.items().stream().filter(record -> record.id().equals(id)).findFirst();\n        }\n        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }\n        @Override public Optional<AuditArchiveReceipt> acknowledgeArchive(AuditArchiveReceipt receipt) {\n            archiveReceipt = receipt;\n            return Optional.of(receipt);\n        }\n        @Override public AuditExportPage exportPage(AuditExportQuery query) {\n''')

# Retention settings and service tests.
replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java',
    '''        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);\n''',
    '''        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);\n        assertThat(settings.archiveDestination()).isNull();\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java',
    '''    @Test\n    void rejectsUnsafeRetentionAndWorkBounds() {\n''',
    '''    @Test\n    void parsesAnOptionalFailClosedArchiveGate() {\n        AuditRetentionSettings settings = AuditRetentionSettings.from(Map.of(\n                "CLEVER_AUDIT_RETENTION_DAYS", "90",\n                "CLEVER_AUDIT_RETENTION_REQUIRE_ARCHIVE_DESTINATION", "s3-compliance"));\n\n        assertThat(settings.enabled()).isTrue();\n        assertThat(settings.archiveDestination()).isEqualTo("s3-compliance");\n    }\n\n    @Test\n    void rejectsUnsafeRetentionAndWorkBounds() {\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java',
    '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(\n                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))\n                .isInstanceOf(IllegalArgumentException.class);\n''',
    '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(\n                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))\n                .isInstanceOf(IllegalArgumentException.class);\n        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(\n                "CLEVER_AUDIT_RETENTION_DAYS", "30",\n                "CLEVER_AUDIT_RETENTION_REQUIRE_ARCHIVE_DESTINATION", "not/a/safe/destination")))\n                .isInstanceOf(IllegalArgumentException.class);\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java',
    '''    @Test\n    void disabledRetentionPerformsNoStoreDeletes() throws Exception {\n''',
    '''    @Test\n    void usesArchiveGatedDeletionWhenADestinationIsRequired() throws Exception {\n        RecordingStore store = new RecordingStore(100, 20);\n        AuditRetentionSettings settings = new AuditRetentionSettings(\n                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 10, "s3-compliance");\n        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {\n            assertThat(service.runOnce()).isEqualTo(120);\n        }\n        assertThat(store.destinations).containsExactly("s3-compliance", "s3-compliance");\n        assertThat(store.ungatedCalls).isZero();\n    }\n\n    @Test\n    void disabledRetentionPerformsNoStoreDeletes() throws Exception {\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java',
    '''        private final List<Integer> limits = new ArrayList<>();\n''',
    '''        private final List<Integer> limits = new ArrayList<>();\n        private final List<String> destinations = new ArrayList<>();\n        private int ungatedCalls;\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java',
    '''        public int deleteOlderThan(long cutoffExclusive, int limit) {\n            cutoffs.add(cutoffExclusive);\n            limits.add(limit);\n            return next < responses.length ? responses[next++] : 0;\n        }\n''',
    '''        public int deleteOlderThan(long cutoffExclusive, int limit) {\n            ungatedCalls++;\n            cutoffs.add(cutoffExclusive);\n            limits.add(limit);\n            return next < responses.length ? responses[next++] : 0;\n        }\n\n        @Override\n        public int deleteOlderThanArchived(long cutoffExclusive, int limit, String destination) {\n            destinations.add(destination);\n            cutoffs.add(cutoffExclusive);\n            limits.add(limit);\n            return next < responses.length ? responses[next++] : 0;\n        }\n''')

# JDBC store tests.
replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java',
    '''import icu.funkye.clever.audit.AuditAction;\n''',
    '''import icu.funkye.clever.audit.AuditAction;\nimport icu.funkye.clever.audit.AuditArchiveReceipt;\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java',
    '''    private static AuditRecord record(String id, long timestamp, AuditAction action, String type,\n''',
    '''    @Test\n    void persistsImmutableArchiveReceiptsAndUsesThemToGateRetention() throws Exception {\n        DataSource ds = new DriverManagerDataSource(\n                "jdbc:h2:mem:audit-archive-store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");\n        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();\n        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);\n\n        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));\n        store.append(record("r2", 200, AuditAction.CREATE, "gateway", "g2", "u1", true));\n        store.append(record("r3", 300, AuditAction.CREATE, "gateway", "g3", "u1", true));\n        String hash1 = "a".repeat(64);\n        String hash3 = "b".repeat(64);\n        AuditArchiveReceipt first = new AuditArchiveReceipt(\n                "s3-prod", "r1", hash1, "bucket/r1.json", 1_000L, "archiver-a");\n        AuditArchiveReceipt third = new AuditArchiveReceipt(\n                "s3-prod", "r3", hash3, "bucket/r3.json", 1_100L, "archiver-a");\n\n        assertThat(store.acknowledgeArchive(first)).contains(first);\n        assertThat(store.acknowledgeArchive(new AuditArchiveReceipt(\n                "s3-prod", "r1", hash1, "bucket/r1.json", 2_000L, "archiver-b"))).contains(first);\n        assertThat(store.acknowledgeArchive(new AuditArchiveReceipt(\n                "s3-prod", "r1", hash1, "bucket/other.json", 2_000L, "archiver-b"))).isEmpty();\n        assertThat(store.acknowledgeArchive(third)).contains(third);\n\n        assertThat(store.deleteOlderThanArchived(350L, 10, "other-destination")).isZero();\n        assertThat(store.deleteOlderThanArchived(350L, 10, "s3-prod")).isEqualTo(2);\n        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))\n                .extracting(AuditRecord::id)\n                .containsExactly("r2");\n        assertThat(store.findArchiveReceipt("s3-prod", "r1")).contains(first);\n        assertThat(store.findArchiveReceipt("s3-prod", "r3")).contains(third);\n    }\n\n    private static AuditRecord record(String id, long timestamp, AuditAction action, String type,\n''')

# Schema migration tests.
replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''        assertProviderNeutralServerAssociation(ds);\n        assertMigrationHistory(ds);\n''',
    '''        assertProviderNeutralServerAssociation(ds);\n        assertAuditArchiveReceiptSchema(ds);\n        assertMigrationHistory(ds);\n''')
# Same anchor occurs twice; replace the remaining MySQL case.
replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''        assertProviderNeutralServerAssociation(ds);\n        assertMigrationHistory(ds);\n''',
    '''        assertProviderNeutralServerAssociation(ds);\n        assertAuditArchiveReceiptSchema(ds);\n        assertMigrationHistory(ds);\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(4);\n            assertThat(rs.next()).isFalse();\n''',
    '''            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(4);\n            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(5);\n            assertThat(rs.next()).isFalse();\n''')

replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''    private static void assertProviderNeutralServerAssociation(DataSource ds) throws Exception {\n''',
    '''    private static void assertAuditArchiveReceiptSchema(DataSource ds) throws Exception {\n        try (Connection c = ds.getConnection(); Statement s = c.createStatement();\n             ResultSet rs = s.executeQuery(\n                     "SELECT destination,audit_id,record_sha256,archive_ref,archived_at,acknowledged_by "\n                             + "FROM clever_audit_archive_receipt WHERE 1=0")) {\n            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(6);\n        }\n    }\n\n    private static void assertProviderNeutralServerAssociation(DataSource ds) throws Exception {\n''')
