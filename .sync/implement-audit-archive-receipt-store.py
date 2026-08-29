from pathlib import Path

root = Path('.')


def replace_once(path: str, old: str, new: str) -> None:
    p = root / path
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f'{path}: anchor mismatch for {old[:80]!r}: {text.count(old)}')
    p.write_text(text.replace(old, new, 1))


(root / 'core/src/main/java/icu/funkye/clever/audit/AuditArchiveReceipt.java').write_text('''package icu.funkye.clever.audit;

import java.util.Locale;
import java.util.Objects;

/** Immutable acknowledgement that one exact audit record was durably archived to one destination. */
public record AuditArchiveReceipt(
        String destination,
        String auditId,
        String contentSha256,
        String archiveRef,
        long archivedAt) {

    public AuditArchiveReceipt {
        destination = normalizeDestination(destination);
        auditId = normalizeAuditId(auditId);
        contentSha256 = normalizeSha256(contentSha256);
        archiveRef = normalizeArchiveRef(archiveRef);
        if (archivedAt < 0) throw new IllegalArgumentException("archivedAt must be non-negative");
    }

    public static String normalizeDestination(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty() || normalized.length() > 128
                || !normalized.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(
                    "archive destination must be 1..128 characters using letters, digits, '.', '_' or '-'");
        }
        return normalized;
    }

    public static String normalizeSha256(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("content_sha256 must be exactly 64 hexadecimal characters");
        }
        return normalized;
    }

    private static String normalizeAuditId(String value) {
        String normalized = Objects.requireNonNullElse(value, "").trim();
        if (normalized.isEmpty() || normalized.length() > 64) {
            throw new IllegalArgumentException("audit_id must be between 1 and 64 characters");
        }
        return normalized;
    }

    private static String normalizeArchiveRef(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        if (normalized.isEmpty()) return null;
        if (normalized.length() > 2048) throw new IllegalArgumentException("archive_ref must not exceed 2048 characters");
        return normalized;
    }
}
''')

(root / 'core/src/main/java/icu/funkye/clever/audit/AuditArchiveReceiptWriteResult.java').write_text('''package icu.funkye.clever.audit;

/** Result of an idempotent durable archive-receipt write. */
public record AuditArchiveReceiptWriteResult(int acknowledged, int existing) {
    public AuditArchiveReceiptWriteResult {
        if (acknowledged < 0 || existing < 0) throw new IllegalArgumentException("receipt counts must be non-negative");
    }

    public int total() {
        return Math.addExact(acknowledged, existing);
    }
}
''')

replace_once(
    'core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java',
    '''    default AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        throw new UnsupportedOperationException("Audit export is not supported by this store");
    }

    /**
     * Retention-only destructive operation; normal audit mutation remains append-only.
''',
    '''    default AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        throw new UnsupportedOperationException("Audit export is not supported by this store");
    }

    /** Persist a bounded batch of already validated archive acknowledgements atomically and idempotently. */
    default AuditArchiveReceiptWriteResult acknowledgeArchiveReceipts(List<AuditArchiveReceipt> receipts) throws Exception {
        throw new UnsupportedOperationException("Audit archive receipts are not supported by this store");
    }

    /**
     * Retention-only destructive operation gated by a durable receipt for one required archive destination.
     * Delete at most {@code limit} records strictly older than {@code cutoffExclusive}.
     */
    default int deleteArchivedOlderThan(long cutoffExclusive, String destination, int limit) throws Exception {
        throw new UnsupportedOperationException("Archive-gated audit retention is not supported by this store");
    }

    /**
     * Retention-only destructive operation; normal audit mutation remains append-only.
''')

