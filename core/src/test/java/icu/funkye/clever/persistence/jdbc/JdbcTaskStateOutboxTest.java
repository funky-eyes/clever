package icu.funkye.clever.persistence.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.tasks.TaskBinding;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Verifies that the Task poll fence and durable journal outbox share one ACID transaction. */
class JdbcTaskStateOutboxTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void commitsTaskFingerprintAndEncryptedOutboxOnceAcrossJdbcReplicas() throws Exception {
        Fixture fixture = fixture();
        JdbcTaskStore replicaB = new JdbcTaskStore(fixture.dataSource(), fixture.cipher());
        JdbcNotificationJournal journalB =
                new JdbcNotificationJournal(fixture.dataSource(), fixture.cipher());
        long now = System.currentTimeMillis();
        assertThat(fixture.tasks().acquirePollLease("task-1", "replica-a", now + 60_000, now))
                .isTrue();

        NotificationEventDraft event = draft(now);
        assertThat(journalB.commitTaskStateWithOutbox(
                fixture.tasks(), "task-1", "replica-a", fixture.upstreamTime(),
                "A:observed-state-1", now + 1, event)).contains(true);

        assertThat(fixture.tasks().get("task-1").orElseThrow().statusFingerprint())
                .isEqualTo("A:observed-state-1");
        // The Task state and the outbox are durable, but journal publication
        // remains explicitly delegated to the replica-safe dispatcher.
        assertThat(journalB.outboxStatus().pending()).isEqualTo(1);
        assertThat(journalB.readAfter(0, 10)).isEmpty();

        // Another replica cannot replay the same fingerprint even with the
        // original lease owner string, and cannot claim a different lease.
        assertThat(journalB.commitTaskStateWithOutbox(
                replicaB, "task-1", "replica-a", fixture.upstreamTime(),
                "A:observed-state-1", now + 2, event)).contains(false);
        assertThat(journalB.commitTaskStateWithOutbox(
                replicaB, "task-1", "replica-b", fixture.upstreamTime(),
                "A:other-state", now + 3, event)).contains(false);
        assertThat(journalB.outboxStatus().pending()).isEqualTo(1);

        assertThat(journalB.dispatchPending(10)).isEqualTo(1);
        assertThat(journalB.dispatchPending(10)).isZero();
        assertThat(journalB.outboxStatus().pending()).isZero();
        var published = journalB.readAfter(0, 10);
        assertThat(published).hasSize(1);
        assertThat(published.getFirst().entityId()).isEqualTo("task-1");
        assertThat(published.getFirst().payload().path("status").asText()).isEqualTo("working");
        assertThat(published.getFirst().payload().toString())
                .doesNotContain("private-upstream-id");
    }

    @Test
    void outboxInsertFailureRollsBackFingerprintAndLeavesLeaseRetryable() throws Exception {
        Fixture fixture = fixture();
        long now = System.currentTimeMillis();
        assertThat(fixture.tasks().acquirePollLease("task-1", "replica-a", now + 60_000, now))
                .isTrue();
        // Simulate a migration/runtime outbox storage failure after the
        // fingerprint row update. The entire transaction must roll back.
        try (Connection connection = fixture.dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> fixture.journal().commitTaskStateWithOutbox(
                fixture.tasks(), "task-1", "replica-a", fixture.upstreamTime(),
                "A:must-not-commit", now + 1, draft(now)))
                .isInstanceOf(Exception.class);
        TaskBinding persisted = fixture.tasks().get("task-1").orElseThrow();
        assertThat(persisted.statusFingerprint()).isNull();
        assertThat(persisted.pollLeaseOwner()).isEqualTo("replica-a");
        assertThat(fixture.journal().readAfter(0, 10)).isEmpty();
    }

    @Test
    void staleVersionAndWrongDatasourceNeverCreatePartialNotifications() throws Exception {
        Fixture fixture = fixture();
        long now = System.currentTimeMillis();
        assertThat(fixture.tasks().acquirePollLease("task-1", "replica-a", now + 60_000, now))
                .isTrue();

        assertThat(fixture.journal().commitTaskStateWithOutbox(
                fixture.tasks(), "task-1", "replica-a",
                fixture.upstreamTime().minusNanos(1), "A:stale", now + 1, draft(now)))
                .contains(false);
        assertThat(fixture.journal().outboxStatus().pending()).isZero();
        assertThat(fixture.tasks().get("task-1").orElseThrow().statusFingerprint()).isNull();

        // Two pools can point at one SQL server but cannot share a connection
        // transaction. Return unsupported and keep the legacy safe fallback.
        JdbcDataSource differentPool = new JdbcDataSource();
        differentPool.setURL(fixture.dataSource().getURL());
        JdbcTaskStore otherStore = new JdbcTaskStore(differentPool, fixture.cipher());
        assertThat(fixture.journal().commitTaskStateWithOutbox(
                otherStore, "task-1", "replica-a", fixture.upstreamTime(),
                "A:wrong-pool", now + 2, draft(now))).isEmpty();
        assertThat(fixture.journal().outboxStatus().pending()).isZero();
    }

    private static NotificationEventDraft draft(long now) {
        ObjectNode task = JSON.createObjectNode()
                .put("resultType", "complete")
                .put("taskId", "task-1")
                .put("status", "working");
        return new NotificationEventDraft(
                NotificationEventType.TASK_UPDATED, "tools.execute", Visibility.PUBLIC,
                null, null, "user-1", "gateway-1", "task-1", null, Set.of(), task, now);
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:task_outbox_atomic_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
        SecretCipher cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder()
                .encodeToString("0123456789abcdef0123456789abcdef"
                        .getBytes(StandardCharsets.US_ASCII))));
        JdbcTaskStore tasks = new JdbcTaskStore(dataSource, cipher);
        Instant upstreamTime = Instant.now().minusSeconds(1);
        long now = System.currentTimeMillis();
        tasks.create(new TaskBinding(
                "task-1", TaskBinding.PROVIDER_MCP_GATEWAY, "gateway-1",
                "private-upstream-id", "user-1", null, "tools/call", "echo",
                null, 5L, "tools.execute", Visibility.PUBLIC,
                null, null, null, upstreamTime.toEpochMilli(), now + 60_000,
                now, 100L, now - 1_000L, null, null, null), upstreamTime);
        return new Fixture(dataSource, cipher, tasks,
                new JdbcNotificationJournal(dataSource, cipher), upstreamTime);
    }

    private record Fixture(
            JdbcDataSource dataSource,
            SecretCipher cipher,
            JdbcTaskStore tasks,
            JdbcNotificationJournal journal,
            Instant upstreamTime) {}
}
