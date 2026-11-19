package icu.funkye.clever.subscriptions;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcNotificationOutboxDispatchTest {
    private HikariDataSource dataSource;
    private ExecutorService executor;
    private JdbcNotificationJournal first;
    private JdbcNotificationJournal second;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:notification-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
        first = new JdbcNotificationJournal(dataSource, cipher);
        second = new JdbcNotificationJournal(dataSource, cipher);
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        if (executor != null) executor.shutdownNow();
        if (dataSource != null) dataSource.close();
    }

    @Test
    void concurrentReplicasDispatchOneOutboxRowExactlyOnce() throws Exception {
        insertOutbox("gateway-1");
        CountDownLatch start = new CountDownLatch(1);

        Future<Integer> one = executor.submit(() -> {
            start.await();
            return first.dispatchPending(10);
        });
        Future<Integer> two = executor.submit(() -> {
            start.await();
            return second.dispatchPending(10);
        });
        start.countDown();

        assertThat(one.get(5, TimeUnit.SECONDS) + two.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(outboxCount()).isZero();

        var events = first.readAfter(0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().type()).isEqualTo(NotificationEventType.TOOLS_LIST_CHANGED);
        assertThat(events.getFirst().gatewayId()).isEqualTo("gateway-1");
    }

    @Test
    void connectionWaitDoesNotFreezeDueRowEligibility() throws Exception {
        insertOutbox("gateway-connection-wait");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_notification_outbox SET next_attempt_at=? WHERE gateway_id=?")) {
            ps.setLong(1, System.currentTimeMillis() + 60_000L);
            ps.setString(2, "gateway-connection-wait");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        CountDownLatch connectionRequested = new CountDownLatch(1);
        CountDownLatch allowConnection = new CountDownLatch(1);
        JdbcNotificationJournal journal = new JdbcNotificationJournal(
                blockingConnectionDataSource(dataSource, connectionRequested, allowConnection),
                SecretCipher.fromBase64(Optional.empty()));

        Future<NotificationJournal.NotificationOutboxDispatchResult> dispatch =
                executor.submit(() -> journal.dispatchPendingBatch(10));
        assertThat(connectionRequested.await(1, TimeUnit.SECONDS)).isTrue();

        long dueAt = System.currentTimeMillis() + 20L;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_notification_outbox SET next_attempt_at=? WHERE gateway_id=?")) {
            ps.setLong(1, dueAt);
            ps.setString(2, "gateway-connection-wait");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        while (System.currentTimeMillis() <= dueAt) {
            Thread.sleep(1L);
        }
        allowConnection.countDown();

        NotificationJournal.NotificationOutboxDispatchResult result = dispatch.get(5, TimeUnit.SECONDS);
        assertThat(result.dispatched()).isEqualTo(1);
        assertThat(result.processed()).isEqualTo(1);
    }

    @Test
    void fenceStatementIsPreparedBeforeTimedAcquisitionPath() throws Exception {
        insertOutbox("gateway-fence-prepare-order");
        List<String> preparedSql = new ArrayList<>();
        JdbcNotificationJournal journal = new JdbcNotificationJournal(
                recordingDataSource(dataSource, preparedSql), SecretCipher.fromBase64(Optional.empty()));

        NotificationJournal.NotificationOutboxDispatchResult result = journal.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isEqualTo(1);
        int fencePrepare =
                preparedSql.indexOf("SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
        int outboxLockPrepare = indexContaining(
                preparedSql,
                "FROM clever_notification_outbox WHERE next_attempt_at<=? ORDER BY next_attempt_at,id LIMIT ? FOR UPDATE");
        assertThat(fencePrepare).isGreaterThanOrEqualTo(0);
        assertThat(outboxLockPrepare).isGreaterThanOrEqualTo(0);
        assertThat(fencePrepare).isLessThan(outboxLockPrepare);
    }

    @Test
    void publishFenceWaitTimingCapturesReplicaContention() throws Exception {
        insertOutbox("gateway-fence-contention");

        try (Connection blocker = dataSource.getConnection()) {
            int blockerSessionId;
            try (Statement st = blocker.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SESSION_ID()")) {
                assertThat(rs.next()).isTrue();
                blockerSessionId = rs.getInt(1);
            }

            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                            "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }

            CountDownLatch workerStarted = new CountDownLatch(1);
            Future<NotificationJournal.NotificationOutboxDispatchResult> waiting = executor.submit(() -> {
                workerStarted.countDown();
                return second.dispatchPendingBatch(10);
            });

            assertThat(workerStarted.await(1, TimeUnit.SECONDS)).isTrue();
            awaitBlockedSessions(blockerSessionId, 1);
            assertThat(waiting.isDone()).isFalse();

            blocker.commit();

            NotificationJournal.NotificationOutboxDispatchResult result = waiting.get(5, TimeUnit.SECONDS);
            assertThat(result.dispatched()).isEqualTo(1);
            assertThat(result.processed()).isEqualTo(1);
            assertThat(result.publishFenceAcquired()).isTrue();
            assertThat(result.publishFenceWaitNanos()).isPositive();
        }

        assertThat(outboxCount()).isZero();
    }

    @Test
    void fenceWaitRefreshesEligibilityBeforeLockingOutboxRows() throws Exception {
        insertOutbox("gateway-fence-old-due");
        insertOutbox("gateway-fence-becomes-due");
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_notification_outbox SET next_attempt_at=? WHERE gateway_id=?")) {
            ps.setLong(1, System.currentTimeMillis() + 60_000L);
            ps.setString(2, "gateway-fence-becomes-due");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        try (Connection blocker = dataSource.getConnection()) {
            int blockerSessionId;
            try (Statement st = blocker.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SESSION_ID()")) {
                assertThat(rs.next()).isTrue();
                blockerSessionId = rs.getInt(1);
            }

            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                            "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }

            Future<NotificationJournal.NotificationOutboxDispatchResult> waiting =
                    executor.submit(() -> second.dispatchPendingBatch(10));
            awaitBlockedSessions(blockerSessionId, 1);
            assertThat(waiting.isDone()).isFalse();

            try (Connection c = dataSource.getConnection();
                    PreparedStatement delete =
                            c.prepareStatement("DELETE FROM clever_notification_outbox WHERE gateway_id=?");
                    PreparedStatement makeDue = c.prepareStatement(
                            "UPDATE clever_notification_outbox SET next_attempt_at=? WHERE gateway_id=?")) {
                delete.setString(1, "gateway-fence-old-due");
                assertThat(delete.executeUpdate()).isEqualTo(1);

                long dueAt = System.currentTimeMillis() + 20L;
                makeDue.setLong(1, dueAt);
                makeDue.setString(2, "gateway-fence-becomes-due");
                assertThat(makeDue.executeUpdate()).isEqualTo(1);
                while (System.currentTimeMillis() <= dueAt) {
                    Thread.sleep(1L);
                }
            }

            blocker.commit();

            NotificationJournal.NotificationOutboxDispatchResult result = waiting.get(5, TimeUnit.SECONDS);
            assertThat(result.dispatched()).isEqualTo(1);
            assertThat(result.processed()).isEqualTo(1);
            assertThat(result.publishFenceAcquired()).isTrue();
        }

        assertThat(outboxCount()).isZero();
        assertThat(first.readAfter(0, 10))
                .extracting(NotificationEvent::gatewayId)
                .containsExactly("gateway-fence-becomes-due");
    }

    @Test
    void competingReplicasExposeFencedEmptyRace() throws Exception {
        insertOutbox("gateway-fenced-empty-race");

        try (Connection blocker = dataSource.getConnection()) {
            int blockerSessionId;
            try (Statement st = blocker.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SESSION_ID()")) {
                assertThat(rs.next()).isTrue();
                blockerSessionId = rs.getInt(1);
            }

            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                            "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }

            CountDownLatch start = new CountDownLatch(1);
            Future<NotificationJournal.NotificationOutboxDispatchResult> one = executor.submit(() -> {
                start.await();
                return first.dispatchPendingBatch(10);
            });
            Future<NotificationJournal.NotificationOutboxDispatchResult> two = executor.submit(() -> {
                start.await();
                return second.dispatchPendingBatch(10);
            });
            start.countDown();

            awaitBlockedSessions(blockerSessionId, 2);
            blocker.commit();

            NotificationJournal.NotificationOutboxDispatchResult firstResult = one.get(5, TimeUnit.SECONDS);
            NotificationJournal.NotificationOutboxDispatchResult secondResult = two.get(5, TimeUnit.SECONDS);

            assertThat(firstResult.dispatched() + secondResult.dispatched()).isEqualTo(1);
            assertThat(firstResult.processed() + secondResult.processed()).isEqualTo(1);
            assertThat(firstResult.publishFenceAcquired()).isTrue();
            assertThat(secondResult.publishFenceAcquired()).isTrue();
            assertThat(firstResult.publishFencePhaseTimingsAvailable()).isTrue();
            assertThat(secondResult.publishFencePhaseTimingsAvailable()).isTrue();
            assertThat(java.util.List.of(firstResult.processed(), secondResult.processed()))
                    .containsExactlyInAnyOrder(0, 1);

            NotificationJournal.NotificationOutboxDispatchResult emptyResult =
                    firstResult.processed() == 0 ? firstResult : secondResult;
            assertThat(emptyResult.publishFenceJournalMutationNanos()).isZero();
            assertThat(emptyResult.publishFencePrepareNanos() + emptyResult.publishFenceFinalizeNanos())
                    .isEqualTo(emptyResult.publishFenceHoldNanos());
        }

        assertThat(outboxCount()).isZero();
        assertThat(first.readAfter(0, 10)).hasSize(1);
    }

    @Test
    void emptyOutboxDoesNotAcquireGlobalPublishFence() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_notification_publish_fence WHERE id=1"))
                    .isEqualTo(1);
        }

        assertThat(first.dispatchPending(10)).isZero();

        insertOutbox("gateway-needs-fence");
        assertThatThrownBy(() -> first.dispatchPending(10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publish fence row is missing");
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    void delayedOutboxPromotionStartsRetentionClockAtJournalPublication() throws Exception {
        long historicalCreatedAt = 1L;
        insertOutbox("gateway-delayed", historicalCreatedAt);
        long beforeDispatch = System.currentTimeMillis();

        assertThat(first.dispatchPending(10)).isEqualTo(1);

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT created_at,published_at FROM clever_notification_event")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("created_at")).isEqualTo(historicalCreatedAt);
            assertThat(rs.getLong("published_at")).isGreaterThanOrEqualTo(beforeDispatch);
            assertThat(rs.next()).isFalse();
        }

        assertThat(first.deleteOlderThan(beforeDispatch - 1)).isZero();
        assertThat(first.readAfter(0, 10)).hasSize(1);
    }

    @Test
    void burstWorkloadPublishesFullAndPartialFenceOccupancy() throws Exception {
        for (int i = 0; i < 18; i++) {
            insertOutbox("gateway-burst-" + i);
        }

        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher dispatcher = new NotificationOutboxDispatcher(
                first,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), Duration.ofHours(1), 8, 4),
                metrics);

        assertThat(dispatcher.runOnce()).isEqualTo(18);

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_publish_fence_batches_total 3");
        assertThat(text).contains("clever_notification_outbox_dispatch_outside_fence_duration_seconds_count 3");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"prepare\"} 3");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"journal_mutation\"} 3");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"finalize\"} 3");
        assertThat(text).contains("clever_notification_outbox_publish_fence_processed_rows_total 18");
        assertThat(text).contains("clever_notification_outbox_publish_fence_promoted_rows_total 18");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"full\"} 2");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"partial\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_batch_size 8");
        assertThat(text).contains("clever_notification_outbox_dispatch_max_batches_per_run 4");
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"} 1");
        assertThat(text)
                .doesNotContain("clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"}");
        assertThat(outboxCount()).isZero();
        assertThat(first.readAfter(0, 32)).hasSize(18);
        dispatcher.close();
    }

    @Test
    void competingReplicasKeepFullFenceOccupancyWhileBacklogCanFillBothBatches() throws Exception {
        for (int i = 0; i < 17; i++) {
            insertOutbox("gateway-replica-burst-" + i);
        }

        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        NotificationOutboxDispatcher firstDispatcher = new NotificationOutboxDispatcher(
                first,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), Duration.ofHours(1), 8, 1),
                metrics);
        NotificationOutboxDispatcher secondDispatcher = new NotificationOutboxDispatcher(
                second,
                new NotificationOutboxDispatcherSettings(Duration.ofSeconds(1), Duration.ofHours(1), 8, 1),
                metrics);

        try (Connection blocker = dataSource.getConnection()) {
            int blockerSessionId;
            try (Statement st = blocker.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SESSION_ID()")) {
                assertThat(rs.next()).isTrue();
                blockerSessionId = rs.getInt(1);
            }

            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                            "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
                    ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
            }

            CountDownLatch start = new CountDownLatch(1);
            Future<Integer> one = executor.submit(() -> {
                start.await();
                return firstDispatcher.runOnce();
            });
            Future<Integer> two = executor.submit(() -> {
                start.await();
                return secondDispatcher.runOnce();
            });
            start.countDown();

            awaitBlockedSessions(blockerSessionId, 2);
            blocker.commit();

            assertThat(one.get(5, TimeUnit.SECONDS)).isEqualTo(8);
            assertThat(two.get(5, TimeUnit.SECONDS)).isEqualTo(8);
        }

        assertThat(outboxCount()).isEqualTo(1);
        assertThat(firstDispatcher.runOnce()).isEqualTo(1);

        String text = metrics.prometheus();
        assertThat(text).contains("clever_notification_outbox_publish_fence_batches_total 3");
        assertThat(text).contains("clever_notification_outbox_dispatch_outside_fence_duration_seconds_count 3");
        assertThat(text).contains("clever_notification_outbox_publish_fence_processed_rows_total 17");
        assertThat(text).contains("clever_notification_outbox_publish_fence_promoted_rows_total 17");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"full\"} 2");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"singleton\"} 1");
        assertThat(text)
                .doesNotContain("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"empty\"}");
        assertThat(text)
                .doesNotContain(
                        "clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"partial\"}");
        assertThat(text)
                .contains("clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"} 2");
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_max_batches_per_run 1");
        assertThat(outboxCount()).isZero();
        assertThat(first.readAfter(0, 32)).hasSize(17);

        firstDispatcher.close();
        secondDispatcher.close();
    }

    @Test
    void onePromotionBatchSharesPublicationTimestamp() throws Exception {
        insertOutbox("gateway-batch-time-1");
        insertOutbox("gateway-batch-time-2");

        NotificationJournal.NotificationOutboxDispatchResult result = first.dispatchPendingBatch(10);
        assertThat(result.dispatched()).isEqualTo(2);
        assertThat(result.processed()).isEqualTo(2);
        assertThat(result.publishFencePhaseTimingsAvailable()).isTrue();
        assertThat(result.publishFencePrepareNanos()
                        + result.publishFenceJournalMutationNanos()
                        + result.publishFenceFinalizeNanos())
                .isEqualTo(result.publishFenceHoldNanos());

        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*),COUNT(DISTINCT published_at) FROM clever_notification_event")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(2);
            assertThat(rs.getInt(2)).isEqualTo(1);
        }
    }

    @Test
    void outboxStatusSeparatesDeferredPoisonFromReadyBacklog() throws Exception {
        insertPoison("gateway-status-poison", 0);

        NotificationJournal.NotificationOutboxDispatchResult poison = first.dispatchPendingBatch(8);
        assertThat(poison.dispatched()).isZero();
        assertThat(poison.processed()).isEqualTo(1);

        long statusBefore = System.currentTimeMillis();
        NotificationJournal.NotificationOutboxStatus deferredOnly = first.outboxStatus();
        long statusAfter = System.currentTimeMillis();
        assertThat(deferredOnly.pending()).isEqualTo(1);
        assertThat(deferredOnly.deferred()).isEqualTo(1);
        assertThat(deferredOnly.ready()).isZero();
        assertThat(deferredOnly.oldestReadyCreatedAt()).isNull();
        assertThat(deferredOnly.observedAt()).isBetween(statusBefore, statusAfter);

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE clever_notification_outbox SET created_at=? WHERE gateway_id=?")) {
            ps.setLong(1, 1L);
            ps.setString(2, "gateway-status-poison");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        long readyCreatedAt = Math.max(2L, System.currentTimeMillis() - 1L);
        insertOutbox("gateway-status-ready", readyCreatedAt);

        NotificationJournal.NotificationOutboxStatus mixed = first.outboxStatus();
        assertThat(mixed.pending()).isEqualTo(2);
        assertThat(mixed.deferred()).isEqualTo(1);
        assertThat(mixed.ready()).isEqualTo(1);
        assertThat(mixed.oldestCreatedAt()).isEqualTo(1L);
        assertThat(mixed.oldestReadyCreatedAt()).isEqualTo(readyCreatedAt);
    }

    @Test
    void readyAgeUsesEligibilityBoundaryInsteadOfOriginalPoisonCreationTime() throws Exception {
        long eligibleSince = System.currentTimeMillis() - 1_000L;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_notification_outbox
                     (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,
                      next_attempt_at,dispatch_attempts)
                     VALUES (?,?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, "UNKNOWN_EVENT");
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "gateway-ready-age-poison");
            ps.setString(5, "[]");
            ps.setLong(6, 1L);
            ps.setLong(7, eligibleSince);
            ps.setInt(8, 1);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        NotificationJournal.NotificationOutboxStatus status = first.outboxStatus();

        assertThat(status.pending()).isEqualTo(1);
        assertThat(status.deferred()).isZero();
        assertThat(status.ready()).isEqualTo(1);
        assertThat(status.oldestCreatedAt()).isEqualTo(1L);
        assertThat(status.oldestReadySince()).isEqualTo(eligibleSince);
        assertThat(status.oldestReadyCreatedAt()).isEqualTo(eligibleSince);
    }

    @Test
    void poisonRowIsDeferredWithoutBlockingHealthyRows() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_notification_outbox
                     (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,next_attempt_at)
                     VALUES (?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, "UNKNOWN_EVENT");
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "gateway-poison");
            ps.setString(5, "[]");
            long now = System.currentTimeMillis();
            ps.setLong(6, now);
            ps.setLong(7, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        insertOutbox("gateway-healthy");
        long before = System.currentTimeMillis();

        assertThat(first.dispatchPending(10)).isEqualTo(1);
        assertThat(first.readAfter(0, 10))
                .extracting(NotificationEvent::gatewayId)
                .containsExactly("gateway-healthy");

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts,next_attempt_at,last_error "
                        + "FROM clever_notification_outbox WHERE gateway_id='gateway-poison'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(1);
            assertThat(rs.getLong("next_attempt_at")).isGreaterThan(before);
            assertThat(rs.getString("last_error")).isEqualTo("IllegalArgumentException");
            assertThat(rs.next()).isFalse();
        }

        assertThat(first.dispatchPending(10)).isZero();
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    void poisonOnlyBatchReportsProcessedSoDispatcherCanContinue() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_notification_outbox
                     (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,next_attempt_at)
                     VALUES (?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, "UNKNOWN_EVENT");
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "gateway-poison-only");
            ps.setString(5, "[]");
            long now = System.currentTimeMillis();
            ps.setLong(6, now);
            ps.setLong(7, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        NotificationJournal.NotificationOutboxDispatchResult result = first.dispatchPendingBatch(1);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        assertThat(result.publishFenceAcquired()).isTrue();
        assertThat(result.publishFenceWaitNanos()).isGreaterThanOrEqualTo(0L);
        assertThat(result.publishFenceHoldNanos()).isGreaterThanOrEqualTo(0L);
        assertThat(outboxCount()).isEqualTo(1);
    }

    @Test
    void poisonRetryBackoffStartsAfterValidationCompletes() throws Exception {
        insertPoison("gateway-poison-backoff", 0);
        AtomicLong outboxReadReturnedAt = new AtomicLong();
        JdbcNotificationJournal journal = new JdbcNotificationJournal(
                delayingOutboxReadDataSource(dataSource, 750L, outboxReadReturnedAt),
                SecretCipher.fromBase64(Optional.empty()));

        NotificationJournal.NotificationOutboxDispatchResult result = journal.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        assertThat(outboxReadReturnedAt.get()).isPositive();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT next_attempt_at FROM clever_notification_outbox WHERE gateway_id=?")) {
            ps.setString(1, "gateway-poison-backoff");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isGreaterThanOrEqualTo(outboxReadReturnedAt.get() + 5_000L);
            }
        }
    }

    @Test
    void retryingPoisonBackoffAlsoStartsAfterValidationCompletes() throws Exception {
        insertPoison("gateway-poison-retry-backoff", 1);
        AtomicLong outboxReadReturnedAt = new AtomicLong();
        JdbcNotificationJournal journal = new JdbcNotificationJournal(
                delayingOutboxReadDataSource(dataSource, 750L, outboxReadReturnedAt),
                SecretCipher.fromBase64(Optional.empty()));

        NotificationJournal.NotificationOutboxDispatchResult result = journal.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        assertThat(result.publishFenceAcquired()).isFalse();
        assertThat(outboxReadReturnedAt.get()).isPositive();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT dispatch_attempts,next_attempt_at FROM clever_notification_outbox WHERE gateway_id=?")) {
            ps.setString(1, "gateway-poison-retry-backoff");
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
                assertThat(rs.getLong(2)).isGreaterThanOrEqualTo(outboxReadReturnedAt.get() + 10_000L);
            }
        }
    }

    @Test
    void retryingPoisonOnlyBatchDoesNotNeedGlobalPublishFence() throws Exception {
        insertPoison("gateway-poison-retry", 1);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_notification_publish_fence WHERE id=1"))
                    .isEqualTo(1);
        }

        NotificationJournal.NotificationOutboxDispatchResult result = first.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        assertThat(result.publishFenceAcquired()).isFalse();
        assertThat(result.publishFenceWaitNanos()).isZero();
        assertThat(result.publishFenceHoldNanos()).isZero();
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts FROM clever_notification_outbox "
                        + "WHERE gateway_id='gateway-poison-retry'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(2);
        }
    }

    @Test
    void retryRaceDoesNotFallThroughToGlobalFenceWhenRowDisappears() throws Exception {
        insertPoison("gateway-poison-retry-race", 1);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_notification_publish_fence WHERE id=1"))
                    .isEqualTo(1);
        }

        try (Connection blocker = dataSource.getConnection()) {
            int blockerSessionId;
            try (Statement st = blocker.createStatement();
                    ResultSet rs = st.executeQuery("SELECT SESSION_ID()")) {
                assertThat(rs.next()).isTrue();
                blockerSessionId = rs.getInt(1);
            }

            blocker.setAutoCommit(false);
            try (PreparedStatement ps = blocker.prepareStatement(
                    "SELECT id FROM clever_notification_outbox WHERE gateway_id=? FOR UPDATE")) {
                ps.setString(1, "gateway-poison-retry-race");
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                }
            }

            Future<NotificationJournal.NotificationOutboxDispatchResult> waiting =
                    executor.submit(() -> second.dispatchPendingBatch(10));
            awaitBlockedSessions(blockerSessionId, 1);
            assertThat(waiting.isDone()).isFalse();

            try (PreparedStatement ps =
                    blocker.prepareStatement("DELETE FROM clever_notification_outbox WHERE gateway_id=?")) {
                ps.setString(1, "gateway-poison-retry-race");
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            blocker.commit();

            NotificationJournal.NotificationOutboxDispatchResult result = waiting.get(5, TimeUnit.SECONDS);
            assertThat(result.dispatched()).isZero();
            assertThat(result.processed()).isZero();
            assertThat(result.publishFenceAcquired()).isFalse();
        }

        assertThat(outboxCount()).isZero();
    }

    @Test
    void retryProbeRefreshesEligibilityBeforeLockingOutboxRows() throws Exception {
        insertPoison("gateway-poison-probe-delay", 1);
        insertOutbox("gateway-healthy-probe-delay");
        long healthyDueAt = System.currentTimeMillis() + 200L;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "UPDATE clever_notification_outbox SET next_attempt_at=? WHERE gateway_id=?")) {
            ps.setLong(1, healthyDueAt);
            ps.setString(2, "gateway-healthy-probe-delay");
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_notification_publish_fence WHERE id=1"))
                    .isEqualTo(1);
        }

        JdbcNotificationJournal journal = new JdbcNotificationJournal(
                delayingRetryProbeDataSource(dataSource, 750L), SecretCipher.fromBase64(Optional.empty()));

        assertThatThrownBy(() -> journal.dispatchPendingBatch(10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publish fence row is missing");

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts FROM clever_notification_outbox "
                        + "WHERE gateway_id='gateway-poison-probe-delay'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        assertThat(outboxCount()).isEqualTo(2);
    }

    @Test
    void retryProbeRollsBackBeforeFenceWhenBatchContainsHealthyRow() throws Exception {
        insertPoison("gateway-poison-mixed", 1);
        insertOutbox("gateway-healthy-mixed");
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("DELETE FROM clever_notification_publish_fence WHERE id=1"))
                    .isEqualTo(1);
        }

        assertThatThrownBy(() -> first.dispatchPendingBatch(10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("publish fence row is missing");

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts FROM clever_notification_outbox "
                        + "WHERE gateway_id='gateway-poison-mixed'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
        assertThat(outboxCount()).isEqualTo(2);
    }

    @Test
    void mixedBatchBatchesHealthyDeletesAndPoisonDeferrals() throws Exception {
        insertPoison("gateway-poison-batch-1", 0);
        insertPoison("gateway-poison-batch-2", 0);
        insertOutbox("gateway-healthy-batch-1");
        insertOutbox("gateway-healthy-batch-2");

        NotificationJournal.NotificationOutboxDispatchResult result = first.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isEqualTo(2);
        assertThat(result.processed()).isEqualTo(4);
        assertThat(result.publishFenceAcquired()).isTrue();
        assertThat(result.publishFenceWaitNanos()).isGreaterThanOrEqualTo(0L);
        assertThat(result.publishFenceHoldNanos()).isGreaterThanOrEqualTo(0L);
        assertThat(first.readAfter(0, 10))
                .extracting(NotificationEvent::gatewayId)
                .containsExactly("gateway-healthy-batch-1", "gateway-healthy-batch-2");
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT gateway_id,dispatch_attempts FROM clever_notification_outbox ORDER BY gateway_id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("gateway_id")).isEqualTo("gateway-poison-batch-1");
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(1);
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("gateway_id")).isEqualTo("gateway-poison-batch-2");
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(1);
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void promotionReusesCurrentKeyCiphertextAfterValidation() throws Exception {
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcNotificationJournal journal = new JdbcNotificationJournal(dataSource, cipher);
        String entityKeyEnc = cipher.encrypt("resource://secret");
        String payloadEnc = cipher.encrypt("{\"value\":42}");
        long now = System.currentTimeMillis();

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,entity_id,entity_key_enc,server_ids_json,payload_enc,
                 created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, NotificationEventType.RESOURCE_UPDATED.name());
            ps.setString(2, NotificationEventType.RESOURCE_UPDATED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "resource-1");
            ps.setString(5, entityKeyEnc);
            ps.setString(6, "[]");
            ps.setString(7, payloadEnc);
            ps.setLong(8, now);
            ps.setLong(9, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(journal.dispatchPending(10)).isEqualTo(1);

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT entity_key_enc,payload_enc FROM clever_notification_event")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("entity_key_enc")).isEqualTo(entityKeyEnc);
            assertThat(rs.getString("payload_enc")).isEqualTo(payloadEnc);
            assertThat(rs.next()).isFalse();
        }

        NotificationEvent restored = journal.readAfter(0, 10).getFirst();
        assertThat(restored.type()).isEqualTo(NotificationEventType.RESOURCE_UPDATED);
        assertThat(restored.entityId()).isEqualTo("resource-1");
        assertThat(restored.entityKey()).isEqualTo("resource://secret");
        assertThat(restored.payload().path("value").asInt()).isEqualTo(42);
    }

    @Test
    void promotionUpgradesLegacyCiphertextToCurrentEnvelope() throws Exception {
        byte[] key = new byte[32];
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(key)));
        JdbcNotificationJournal journal = new JdbcNotificationJournal(dataSource, cipher);
        String entityKeyEnc = legacyEnvelope(key, "resource://legacy");
        String payloadEnc = legacyEnvelope(key, "{\"value\":7}");
        long now = System.currentTimeMillis();

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,entity_id,entity_key_enc,server_ids_json,payload_enc,
                 created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, NotificationEventType.RESOURCE_UPDATED.name());
            ps.setString(2, NotificationEventType.RESOURCE_UPDATED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "resource-legacy");
            ps.setString(5, entityKeyEnc);
            ps.setString(6, "[]");
            ps.setString(7, payloadEnc);
            ps.setLong(8, now);
            ps.setLong(9, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(journal.dispatchPending(10)).isEqualTo(1);

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT entity_key_enc,payload_enc FROM clever_notification_event")) {
            assertThat(rs.next()).isTrue();
            String promotedEntity = rs.getString("entity_key_enc");
            String promotedPayload = rs.getString("payload_enc");
            assertThat(promotedEntity)
                    .startsWith(cipher.currentEnvelopePrefix())
                    .isNotEqualTo(entityKeyEnc);
            assertThat(promotedPayload)
                    .startsWith(cipher.currentEnvelopePrefix())
                    .isNotEqualTo(payloadEnc);
            assertThat(cipher.decrypt(promotedEntity)).isEqualTo("resource://legacy");
            assertThat(cipher.decrypt(promotedPayload)).isEqualTo("{\"value\":7}");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void currentKeyCiphertextIsStillValidatedBeforeReuse() throws Exception {
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcNotificationJournal journal = new JdbcNotificationJournal(dataSource, cipher);
        String malformed = "v2:" + cipher.currentKeyId() + ":not-valid-ciphertext";
        long now = System.currentTimeMillis();

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,entity_id,server_ids_json,payload_enc,
                 created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, NotificationEventType.RESOURCE_UPDATED.name());
            ps.setString(2, NotificationEventType.RESOURCE_UPDATED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "resource-poison");
            ps.setString(5, "[]");
            ps.setString(6, malformed);
            ps.setLong(7, now);
            ps.setLong(8, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        NotificationJournal.NotificationOutboxDispatchResult result = journal.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT dispatch_attempts,last_error FROM clever_notification_outbox "
                        + "WHERE entity_id='resource-poison'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(1);
            assertThat(rs.getString("last_error")).isEqualTo("IllegalStateException");
        }
    }

    @Test
    void malformedServerIdsJsonIsDeferredAsPoison() throws Exception {
        long now = System.currentTimeMillis();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, NotificationEventType.TOOLS_LIST_CHANGED.name());
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "gateway-invalid-server-ids");
            ps.setString(5, "{not-an-array}");
            ps.setLong(6, now);
            ps.setLong(7, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        NotificationJournal.NotificationOutboxDispatchResult result = first.dispatchPendingBatch(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.processed()).isEqualTo(1);
        assertThat(outboxCount()).isEqualTo(1);
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT dispatch_attempts,last_error FROM clever_notification_outbox "
                        + "WHERE gateway_id='gateway-invalid-server-ids'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("dispatch_attempts")).isEqualTo(1);
            assertThat(rs.getString("last_error")).isNotBlank();
        }
    }

    @Test
    void serverIdsValidationPreservesTolerantArraySemantics() throws Exception {
        long now = System.currentTimeMillis();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, NotificationEventType.TOOLS_LIST_CHANGED.name());
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, "gateway-mixed-server-ids");
            ps.setString(5, "[\"server-1\",null,42,{\"ignored\":true},\"server-1\",\" \"]");
            ps.setLong(6, now);
            ps.setLong(7, now);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }

        assertThat(first.dispatchPending(10)).isEqualTo(1);

        NotificationEvent event = first.readAfter(0, 10).getFirst();
        assertThat(event.serverIds()).containsExactly("server-1");
    }

    @Test
    void journalInsertFailureRollsBackOutboxDelete() throws Exception {
        insertOutbox("gateway-rollback");
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_event");
        }

        assertThatThrownBy(() -> first.dispatchPending(10)).isInstanceOf(Exception.class);
        assertThat(outboxCount()).isEqualTo(1);
    }

    private static int indexContaining(List<String> values, String fragment) {
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i).contains(fragment)) return i;
        }
        return -1;
    }

    private static DataSource delayingRetryProbeDataSource(DataSource delegate, long delayMillis) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        Object value = method.invoke(delegate, args);
                        if ("getConnection".equals(method.getName()) && value instanceof Connection connection) {
                            return delayingRetryProbeConnection(connection, delayMillis);
                        }
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static Connection delayingRetryProbeConnection(Connection delegate, long delayMillis) {
        return (Connection) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    try {
                        Object value = method.invoke(delegate, args);
                        if ("prepareStatement".equals(method.getName())
                                && args != null
                                && args.length > 0
                                && args[0] instanceof String sql
                                && sql.contains("SELECT dispatch_attempts FROM clever_notification_outbox")
                                && value instanceof PreparedStatement statement) {
                            return delayingStatement(statement, delayMillis);
                        }
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static PreparedStatement delayingStatement(PreparedStatement delegate, long delayMillis) {
        return (PreparedStatement) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    try {
                        if ("executeQuery".equals(method.getName())) Thread.sleep(delayMillis);
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static DataSource delayingOutboxReadDataSource(
            DataSource delegate, long delayMillis, AtomicLong outboxReadReturnedAt) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    try {
                        Object value = method.invoke(delegate, args);
                        if ("getConnection".equals(method.getName()) && value instanceof Connection connection) {
                            return delayingOutboxReadConnection(connection, delayMillis, outboxReadReturnedAt);
                        }
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static Connection delayingOutboxReadConnection(
            Connection delegate, long delayMillis, AtomicLong outboxReadReturnedAt) {
        return (Connection) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    try {
                        Object value = method.invoke(delegate, args);
                        if ("prepareStatement".equals(method.getName())
                                && args != null
                                && args.length > 0
                                && args[0] instanceof String sql
                                && sql.contains("ORDER BY next_attempt_at,id LIMIT ? FOR UPDATE")
                                && value instanceof PreparedStatement statement) {
                            return delayingOutboxReadStatement(statement, delayMillis, outboxReadReturnedAt);
                        }
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static PreparedStatement delayingOutboxReadStatement(
            PreparedStatement delegate, long delayMillis, AtomicLong outboxReadReturnedAt) {
        return (PreparedStatement) Proxy.newProxyInstance(
                JdbcNotificationOutboxDispatchTest.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    try {
                        if ("executeQuery".equals(method.getName())) {
                            Thread.sleep(delayMillis);
                            Object value = method.invoke(delegate, args);
                            outboxReadReturnedAt.set(System.currentTimeMillis());
                            return value;
                        }
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static DataSource blockingConnectionDataSource(
            DataSource delegate, CountDownLatch connectionRequested, CountDownLatch allowConnection) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        connectionRequested.countDown();
                        if (!allowConnection.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("timed out waiting to release synthetic connection acquisition");
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static DataSource recordingDataSource(DataSource delegate, List<String> preparedSql) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    try {
                        Object value = method.invoke(delegate, args);
                        if ("getConnection".equals(method.getName()) && value instanceof Connection connection) {
                            return recordingConnection(connection, preparedSql);
                        }
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static Connection recordingConnection(Connection delegate, List<String> preparedSql) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && args != null
                            && args.length > 0
                            && args[0] instanceof String sql) {
                        preparedSql.add(sql.replaceAll("\\s+", " ").trim());
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static String legacyEnvelope(byte[] key, String plaintext) throws Exception {
        byte[] nonce = new byte[12];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

    private void awaitBlockedSessions(int blockerSessionId, int expected) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        while (System.nanoTime() < deadlineNanos) {
            try (Connection observer = dataSource.getConnection();
                    PreparedStatement ps = observer.prepareStatement(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID=?")) {
                ps.setInt(1, blockerSessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    if (rs.getInt(1) >= expected) return;
                }
            }
            Thread.sleep(10L);
        }
        throw new AssertionError(
                "expected " + expected + " dispatch session(s) to block on the notification publish fence");
    }

    private void insertPoison(String gatewayId, int attempts) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_notification_outbox
                     (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,
                      next_attempt_at,dispatch_attempts)
                     VALUES (?,?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, "UNKNOWN_EVENT");
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, gatewayId);
            ps.setString(5, "[]");
            long now = System.currentTimeMillis();
            ps.setLong(6, now);
            ps.setLong(7, now);
            ps.setInt(8, attempts);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private void insertOutbox(String gatewayId) throws Exception {
        insertOutbox(gatewayId, System.currentTimeMillis());
    }

    private void insertOutbox(String gatewayId, long createdAt) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                     INSERT INTO clever_notification_outbox
                     (event_type,required_permission,visibility,gateway_id,server_ids_json,created_at,next_attempt_at)
                     VALUES (?,?,?,?,?,?,?)
                     """)) {
            ps.setString(1, NotificationEventType.TOOLS_LIST_CHANGED.name());
            ps.setString(2, NotificationEventType.TOOLS_LIST_CHANGED.defaultPermission());
            ps.setString(3, "public");
            ps.setString(4, gatewayId);
            ps.setString(5, "[]");
            ps.setLong(6, createdAt);
            ps.setLong(7, createdAt);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private int outboxCount() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }
}