settings_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java'
settings = settings_path.read_text()
settings = settings.replace(
    '''        Duration interval,
        int batchSize,
        int maxBatchesPerRun) {
''',
    '''        Duration interval,
        int batchSize,
        int maxBatchesPerRun,
        String requiredArchiveDestination) {
''', 1)
settings = settings.replace(
    '''    public AuditRetentionSettings {
        Objects.requireNonNull(retention, "retention");
''',
    '''    public AuditRetentionSettings(boolean enabled, Duration retention, Duration interval,
                                  int batchSize, int maxBatchesPerRun) {
        this(enabled, retention, interval, batchSize, maxBatchesPerRun, null);
    }

    public AuditRetentionSettings {
        Objects.requireNonNull(retention, "retention");
''', 1)
settings = settings.replace(
    '''        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Audit retention max batches must be between 1 and 100");
        }
    }
''',
    '''        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Audit retention max batches must be between 1 and 100");
        }
        if (requiredArchiveDestination != null) {
            requiredArchiveDestination = AuditArchiveReceipt.normalizeDestination(requiredArchiveDestination);
        }
    }
''', 1)
settings = settings.replace(
    '''        int batchSize = integer(env, "CLEVER_AUDIT_RETENTION_BATCH_SIZE", 500);
        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);
        return new AuditRetentionSettings(true, Duration.ofDays(days), Duration.ofSeconds(intervalSeconds),
                batchSize, maxBatches);
''',
    '''        int batchSize = integer(env, "CLEVER_AUDIT_RETENTION_BATCH_SIZE", 500);
        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);
        String requiredArchiveDestination = nonBlank(env.get("CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION"));
        return new AuditRetentionSettings(true, Duration.ofDays(days), Duration.ofSeconds(intervalSeconds),
                batchSize, maxBatches, requiredArchiveDestination);
''', 1)
settings = settings.replace(
    '''        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20);
''',
    '''        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20, null);
''', 1)
settings_path.write_text(settings)

service_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java'
service = service_path.read_text()
service = service.replace(
    '''        LOG.info("Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.retention(), settings.interval(), settings.batchSize(), settings.maxBatchesPerRun());
''',
    '''        LOG.info("Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}, requiredArchiveDestination={}",
                settings.retention(), settings.interval(), settings.batchSize(), settings.maxBatchesPerRun(),
                settings.requiredArchiveDestination() == null ? "none" : settings.requiredArchiveDestination());
''', 1)
service = service.replace(
    '''        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int deleted = store.deleteOlderThan(cutoff, settings.batchSize());
''',
    '''        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int deleted = settings.requiredArchiveDestination() == null
                    ? store.deleteOlderThan(cutoff, settings.batchSize())
                    : store.deleteArchivedOlderThan(cutoff, settings.requiredArchiveDestination(), settings.batchSize());
''', 1)
service_path.write_text(service)

