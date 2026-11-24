package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStatusFingerprint;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real PostgreSQL/MySQL acceptance of a lease-fenced Task fingerprint and
 * encrypted Outbox entry committed in one transaction. Skipped unless the
 * disposable cross-database CI credentials are explicitly configured.
 */
class JdbcTaskOutboxCrossDatabaseTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void postgresqlTaskOutboxIsAtomicWhenConfigured() throws Exception {
        runFor("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysqlTaskOutboxIsAtomicWhenConfigured() throws Exception {
        runFor("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void runFor(String engine, StandardDatabaseDialect dialect) throws Exception {
        String url = env("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null, "real " + engine + " acceptance database is not configured");
        DataSource ds = new DriverManagerDataSource(
                url, env("CLEVER_TEST_" + engine + "_USER"), env("CLEVER_TEST_" + engine + "_PASSWORD"));

        // Reuse the complete production migrator and all ServiceLoader modules.
        // Never drop or recreate the shared cross-database acceptance schema.
        new JdbcSchemaMigrator(ds, dialect).migrate();

        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        String encodedKey = Base64.getEncoder().encodeToString(key);
        SecretCipher cipherA = SecretCipher.fromBase64(Optional.of(encodedKey));
        SecretCipher cipherB = SecretCipher.fromBase64(Optional.of(encodedKey));
        JdbcTaskStore tasksA = new JdbcTaskStore(ds, cipherA);
        JdbcTaskStore tasksB = new JdbcTaskStore(ds, cipherB);
        JdbcNotificationJournal journalA = new JdbcNotificationJournal(ds, cipherA);
        JdbcNotificationJournal journalB = new JdbcNotificationJournal(ds, cipherB);

        String localId = UUID.randomUUID().toString();
        // All other real-engine acceptance tests share one disposable schema.
        // Ensure this test never leaves extra encrypted values that would alter
        // later strict key-rotation and inventory cardinality assertions.
        try {
            String privateUpstreamId = "upstream-secret-" + UUID.randomUUID();
            long now = System.currentTimeMillis();
            Instant upstreamVersion = Instant.now().minusSeconds(2);
            tasksA.create(
                    new TaskBinding(
                            localId,
                            TaskBinding.PROVIDER_MCP_GATEWAY,
                            "gateway-1",
                            privateUpstreamId,
                            "user-1",
                            null,
                            "tools/call",
                            "demo",
                            null,
                            5L,
                            "tools.execute",
                            Visibility.PUBLIC,
                            null,
                            null,
                            null,
                            now,
                            now + 600_000L,
                            now,
                            1_000L,
                            now - 1_000L,
                            null,
                            null,
                            null),
                    upstreamVersion);
            assertThat(tasksB.get(localId)).isPresent();
            assertThat(tasksB.get(localId).orElseThrow().upstreamTaskId()).isEqualTo(privateUpstreamId);

            String owner = UUID.randomUUID().toString();
            assertThat(tasksA.acquirePollLease(localId, owner, now + 60_000L, now))
                    .isTrue();

            ObjectNode task = JSON.createObjectNode()
                    .put("resultType", "complete")
                    .put("taskId", localId)
                    .put("status", "working")
                    .put("createdAt", upstreamVersion.toString())
                    .put("lastUpdatedAt", upstreamVersion.toString())
                    .put("ttlMs", 600_000L);
            String fingerprint = TaskStatusFingerprint.of(task);
            NotificationEventDraft event = new NotificationEventDraft(
                    NotificationEventType.TASK_UPDATED,
                    "tools.execute",
                    Visibility.PUBLIC,
                    null,
                    null,
                    "user-1",
                    "gateway-1",
                    localId,
                    null,
                    Set.of(),
                    task,
                    now);

            assertThat(journalB.commitTaskStateWithOutbox(
                            tasksB, localId, owner, upstreamVersion, fingerprint, now + 1, event))
                    .contains(true);
            assertThat(tasksA.get(localId).orElseThrow().statusFingerprint()).isEqualTo(fingerprint);
            assertThat(countForId(ds, "clever_notification_outbox", localId)).isEqualTo(1L);

            // A second service replica cannot re-publish an already committed
            // fingerprint or steal another replica's active poll lease.
            assertThat(journalA.commitTaskStateWithOutbox(
                            tasksA, localId, owner, upstreamVersion, fingerprint, now + 2, event))
                    .contains(false);
            assertThat(journalA.commitTaskStateWithOutbox(
                            tasksA, localId, "other-owner", upstreamVersion, fingerprint, now + 3, event))
                    .contains(false);
            assertThat(countForId(ds, "clever_notification_outbox", localId)).isEqualTo(1L);

            String encryptedOutbox = encryptedValue(ds, "clever_notification_outbox", "payload_enc", localId);
            assertThat(encryptedOutbox)
                    .startsWith(cipherA.currentEnvelopePrefix())
                    .doesNotContain(localId, privateUpstreamId);
            assertThat(cipherB.decrypt(encryptedOutbox)).contains(localId).doesNotContain(privateUpstreamId);

            // Dispatcher owns journal publication ordering. Other acceptance
            // tests may share this disposable database; identify ours by UUID.
            for (int attempt = 0;
                    attempt < 10 && countForId(ds, "clever_notification_event", localId) == 0L;
                    attempt++) {
                journalA.dispatchPending(128);
            }
            assertThat(countForId(ds, "clever_notification_event", localId)).isEqualTo(1L);
            assertThat(countForId(ds, "clever_notification_outbox", localId)).isZero();
            assertThat(encryptedValue(ds, "clever_notification_event", "payload_enc", localId))
                    .startsWith(cipherA.currentEnvelopePrefix());
        } finally {
            cleanupOwnFixtureRows(ds, localId);
        }
    }

    private static void cleanupOwnFixtureRows(DataSource ds, String taskId) throws Exception {
        // These IDs belong only to this test, never to another acceptance test.
        // Remove the encrypted journal before the Task binding to keep the
        // next test's full-database secret inventory independent of execution order.
        try (Connection connection = ds.getConnection()) {
            for (String sql : List.of(
                    "DELETE FROM clever_notification_outbox WHERE entity_id=?",
                    "DELETE FROM clever_notification_event WHERE entity_id=?",
                    "DELETE FROM clever_provider_task_binding WHERE id=?")) {
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    ps.setString(1, taskId);
                    ps.executeUpdate();
                }
            }
        }
    }

    private static long countForId(DataSource ds, String table, String id) throws Exception {
        // Table identifiers are internal constants passed by this test only.
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE entity_id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getLong(1);
            }
        }
    }

    private static String encryptedValue(DataSource ds, String table, String column, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("SELECT " + column + " FROM " + table + " WHERE entity_id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String user, String pass) throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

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
            throw new SQLException("Not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
