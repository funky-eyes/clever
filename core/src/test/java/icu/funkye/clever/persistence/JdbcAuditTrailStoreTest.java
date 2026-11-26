package icu.funkye.clever.persistence;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditArchiveReceipt;
import icu.funkye.clever.audit.AuditArchiveReceiptWriteResult;
import icu.funkye.clever.audit.AuditExportPage;
import icu.funkye.clever.audit.AuditExportQuery;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcAuditTrailStoreTest {
    @Test
    void searchesWithBoundedFiltersAndNewestFirstOrdering() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:audit-store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);

        store.append(record("a1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("a2", 200, AuditAction.UPDATE, "gateway", "g1", "u1", false));
        store.append(record("a3", 300, AuditAction.UPDATE, "server", "s1", "u2", true));

        assertThat(store.get("a2")).isPresent();
        assertThat(store.search(new AuditQuery("u1", null, "gateway", null, null, 100L, 250L, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("a2", "a1");
        assertThat(store.search(new AuditQuery(null, AuditAction.UPDATE, null, null, true, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("a3");
    }

    @Test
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

        AuditExportPage first =
                store.exportPage(new AuditExportQuery(null, null, null, null, null, 100L, 300L, null, null, 2));
        assertThat(first.items()).extracting(AuditRecord::id).containsExactly("e1", "e2");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextAfterTimestamp()).isEqualTo(100L);
        assertThat(first.nextAfterId()).isEqualTo("e2");

        AuditExportPage second = store.exportPage(new AuditExportQuery(
                null, null, null, null, null, 100L, 300L, first.nextAfterTimestamp(), first.nextAfterId(), 2));
        assertThat(second.items()).extracting(AuditRecord::id).containsExactly("e3", "e4");
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextAfterTimestamp()).isNull();
        assertThat(second.nextAfterId()).isNull();

        AuditExportPage filtered = store.exportPage(
                new AuditExportQuery("u1", AuditAction.UPDATE, "gateway", null, true, null, 300L, null, null, 10));
        assertThat(filtered.items()).extracting(AuditRecord::id).containsExactly("e2");
    }

    @Test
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
                new AuditArchiveReceipt("primary", "r1", h1, "obj/r1", 1_000, "archiver-a"),
                new AuditArchiveReceipt("primary", "r2", h2, "obj/r2", 1_001, "archiver-a"),
                new AuditArchiveReceipt("secondary", "r3", h3, "obj/r3", 1_002, "archiver-a")));
        assertThat(first.acknowledged()).isEqualTo(3);
        assertThat(first.existing()).isZero();

        AuditArchiveReceiptWriteResult retry = store.acknowledgeArchiveReceipts(
                List.of(new AuditArchiveReceipt("primary", "r1", h1, "obj/r1", 9_999, "archiver-b")));
        assertThat(retry.acknowledged()).isZero();
        assertThat(retry.existing()).isEqualTo(1);

        assertThatThrownBy(() -> store.acknowledgeArchiveReceipts(List.of(
                        new AuditArchiveReceipt("primary", "r1", "f".repeat(64), "obj/r1", 2_000, "archiver-b"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different immutable metadata");

        assertThat(store.deleteArchivedOlderThan(250, "primary", 10)).isEqualTo(2);
        assertThat(store.get("r1")).isEmpty();
        assertThat(store.get("r2")).isEmpty();
        assertThat(store.get("r3")).isPresent();
        assertThat(store.get("r4")).isPresent();

        // Archive evidence intentionally survives deletion of the source audit rows.
        try (Connection connection = ds.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT content_sha256,archive_ref,archived_at,acknowledged_by FROM clever_audit_archive_receipt "
                                + "WHERE destination=? AND audit_id=?")) {
            statement.setString(1, "primary");
            statement.setString(2, "r1");
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("content_sha256")).isEqualTo(h1);
                assertThat(rows.getString("archive_ref")).isEqualTo("obj/r1");
                assertThat(rows.getLong("archived_at")).isEqualTo(1_000L);
                assertThat(rows.getString("acknowledged_by")).isEqualTo("archiver-a");
                assertThat(rows.next()).isFalse();
            }
        }

        // The receipt on another destination never authorizes primary retention, and timestamp == cutoff is preserved.
        assertThat(store.deleteArchivedOlderThan(250, "primary", 10)).isZero();
    }

    @Test
    void deletesOnlyTheOldestBoundedAuditBatch() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:audit-retention-store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);

        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("r2", 200, AuditAction.CREATE, "gateway", "g2", "u1", true));
        store.append(record("r3", 300, AuditAction.CREATE, "gateway", "g3", "u1", true));
        store.append(record("r4", 350, AuditAction.CREATE, "gateway", "g4", "u1", true));
        store.append(record("r5", 400, AuditAction.CREATE, "gateway", "g5", "u1", true));

        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(2);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r5", "r4", "r3");
        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(1);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r5", "r4");
        assertThat(store.deleteOlderThan(350, 2)).isZero();
    }

    private static AuditRecord record(
            String id,
            long timestamp,
            AuditAction action,
            String type,
            String resourceId,
            String userId,
            boolean success) {
        return new AuditRecord(
                id,
                timestamp,
                "corr-" + id,
                action,
                type,
                resourceId,
                resourceId,
                userId,
                userId + "@example.test",
                null,
                "127.0.0.1",
                "test",
                "/test",
                "POST",
                "session",
                "restricted",
                false,
                success,
                success ? null : "failed",
                "{\"safe\":true}");
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