jdbc_path = root / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java'
jdbc = jdbc_path.read_text()
jdbc = jdbc.replace(
    '''import icu.funkye.clever.audit.AuditAction;
''',
    '''import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditArchiveReceipt;
import icu.funkye.clever.audit.AuditArchiveReceiptWriteResult;
''', 1)
jdbc = jdbc.replace(
    '''import java.sql.ResultSet;
''',
    '''import java.sql.ResultSet;
import java.sql.Savepoint;
import java.sql.SQLException;
''', 1)
jdbc = jdbc.replace(
    '''import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
''',
    '''import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
''', 1)
insert = '''    @Override
    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
'''
methods = '''    @Override
    public AuditArchiveReceiptWriteResult acknowledgeArchiveReceipts(List<AuditArchiveReceipt> receipts) throws Exception {
        if (receipts == null || receipts.isEmpty() || receipts.size() > 500) {
            throw new IllegalArgumentException("archive receipt batch must contain between 1 and 500 items");
        }
        Map<String, AuditArchiveReceipt> unique = new LinkedHashMap<>();
        for (AuditArchiveReceipt receipt : receipts) {
            if (receipt == null) throw new IllegalArgumentException("archive receipt must not be null");
            String key = receipt.destination() + "\\u0000" + receipt.auditId();
            AuditArchiveReceipt previous = unique.putIfAbsent(key, receipt);
            if (previous != null && (!previous.contentSha256().equals(receipt.contentSha256())
                    || !java.util.Objects.equals(previous.archiveRef(), receipt.archiveRef()))) {
                throw new IllegalArgumentException("conflicting archive receipts for audit_id " + receipt.auditId());
            }
        }

        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            if (originalAutoCommit) connection.setAutoCommit(false);
            try {
                int acknowledged = 0;
                int existing = 0;
                for (AuditArchiveReceipt receipt : unique.values()) {
                    ExistingReceipt current = findReceipt(connection, receipt.destination(), receipt.auditId());
                    if (current != null) {
                        assertCompatible(receipt, current);
                        existing++;
                        continue;
                    }
                    Savepoint savepoint = connection.setSavepoint();
                    try (PreparedStatement insertReceipt = connection.prepareStatement("""
                            INSERT INTO clever_audit_archive_receipt(
                              destination,audit_id,content_sha256,archive_ref,archived_at
                            ) VALUES (?,?,?,?,?)
                            """)) {
                        insertReceipt.setString(1, receipt.destination());
                        insertReceipt.setString(2, receipt.auditId());
                        insertReceipt.setString(3, receipt.contentSha256());
                        insertReceipt.setString(4, receipt.archiveRef());
                        insertReceipt.setLong(5, receipt.archivedAt());
                        insertReceipt.executeUpdate();
                        acknowledged++;
                    } catch (SQLException duplicateOrFailure) {
                        connection.rollback(savepoint);
                        ExistingReceipt raced = findReceipt(connection, receipt.destination(), receipt.auditId());
                        if (raced == null) throw duplicateOrFailure;
                        assertCompatible(receipt, raced);
                        existing++;
                    } finally {
                        try { connection.releaseSavepoint(savepoint); } catch (SQLException ignored) { }
                    }
                }
                connection.commit();
                return new AuditArchiveReceiptWriteResult(acknowledged, existing);
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception rollbackFailure) { e.addSuppressed(rollbackFailure); }
                throw e;
            } finally {
                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);
            }
        }
    }

    @Override
    public int deleteArchivedOlderThan(long cutoffExclusive, String destination, int limit) throws Exception {
        if (cutoffExclusive < 0) throw new IllegalArgumentException("cutoffExclusive must be >= 0");
        String requiredDestination = AuditArchiveReceipt.normalizeDestination(destination);
        if (limit <= 0 || limit > 5000) throw new IllegalArgumentException("limit must be between 1 and 5000");
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            if (originalAutoCommit) connection.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>(limit);
                try (PreparedStatement select = connection.prepareStatement("""
                        SELECT a.id
                        FROM clever_audit_trail a
                        WHERE a.timestamp<?
                          AND EXISTS (
                            SELECT 1 FROM clever_audit_archive_receipt r
                            WHERE r.destination=? AND r.audit_id=a.id
                          )
                        ORDER BY a.timestamp ASC,a.id ASC
                        LIMIT ?
                        """)) {
                    select.setLong(1, cutoffExclusive);
                    select.setString(2, requiredDestination);
                    select.setInt(3, limit);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) ids.add(rows.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    connection.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                String deleteSql = "DELETE FROM clever_audit_trail WHERE timestamp<? AND id IN (" + placeholders + ")";
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
                    delete.setLong(1, cutoffExclusive);
                    for (int i = 0; i < ids.size(); i++) delete.setString(i + 2, ids.get(i));
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception rollbackFailure) { e.addSuppressed(rollbackFailure); }
                throw e;
            } finally {
                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);
            }
        }
    }

    private static ExistingReceipt findReceipt(Connection connection, String destination, String auditId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT content_sha256,archive_ref
                FROM clever_audit_archive_receipt
                WHERE destination=? AND audit_id=?
                """)) {
            statement.setString(1, destination);
            statement.setString(2, auditId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? new ExistingReceipt(result.getString(1), result.getString(2)) : null;
            }
        }
    }

    private static void assertCompatible(AuditArchiveReceipt requested, ExistingReceipt existing) {
        if (!requested.contentSha256().equals(existing.contentSha256())
                || !java.util.Objects.equals(requested.archiveRef(), existing.archiveRef())) {
            throw new IllegalStateException("Archive receipt already exists with different immutable metadata for audit_id "
                    + requested.auditId());
        }
    }

    private record ExistingReceipt(String contentSha256, String archiveRef) { }

'''
if jdbc.count(insert) != 1:
    raise SystemExit('JdbcAuditTrailStore receipt insertion anchor mismatch')
jdbc_path.write_text(jdbc.replace(insert, methods + insert, 1))

