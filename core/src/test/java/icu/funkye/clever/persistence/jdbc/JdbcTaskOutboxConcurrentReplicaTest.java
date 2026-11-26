package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStatusFingerprint;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Cross-connection contention for the atomic Task state/notification transaction. */
class JdbcTaskOutboxConcurrentReplicaTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    @Timeout(20)
    void simultaneousReplicasWithSameLeaseObservationCreateExactlyOneOutboxRecord() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:task_atomic_replicas_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();

        // Two entirely separate store, journal and cipher instances share
        // a database, not Java synchronization state.
        byte[] key = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        String encodedKey = Base64.getEncoder().encodeToString(key);
        SecretCipher cipherA = SecretCipher.fromBase64(Optional.of(encodedKey));
        SecretCipher cipherB = SecretCipher.fromBase64(Optional.of(encodedKey));
        JdbcTaskStore storeA = new JdbcTaskStore(ds, cipherA);
        JdbcTaskStore storeB = new JdbcTaskStore(ds, cipherB);
        JdbcNotificationJournal journalA = new JdbcNotificationJournal(ds, cipherA);
        JdbcNotificationJournal journalB = new JdbcNotificationJournal(ds, cipherB);

        long now = System.currentTimeMillis();
        Instant observedAt = Instant.now().minusSeconds(5);
        storeA.create(
                new TaskBinding(
                        "local-task-1",
                        TaskBinding.PROVIDER_MCP_GATEWAY,
                        "gateway-1",
                        "private-upstream-task-1",
                        "alice",
                        null,
                        "tools/call",
                        "echo",
                        null,
                        7L,
                        "tools.execute",
                        Visibility.PUBLIC,
                        null,
                        null,
                        null,
                        now,
                        now + 600_000L,
                        now,
                        500L,
                        now,
                        null,
                        null,
                        null),
                observedAt);
        assertThat(storeB.get("local-task-1")).isPresent();

        String owner = UUID.randomUUID().toString();
        assertThat(storeA.acquirePollLease("local-task-1", owner, now + 60_000L, now))
                .isTrue();

        ObjectNode task = JSON.createObjectNode()
                .put("resultType", "complete")
                .put("taskId", "local-task-1")
                .put("status", "working")
                .put("createdAt", observedAt.toString())
                .put("lastUpdatedAt", observedAt.toString())
                .put("ttlMs", 600_000L)
                .put("pollIntervalMs", 500L);
        String fingerprint = TaskStatusFingerprint.of(task);
        NotificationEventDraft event = new NotificationEventDraft(
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                "alice",
                "gateway-1",
                "local-task-1",
                null,
                Set.of(),
                task,
                now);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> writerA =
                () -> commitWhenReleased(ready, start, journalA, storeA, owner, observedAt, fingerprint, now, event);
        Callable<Boolean> writerB =
                () -> commitWhenReleased(ready, start, journalB, storeB, owner, observedAt, fingerprint, now, event);
        boolean a;
        boolean b;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> futureA = pool.submit(writerA);
            Future<Boolean> futureB = pool.submit(writerB);
            assertThat(ready.await(5, TimeUnit.SECONDS))
                    .as("both independent JDBC replicas started")
                    .isTrue();
            start.countDown();
            a = futureA.get(10, TimeUnit.SECONDS);
            b = futureB.get(10, TimeUnit.SECONDS);
        }
        assertThat(List.of(a, b)).containsExactlyInAnyOrder(true, false);
        assertThat(storeA.get("local-task-1").orElseThrow().statusFingerprint()).isEqualTo(fingerprint);
        assertThat(storeB.get("local-task-1").orElseThrow().statusFingerprint()).isEqualTo(fingerprint);
        assertThat(journalA.outboxStatus().pending()).isEqualTo(1);
        assertThat(journalB.readAfter(0, 10)).isEmpty();

        // Promotion can run from either replica; it must not allocate two
        // journal sequences or publish the encrypted private upstream ID.
        assertThat(journalA.dispatchPending(10) + journalB.dispatchPending(10)).isEqualTo(1);
        var events = journalB.readAfter(0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().entityId()).isEqualTo("local-task-1");
        assertThat(events.getFirst().payload().path("taskId").asText()).isEqualTo("local-task-1");
        assertThat(events.getFirst().payload().toString()).doesNotContain("private-upstream-task-1");
        assertThat(journalA.outboxStatus().pending()).isZero();

        // With the same version and fingerprint, further replica retries are
        // harmless even before the lease is released.
        assertThat(journalB.commitTaskStateWithOutbox(
                        storeB, "local-task-1", owner, observedAt, fingerprint, System.currentTimeMillis(), event))
                .contains(false);
        assertThat(journalB.outboxStatus().pending()).isZero();
    }

    private static boolean commitWhenReleased(
            CountDownLatch ready,
            CountDownLatch start,
            JdbcNotificationJournal journal,
            JdbcTaskStore store,
            String owner,
            Instant observedAt,
            String fingerprint,
            long now,
            NotificationEventDraft event)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("other replica did not reach commit barrier");
        }
        return journal.commitTaskStateWithOutbox(store, "local-task-1", owner, observedAt, fingerprint, now + 1, event)
                .orElseThrow();
    }
}
