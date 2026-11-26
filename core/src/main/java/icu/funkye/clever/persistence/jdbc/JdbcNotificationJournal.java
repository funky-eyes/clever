package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.subscriptions.NotificationEvent;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.subscriptions.NotificationJournal;
import icu.funkye.clever.tasks.TaskStatusFingerprint;
import icu.funkye.clever.tasks.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** JDBC-backed ordered event journal suitable for multi-replica notification fan-out. */
public final class JdbcNotificationJournal implements NotificationJournal {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcNotificationJournal.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long POISON_RETRY_BASE_MILLIS = 5_000L;
    private static final long POISON_RETRY_MAX_MILLIS = 60_000L;
    private static final String EVENT_INSERT_SQL =
            """
            INSERT INTO clever_notification_event
            (event_type,required_permission,visibility,team_id,owner_id,subject_id,gateway_id,entity_id,
             entity_key_enc,server_ids_json,payload_enc,created_at,published_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;
    private static final String OUTBOX_SELECT_COLUMNS =
            "id,event_type,required_permission,visibility,team_id,owner_id,subject_id,gateway_id,entity_id,"
                    + "entity_key_enc,server_ids_json,payload_enc,created_at,dispatch_attempts";
    private static final String OUTBOX_LOCK_SQL =
            "SELECT " + OUTBOX_SELECT_COLUMNS + " FROM clever_notification_outbox "
                    + "WHERE next_attempt_at<=? ORDER BY next_attempt_at,id LIMIT ? FOR UPDATE";
    private static final String PUBLISH_FENCE_LOCK_SQL =
            "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE";
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcNotificationJournal(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
    }

    /**
     * Durable Task state and notification are committed in one database
     * transaction, reusing the existing transactional outbox and lease fences.
     * The global journal sequence is allocated later by the replica-safe
     * outbox dispatcher, never while holding a Task row lock.
     */
    @Override
    public Optional<Boolean> commitTaskStateWithOutbox(
            TaskStore tasks,
            String taskId,
            String pollOwner,
            Instant observedUpstreamUpdatedAt,
            String fingerprint,
            long now,
            NotificationEventDraft event)
            throws Exception {
        if (!(tasks instanceof JdbcTaskStore jdbc) || !jdbc.sharesDataSource(dataSource)) {
            return Optional.empty();
        }
        Objects.requireNonNull(observedUpstreamUpdatedAt, "upstream observation timestamp");
        Objects.requireNonNull(fingerprint, "Task fingerprint");
        Objects.requireNonNull(event, "Task notification");
        JsonNode payload = event.payload();
        if (event.type() != NotificationEventType.TASK_UPDATED
                || !Objects.equals(event.entityId(), taskId)
                || payload == null
                || !payload.isObject()
                || !Objects.equals(payload.path("taskId").textValue(), taskId)) {
            throw new IllegalArgumentException("Task outbox event must match its bound Task ID");
        }
        // A Task state and its published notification must describe exactly
        // the same observation. Hash outside the JDBC transaction to avoid
        // extending row locks for potentially large Tool results. The draft
        // constructor has already copied the payload into private state.
        if (!Objects.equals(fingerprint, TaskStatusFingerprint.of(payload))) {
            throw new IllegalArgumentException("Task outbox payload does not match its persisted fingerprint");
        }

        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                if (jdbc.updateFingerprintInTransaction(
                                c, taskId, pollOwner, observedUpstreamUpdatedAt, fingerprint, now)
                        != 1) {
                    c.rollback();
                    return Optional.of(false);
                }
                // An event is durable if and only if its exact fingerprint is
                // durable. If encryption, constraint or INSERT fails, rollback
                // both rows and leave the lease eligible for a safe retry.
                enqueueOutbox(c, secretCipher, event);
                c.commit();
                return Optional.of(true);
            } catch (Exception | Error failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:117",
                        failure);
                try {
                    c.rollback();
                } catch (Exception rollbackError) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:123",
                            rollbackError);
                    failure.addSuppressed(rollbackError);
                }
                throw failure;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    @Override
    public long publish(NotificationEventDraft value) throws Exception {
        PreparedDraft prepared = prepareDraft(secretCipher, value);
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                lockPublishFence(c);
                long sequence = insertPreparedEvent(c, prepared);
                c.commit();
                return sequence;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:147", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    /**
     * Enqueue an event on the caller's transaction. The caller owns commit/rollback, allowing the business mutation
     * and its durable invalidation to become visible atomically.
     */
    static void enqueueOutbox(Connection c, SecretCipher secretCipher, NotificationEventDraft value) throws Exception {
        String sql =
                """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,team_id,owner_id,subject_id,gateway_id,entity_id,
                 entity_key_enc,server_ids_json,payload_enc,created_at,next_attempt_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindDraft(ps, secretCipher, value);
            ps.setLong(13, value.createdAt());
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("notification outbox insert did not affect one row");
            }
        }
    }

    /**
     * Atomically promote pending outbox rows into the ordered journal. The publish fence is held in the same
     * transaction as row locking, journal inserts and outbox deletes, so concurrent replicas cannot duplicate a row
     * and a crash cannot leave a deleted outbox row without its journal event.
     */
    @Override
    public int dispatchPending(int limit) throws Exception {
        return dispatchPendingBatch(limit).dispatched();
    }

    @Override
    public NotificationOutboxDispatchResult dispatchPendingBatch(int limit) throws Exception {
        if (limit <= 0) return new NotificationOutboxDispatchResult(0, 0);
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            // Eligibility is evaluated only after connection acquisition and transaction setup. A saturated pool or
            // slow connection reset must not leave this run using a stale due-row cutoff captured before it could
            // actually query the outbox.
            long now = System.currentTimeMillis();
            try {
                // Avoid taking the global publication fence on every idle scheduler tick. Deferred poison rows are
                // deliberately excluded until their retry time, allowing later healthy rows to make progress.
                Integer firstAttempts = firstPendingDispatchAttempts(c, now);
                if (firstAttempts == null) {
                    c.commit();
                    return new NotificationOutboxDispatchResult(0, 0);
                }

                // A retrying poison-only batch allocates no journal sequence, so it does not need the global publish
                // fence. Never acquire fence after locking outbox rows: during rolling upgrades an older replica still
                // uses fence -> outbox order, and reversing that order would create a cross-version deadlock.
                if (firstAttempts > 0) {
                    // The cheap retry probe may itself take time. Refresh eligibility before the locking read so rows
                    // that become due during the probe are not hidden behind a poison-only fast-path decision.
                    long retryEligibleAt = System.currentTimeMillis();
                    OutboxBatch retryBatch = readOutboxForUpdate(c, limit, retryEligibleAt);
                    if (retryBatch.entries().isEmpty() && !retryBatch.failures().isEmpty()) {
                        long retryDeferredAt = System.currentTimeMillis();
                        PoisonDeferSummary retrySummary =
                                deferOutboxFailures(c, retryBatch.failures(), retryDeferredAt);
                        c.commit();
                        logDeferredFailures(retrySummary);
                        return new NotificationOutboxDispatchResult(
                                0, retryBatch.failures().size());
                    }
                    // Another replica can defer/delete the retry row while this transaction waits on its outbox lock.
                    // If the locking read comes back empty, end the old transaction and re-probe from a fresh snapshot
                    // before involving the global publish fence. Otherwise a pure poison race becomes a false
                    // fenced-empty contention sample.
                    if (retryBatch.entries().isEmpty() && retryBatch.failures().isEmpty()) {
                        c.rollback();
                        Integer refreshedFirstAttempts = firstPendingDispatchAttempts(c, System.currentTimeMillis());
                        if (refreshedFirstAttempts == null) {
                            c.commit();
                            return new NotificationOutboxDispatchResult(0, 0);
                        }
                    } else {
                        // A repaired/healthy row is present. Release every outbox lock before returning to the
                        // canonical
                        // fence -> outbox lock order.
                        c.rollback();
                    }
                }

                // Prepare the statements used by every healthy promotion before acquiring the global publication
                // fence. Some JDBC drivers perform server-side prepare work here; none of it needs serialization.
                try (PreparedStatement fence = c.prepareStatement(PUBLISH_FENCE_LOCK_SQL);
                        PreparedStatement select = c.prepareStatement(OUTBOX_LOCK_SQL);
                        PreparedStatement insert = c.prepareStatement(EVENT_INSERT_SQL);
                        PreparedStatement delete =
                                c.prepareStatement("DELETE FROM clever_notification_outbox WHERE id=?")) {
                    // Prepare the fence statement before timing acquisition. Driver/server-side statement preparation
                    // is fence-external work and must not masquerade as cross-replica lock contention.
                    long fenceWaitStartedNanos = System.nanoTime();
                    lockPublishFence(fence);
                    long fenceAcquiredNanos = System.nanoTime();
                    long fenceWaitNanos = fenceAcquiredNanos - fenceWaitStartedNanos;
                    // Re-evaluate row eligibility after waiting for the publication fence. Rows can become due while
                    // another replica owns the fence; using the pre-wait cutoff would turn useful work into a false
                    // fenced-empty sample and delay it until the next dispatcher run.
                    long fenceEligibleAt = System.currentTimeMillis();
                    OutboxBatch batch = readOutboxForUpdate(select, limit, fenceEligibleAt);
                    if (batch.entries().isEmpty() && batch.failures().isEmpty()) {
                        long prepareDoneNanos = System.nanoTime();
                        c.commit();
                        long commitDoneNanos = System.nanoTime();
                        long fenceHoldNanos = commitDoneNanos - fenceAcquiredNanos;
                        return new NotificationOutboxDispatchResult(
                                0,
                                0,
                                true,
                                fenceWaitNanos,
                                fenceHoldNanos,
                                true,
                                prepareDoneNanos - fenceAcquiredNanos,
                                0L,
                                commitDoneNanos - prepareDoneNanos);
                    }

                    // Retry backoff starts when validation has actually failed, not from the earlier
                    // eligibility cutoff. Slow decrypt/validation work must not silently consume the retry delay.
                    long poisonDeferredAt = System.currentTimeMillis();
                    PoisonDeferSummary poisonSummary = deferOutboxFailures(c, batch.failures(), poisonDeferredAt);
                    long prepareDoneNanos = System.nanoTime();

                    // Every row in this batch becomes visible at the same commit boundary. Capture one publication
                    // timestamp immediately before the inserts instead of reading the wall clock once per row.
                    long publishedAt = System.currentTimeMillis();
                    int dispatched = 0;
                    for (OutboxEntry entry : batch.entries()) {
                        bindPreparedDraft(insert, entry.prepared());
                        insert.setLong(13, publishedAt);
                        if (insert.executeUpdate() != 1) {
                            throw new IllegalStateException("notification event insert did not affect one row");
                        }
                        delete.setLong(1, entry.id());
                        delete.addBatch();
                        dispatched++;
                    }
                    long journalMutationDoneNanos = System.nanoTime();
                    verifyBatchMutationCounts(
                            delete.executeBatch(), batch.entries().size(), "notification outbox delete");
                    c.commit();
                    long commitDoneNanos = System.nanoTime();
                    long fenceHoldNanos = commitDoneNanos - fenceAcquiredNanos;
                    logDeferredFailures(poisonSummary);
                    return new NotificationOutboxDispatchResult(
                            dispatched,
                            batch.entries().size() + batch.failures().size(),
                            true,
                            fenceWaitNanos,
                            fenceHoldNanos,
                            true,
                            prepareDoneNanos - fenceAcquiredNanos,
                            journalMutationDoneNanos - prepareDoneNanos,
                            commitDoneNanos - journalMutationDoneNanos);
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:317", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private static Integer firstPendingDispatchAttempts(Connection c, long now) throws Exception {
        try (PreparedStatement ps = c.prepareStatement("SELECT dispatch_attempts FROM clever_notification_outbox "
                + "WHERE next_attempt_at<=? ORDER BY next_attempt_at,id LIMIT 1")) {
            ps.setLong(1, now);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    @Override
    public NotificationOutboxStatus outboxStatus() throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT COUNT(*),"
                        + "SUM(CASE WHEN next_attempt_at>? THEN 1 ELSE 0 END),"
                        + "COALESCE(MAX(dispatch_attempts),0),"
                        + "MIN(created_at),"
                        + "MIN(CASE WHEN next_attempt_at<=? THEN "
                        + "CASE WHEN next_attempt_at>created_at THEN next_attempt_at ELSE created_at END END) "
                        + "FROM clever_notification_outbox")) {
            // Capture the logical observation boundary immediately before executing the status query, after
            // connection acquisition and statement preparation. The same timestamp drives ready/deferred
            // classification and is returned with the snapshot so downstream freshness/age evidence stays coherent.
            long observedAt = System.currentTimeMillis();
            ps.setLong(1, observedAt);
            ps.setLong(2, observedAt);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("notification outbox status returned no row");
                long pending = rs.getLong(1);
                long deferred = rs.getLong(2);
                long maxDispatchAttempts = rs.getLong(3);
                long oldest = rs.getLong(4);
                Long oldestCreatedAt = rs.wasNull() ? null : oldest;
                long oldestReady = rs.getLong(5);
                Long oldestReadySince = rs.wasNull() ? null : oldestReady;
                return new NotificationOutboxStatus(
                        pending, deferred, maxDispatchAttempts, oldestCreatedAt, oldestReadySince, observedAt);
            }
        }
    }

    private OutboxBatch readOutboxForUpdate(Connection c, int limit, long now) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(OUTBOX_LOCK_SQL)) {
            return readOutboxForUpdate(ps, limit, now);
        }
    }

    private OutboxBatch readOutboxForUpdate(PreparedStatement ps, int limit, long now) throws Exception {
        List<OutboxEntry> entries = new ArrayList<>(Math.min(limit, 256));
        List<OutboxFailure> failures = new ArrayList<>();
        ps.setLong(1, now);
        ps.setInt(2, limit);
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong("id");
                int attempts = rs.getInt("dispatch_attempts");
                try {
                    entries.add(new OutboxEntry(id, prepareOutboxDraft(rs)));
                } catch (Exception invalid) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:386",
                            invalid);
                    failures.add(new OutboxFailure(id, attempts, summarizeFailure(invalid)));
                }
            }
        }
        return new OutboxBatch(List.copyOf(entries), List.copyOf(failures));
    }

    private static PoisonDeferSummary deferOutboxFailures(Connection c, List<OutboxFailure> failures, long now)
            throws Exception {
        if (failures.isEmpty()) return null;
        int maxAttempt = 0;
        boolean warn = false;
        ArrayList<Long> sampleIds = new ArrayList<>(Math.min(failures.size(), 5));
        try (PreparedStatement ps = c.prepareStatement("UPDATE clever_notification_outbox "
                + "SET dispatch_attempts=?,next_attempt_at=?,last_error=? WHERE id=?")) {
            for (OutboxFailure failure : failures) {
                int attempts = failure.attempts() == Integer.MAX_VALUE ? Integer.MAX_VALUE : failure.attempts() + 1;
                long retryAt = saturatingAdd(now, retryDelayMillis(attempts));
                ps.setInt(1, attempts);
                ps.setLong(2, retryAt);
                ps.setString(3, failure.message());
                ps.setLong(4, failure.id());
                ps.addBatch();
                maxAttempt = Math.max(maxAttempt, attempts);
                warn |= shouldWarnPoisonAttempt(attempts);
                if (sampleIds.size() < 5) sampleIds.add(failure.id());
            }
            verifyBatchMutationCounts(ps.executeBatch(), failures.size(), "notification outbox poison defer");
        }
        return new PoisonDeferSummary(failures.size(), List.copyOf(sampleIds), maxAttempt, warn);
    }

    private static void logDeferredFailures(PoisonDeferSummary summary) {
        if (summary == null) return;
        String message = "Deferred " + summary.count()
                + " unreadable notification outbox row(s); sampleIds=" + summary.sampleIds()
                + ", maxAttempt=" + summary.maxAttempt();
        if (summary.warn()) LOG.warn(message);
        else LOG.debug(message);
    }

    private static void verifyBatchMutationCounts(int[] counts, int expected, String operation) {
        if (counts.length != expected) {
            throw new IllegalStateException(
                    operation + " returned " + counts.length + " results for " + expected + " rows");
        }
        for (int count : counts) {
            if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                throw new IllegalStateException(operation + " did not affect one row");
            }
        }
    }

    static boolean shouldWarnPoisonAttempt(int attempts) {
        return attempts > 0 && (attempts & (attempts - 1)) == 0;
    }

    private static long retryDelayMillis(int attempts) {
        int exponent = Math.min(Math.max(attempts - 1, 0), 4);
        return Math.min(POISON_RETRY_MAX_MILLIS, POISON_RETRY_BASE_MILLIS << exponent);
    }

    private static long saturatingAdd(long left, long right) {
        return right > 0 && left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    static String summarizeFailure(Exception failure) {
        // Do not persist exception messages here. Decode failures can originate after decrypting payload/entity-key
        // ciphertext, and parser messages may echo plaintext fragments into this intentionally non-secret column.
        String type = failure.getClass().getSimpleName();
        return type == null || type.isBlank() ? failure.getClass().getName() : type;
    }

    private PreparedDraft prepareOutboxDraft(ResultSet rs) throws Exception {
        NotificationEventType type = NotificationEventType.parse(rs.getString("event_type"));
        String rawServerIds = rs.getString("server_ids_json");
        validateServerIds(rawServerIds); // Validate before promotion; preserve the already-persisted JSON bytes.

        String entityKeyEnc = null;
        if (!isListChange(type)) {
            entityKeyEnc = normalizeEncryptedText(rs.getString("entity_key_enc"));
        }

        String payloadEnc = rs.getString("payload_enc");
        if (payloadEnc != null && !payloadEnc.isBlank()) {
            String plaintext = secretCipher.decrypt(payloadEnc);
            JsonNode payload = JSON.readTree(plaintext);
            payloadEnc = payload == null || payload.isNull() ? null : normalizeEncryptedText(payloadEnc, plaintext);
        }

        return new PreparedDraft(
                type.name(),
                rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")).wireValue(),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getString("subject_id"),
                rs.getString("gateway_id"),
                rs.getString("entity_id"),
                entityKeyEnc,
                rawServerIds == null || rawServerIds.isBlank() ? "[]" : rawServerIds,
                payloadEnc,
                rs.getLong("created_at"));
    }

    private String normalizeEncryptedText(String encoded) {
        if (encoded == null || encoded.isBlank()) return null;
        String plaintext = secretCipher.decrypt(encoded);
        return plaintext == null || plaintext.isBlank() ? null : normalizeEncryptedText(encoded, plaintext);
    }

    private String normalizeEncryptedText(String encoded, String plaintext) {
        return secretCipher.needsReencrypt(encoded) ? secretCipher.encrypt(plaintext) : encoded;
    }

    private static long insertPreparedEvent(Connection c, PreparedDraft value) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(EVENT_INSERT_SQL, Statement.RETURN_GENERATED_KEYS)) {
            bindPreparedDraft(ps, value);
            ps.setLong(13, System.currentTimeMillis());
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("notification event insert did not affect one row");
            }
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("database did not return notification sequence");
                }
                return keys.getLong(1);
            }
        }
    }

    private static void bindDraft(PreparedStatement ps, SecretCipher secretCipher, NotificationEventDraft value)
            throws Exception {
        bindPreparedDraft(ps, prepareDraft(secretCipher, value));
    }

    private static PreparedDraft prepareDraft(SecretCipher secretCipher, NotificationEventDraft value)
            throws Exception {
        // list_changed notifications never consume entityKey. Persisting Tool names / Resource URIs / Prompt names
        // here only creates an unnecessary encryption-key dependency for durable invalidation.
        String persistedEntityKey = isListChange(value.type()) ? null : value.entityKey();
        return new PreparedDraft(
                value.type().name(),
                value.requiredPermission(),
                value.visibility().wireValue(),
                value.teamId(),
                value.ownerId(),
                value.subjectId(),
                value.gatewayId(),
                value.entityId(),
                encryptNullable(secretCipher, persistedEntityKey),
                JSON.writeValueAsString(value.serverIds()),
                value.payload() == null ? null : secretCipher.encrypt(JSON.writeValueAsString(value.payload())),
                value.createdAt());
    }

    private static void bindPreparedDraft(PreparedStatement ps, PreparedDraft value) throws Exception {
        int i = 1;
        ps.setString(i++, value.eventType());
        ps.setString(i++, value.requiredPermission());
        ps.setString(i++, value.visibility());
        nullable(ps, i++, value.teamId());
        nullable(ps, i++, value.ownerId());
        nullable(ps, i++, value.subjectId());
        nullable(ps, i++, value.gatewayId());
        nullable(ps, i++, value.entityId());
        nullable(ps, i++, value.entityKeyEnc());
        ps.setString(i++, value.serverIdsJson());
        nullable(ps, i++, value.payloadEnc());
        ps.setLong(i, value.createdAt());
    }

    /**
     * Serialize sequence allocation through one database row. Identity/sequence values are allocated before commit
     * on PostgreSQL/MySQL/H2, so concurrent publishers can otherwise commit sequence N+1 before N. A reader that
     * advances its cursor to N+1 would then permanently skip the later-committed N row.
     */
    static void lockPublishFence(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(PUBLISH_FENCE_LOCK_SQL)) {
            lockPublishFence(ps);
        }
    }

    private static void lockPublishFence(PreparedStatement ps) throws Exception {
        try (ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("notification publish fence row is missing");
            }
        }
    }

    @Override
    public List<NotificationEvent> readAfter(long sequence, int limit) throws Exception {
        if (limit <= 0) return List.of();
        String sql = "SELECT * FROM clever_notification_event WHERE sequence>? ORDER BY sequence";
        List<NotificationEvent> result = new ArrayList<>(Math.min(limit, 256));
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sequence);
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(read(rs));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public long latestSequence() throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // Snapshot the cursor on the same publication fence used by direct publish and outbox promotion.
                // Without this fence, a subscriber can snapshot while an older publication is still uncommitted;
                // that row's pre-commit published_at could then predate the cursor lifetime and weaken retention.
                lockPublishFence(c);
                long sequence;
                try (Statement st = c.createStatement();
                        ResultSet rs =
                                st.executeQuery("SELECT COALESCE(MAX(sequence),0) FROM clever_notification_event")) {
                    sequence = rs.next() ? rs.getLong(1) : 0L;
                }
                c.commit();
                return sequence;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:615", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    @Override
    public int deleteOlderThan(long publishedAtExclusive) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("DELETE FROM clever_notification_event WHERE published_at<?")) {
            ps.setLong(1, publishedAtExclusive);
            return ps.executeUpdate();
        }
    }

    @Override
    public int deleteOlderThan(long publishedAtExclusive, int limit) throws Exception {
        if (limit <= 0) return 0;
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                ArrayList<Long> sequences = new ArrayList<>(Math.min(limit, 512));
                try (PreparedStatement select = c.prepareStatement("SELECT sequence FROM clever_notification_event "
                        + "WHERE published_at<? ORDER BY published_at,sequence LIMIT ? FOR UPDATE")) {
                    select.setLong(1, publishedAtExclusive);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) sequences.add(rs.getLong(1));
                    }
                }
                if (sequences.isEmpty()) {
                    c.commit();
                    return 0;
                }

                try (PreparedStatement remove = c.prepareStatement(
                        "DELETE FROM clever_notification_event WHERE sequence=? AND published_at<?")) {
                    for (Long sequence : sequences) {
                        remove.setLong(1, sequence);
                        remove.setLong(2, publishedAtExclusive);
                        remove.addBatch();
                    }
                    verifyBatchMutationCounts(
                            remove.executeBatch(), sequences.size(), "notification journal retention delete");
                }
                c.commit();
                return sequences.size();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcNotificationJournal.java:669", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private NotificationEvent read(ResultSet rs) throws Exception {
        String payloadEnc = rs.getString("payload_enc");
        JsonNode payload = payloadEnc == null ? null : JSON.readTree(secretCipher.decrypt(payloadEnc));
        return new NotificationEvent(
                rs.getLong("sequence"),
                NotificationEventType.parse(rs.getString("event_type")),
                rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getString("subject_id"),
                rs.getString("gateway_id"),
                rs.getString("entity_id"),
                decryptNullable(rs.getString("entity_key_enc")),
                parseServerIds(rs.getString("server_ids_json")),
                payload,
                rs.getLong("created_at"));
    }

    private static boolean isListChange(NotificationEventType type) {
        return type == NotificationEventType.TOOLS_LIST_CHANGED
                || type == NotificationEventType.RESOURCES_LIST_CHANGED
                || type == NotificationEventType.PROMPTS_LIST_CHANGED;
    }

    private static void validateServerIds(String json) throws Exception {
        if (json == null || json.isBlank()) return;
        String trimmed = json.trim();
        if ("[]".equals(trimmed)) return;

        try (JsonParser parser = JSON.tokenStreamFactory().createParser(trimmed)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalStateException("invalid server_ids_json in notification journal");
            }
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() == null) {
                    throw new IllegalStateException("invalid server_ids_json in notification journal");
                }
                // Promotion only needs structural validation. Do not materialize server ids under the global
                // publication fence; the journal reader builds the Set<String> only when an event is consumed.
                parser.skipChildren();
            }
        }
    }

    private static Set<String> parseServerIds(String json) throws Exception {
        if (json == null || json.isBlank()) return Set.of();
        String trimmed = json.trim();
        if ("[]".equals(trimmed)) return Set.of();

        LinkedHashSet<String> result = new LinkedHashSet<>();
        try (JsonParser parser = JSON.tokenStreamFactory().createParser(trimmed)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalStateException("invalid server_ids_json in notification journal");
            }
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (parser.currentToken() == null) {
                    throw new IllegalStateException("invalid server_ids_json in notification journal");
                }
                if (parser.currentToken() == JsonToken.VALUE_STRING) {
                    String value = parser.getValueAsString();
                    if (value != null && !value.isBlank()) result.add(value);
                } else {
                    // Preserve the existing tolerant semantics for valid non-string array members while avoiding
                    // materializing a full JsonNode tree inside the global publication critical section.
                    parser.skipChildren();
                }
            }
        }
        return Set.copyOf(result);
    }

    private static String encryptNullable(SecretCipher secretCipher, String value) {
        return value == null || value.isBlank() ? null : secretCipher.encrypt(value);
    }

    private String decryptNullable(String value) {
        return value == null || value.isBlank() ? null : secretCipher.decrypt(value);
    }

    private static void nullable(PreparedStatement ps, int index, String value) throws Exception {
        if (value == null) ps.setNull(index, Types.VARCHAR);
        else ps.setString(index, value);
    }

    private record PreparedDraft(
            String eventType,
            String requiredPermission,
            String visibility,
            String teamId,
            String ownerId,
            String subjectId,
            String gatewayId,
            String entityId,
            String entityKeyEnc,
            String serverIdsJson,
            String payloadEnc,
            long createdAt) {}

    private record OutboxEntry(long id, PreparedDraft prepared) {}

    private record OutboxFailure(long id, int attempts, String message) {}

    private record PoisonDeferSummary(int count, List<Long> sampleIds, int maxAttempt, boolean warn) {}

    private record OutboxBatch(List<OutboxEntry> entries, List<OutboxFailure> failures) {}
}