migrator_path = root / 'core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java'
migrator = migrator_path.read_text()
migrator = migrator.replace(
    '''                        new JdbcMigration(4, "provider-neutral virtual server associations",
                                JdbcSchemaMigrator.this::migrateProviderNeutralServerAssociations));
''',
    '''                        new JdbcMigration(4, "provider-neutral virtual server associations",
                                JdbcSchemaMigrator.this::migrateProviderNeutralServerAssociations),
                        new JdbcMigration(5, "durable audit archive receipts",
                                JdbcSchemaMigrator.this::createAuditArchiveReceiptTable));
''', 1)
method_anchor = '''    private void addCompatibilityColumns(Connection connection) throws SQLException {
'''
method = '''    private void createAuditArchiveReceiptTable(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS clever_audit_archive_receipt (
                  destination VARCHAR(128) NOT NULL,
                  audit_id VARCHAR(36) NOT NULL,
                  content_sha256 CHAR(64) NOT NULL,
                  archive_ref VARCHAR(2048),
                  archived_at BIGINT NOT NULL,
                  PRIMARY KEY(destination,audit_id),
                  FOREIGN KEY(audit_id) REFERENCES clever_audit_trail(id) ON DELETE CASCADE
                )
                """);
        ensureIndex(connection, "idx_clever_audit_archive_receipt_audit",
                "clever_audit_archive_receipt", false, "audit_id");
    }

'''
if migrator.count(method_anchor) != 1:
    raise SystemExit('JdbcSchemaMigrator method anchor mismatch')
migrator_path.write_text(migrator.replace(method_anchor, method + method_anchor, 1))

# Settings tests.
settings_test_path = root / 'core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java'
settings_test = settings_test_path.read_text()
settings_test = settings_test.replace(
    '''                "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "250",
                "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "8"));
''',
    '''                "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "250",
                "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "8",
                "CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION", " compliance-primary "));
''', 1)
settings_test = settings_test.replace(
    '''        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);
''',
    '''        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);
        assertThat(settings.requiredArchiveDestination()).isEqualTo("compliance-primary");
''', 1)
settings_test = settings_test.replace(
    '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
''',
    '''        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30",
                "CLEVER_AUDIT_RETENTION_REQUIRED_ARCHIVE_DESTINATION", "bad destination")))
                .isInstanceOf(IllegalArgumentException.class);
''', 1)
settings_test_path.write_text(settings_test)

# Retention service tests: add gated path recording without disturbing current compatibility tests.
service_test_path = root / 'core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java'
service_test = service_test_path.read_text()
insert_test_anchor = '''    @Test
    void closeInterruptsAndWaitsForAnActiveCleanup() throws Exception {
'''
insert_test = '''    @Test
    void usesReceiptGatedDeletionWhenAnArchiveDestinationIsRequired() throws Exception {
        RecordingStore store = new RecordingStore(50, 0);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 50, 3, "compliance-primary");
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(50);
        }
        assertThat(store.cutoffs).isEmpty();
        assertThat(store.archivedCutoffs).containsExactly(940_000L, 940_000L);
        assertThat(store.archiveDestinations).containsExactly("compliance-primary", "compliance-primary");
        assertThat(store.limits).containsExactly(50, 50);
    }

'''
if service_test.count(insert_test_anchor) != 1:
    raise SystemExit('AuditRetentionServiceTest insertion anchor mismatch')
service_test = service_test.replace(insert_test_anchor, insert_test + insert_test_anchor, 1)
service_test = service_test.replace(
    '''        private final List<Long> cutoffs = new ArrayList<>();
        private final List<Integer> limits = new ArrayList<>();
''',
    '''        private final List<Long> cutoffs = new ArrayList<>();
        private final List<Long> archivedCutoffs = new ArrayList<>();
        private final List<String> archiveDestinations = new ArrayList<>();
        private final List<Integer> limits = new ArrayList<>();
''', 1)
service_test = service_test.replace(
    '''        public int deleteOlderThan(long cutoffExclusive, int limit) {
            cutoffs.add(cutoffExclusive);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }
''',
    '''        public int deleteOlderThan(long cutoffExclusive, int limit) {
            cutoffs.add(cutoffExclusive);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }

        @Override
        public int deleteArchivedOlderThan(long cutoffExclusive, String destination, int limit) {
            archivedCutoffs.add(cutoffExclusive);
            archiveDestinations.add(destination);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }
''', 1)
service_test_path.write_text(service_test)

# JDBC behavior tests.
jdbc_test_path = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java'
jdbc_test = jdbc_test_path.read_text()
jdbc_test = jdbc_test.replace(
    '''import icu.funkye.clever.audit.AuditAction;
''',
    '''import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditArchiveReceipt;
import icu.funkye.clever.audit.AuditArchiveReceiptWriteResult;
''', 1)
insert_jdbc_anchor = '''    @Test
    void deletesOnlyTheOldestBoundedAuditBatch() throws Exception {
'''
insert_jdbc = '''    @Test
    void persistsReceiptsIdempotentlyAndGatesDeletionByDestination() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:audit-archive-receipts;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);

        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("r2", 150, AuditAction.UPDATE, "gateway", "g2", "u1", true));
        store.append(record("r3", 200, AuditAction.DELETE, "gateway", "g3", "u1", true));
        store.append(record("r4", 250, AuditAction.UPDATE, "gateway", "g4", "u1", true));

        String h1 = "1".repeat(64);
        String h2 = "2".repeat(64);
        String h3 = "3".repeat(64);
        AuditArchiveReceiptWriteResult first = store.acknowledgeArchiveReceipts(List.of(
                new AuditArchiveReceipt("primary", "r1", h1, "obj/r1", 1_000),
                new AuditArchiveReceipt("primary", "r2", h2, "obj/r2", 1_001),
                new AuditArchiveReceipt("secondary", "r3", h3, "obj/r3", 1_002)));
        assertThat(first.acknowledged()).isEqualTo(3);
        assertThat(first.existing()).isZero();

        AuditArchiveReceiptWriteResult retry = store.acknowledgeArchiveReceipts(List.of(
                new AuditArchiveReceipt("primary", "r1", h1, "obj/r1", 9_999)));
        assertThat(retry.acknowledged()).isZero();
        assertThat(retry.existing()).isEqualTo(1);

        assertThatThrownBy(() -> store.acknowledgeArchiveReceipts(List.of(
                new AuditArchiveReceipt("primary", "r1", "f".repeat(64), "obj/r1", 2_000))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different immutable metadata");

        assertThat(store.deleteArchivedOlderThan(250, "primary", 10)).isEqualTo(2);
        assertThat(store.get("r1")).isEmpty();
        assertThat(store.get("r2")).isEmpty();
        assertThat(store.get("r3")).isPresent();
        assertThat(store.get("r4")).isPresent();

        // The receipt on another destination never authorizes primary retention, and timestamp == cutoff is preserved.
        assertThat(store.deleteArchivedOlderThan(250, "primary", 10)).isZero();
    }

'''
if jdbc_test.count(insert_jdbc_anchor) != 1:
    raise SystemExit('JdbcAuditTrailStoreTest insertion anchor mismatch')
jdbc_test_path.write_text(jdbc_test.replace(insert_jdbc_anchor, insert_jdbc + insert_jdbc_anchor, 1))

# Migration contract: version 5 + sidecar columns/index availability.
migration_test_path = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java'
migration_test = migration_test_path.read_text()
migration_test = migration_test.replace(
    '''        assertProviderNeutralServerAssociation(ds);
        assertMigrationHistory(ds);
''',
    '''        assertProviderNeutralServerAssociation(ds);
        assertAuditArchiveReceiptSchema(ds);
        assertMigrationHistory(ds);
''', 2)
migration_test = migration_test.replace(
    '''            assertThat(rs.getInt(1)).isEqualTo(4);
            assertThat(rs.next()).isFalse();
''',
    '''            assertThat(rs.getInt(1)).isEqualTo(4);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(5);
            assertThat(rs.next()).isFalse();
''', 1)
method_anchor = '''    private static void assertProviderNeutralServerAssociation(DataSource ds) throws Exception {
'''
method = '''    private static void assertAuditArchiveReceiptSchema(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT destination,audit_id,content_sha256,archive_ref,archived_at FROM clever_audit_archive_receipt WHERE 1=0")) {
            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(5);
        }
    }

'''
if migration_test.count(method_anchor) != 1:
    raise SystemExit('JdbcSchemaMigratorTest method anchor mismatch')
migration_test_path.write_text(migration_test.replace(method_anchor, method + method_anchor, 1))
