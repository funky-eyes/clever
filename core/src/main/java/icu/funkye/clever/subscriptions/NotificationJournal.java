package icu.funkye.clever.subscriptions;

import icu.funkye.clever.tasks.TaskStore;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface NotificationJournal {
    long publish(NotificationEventDraft event) throws Exception;

    /**
     * Optional atomic Task state and durable-outbox transaction.
     *
     * <p>Returns {@code Optional.empty()} only when this journal cannot share
     * the TaskStore's JDBC transaction (including non-JDBC test stores).
     * {@code Optional.of(false)} indicates a lost poll lease, changed upstream
     * version, or already-persisted fingerprint. Neither outcome may enqueue
     * an event. {@code Optional.of(true)} means both the fingerprint and
     * notification outbox row committed together; an independent dispatcher
     * subsequently promotes that row into the ordered journal.</p>
     *
     * <p>On errors, an implementation must roll back the entire transaction.
     * The caller must not fall back to non-transactional publication after an
     * exception, since the transaction outcome may be uncertain.</p>
     */
    default Optional<Boolean> commitTaskStateWithOutbox(
            TaskStore tasks,
            String taskId,
            String pollOwner,
            Instant observedUpstreamUpdatedAt,
            String fingerprint,
            long now,
            NotificationEventDraft event) throws Exception {
        return Optional.empty();
    }

    /**
     * Move durable transactional-outbox rows into the ordered journal.
     *
     * <p>Non-JDBC implementations may have no outbox and therefore default to a no-op.</p>
     */
    default int dispatchPending(int limit) throws Exception { return 0; }

    /**
     * Process at most {@code limit} due outbox rows.
     *
     * <p>{@code processed} includes both successfully promoted rows and rows durably deferred after decode failure.
     * Dispatch loops must use this value, not only {@code dispatched}, to decide whether another batch may exist.
     * The default preserves compatibility with implementations that only override the original
     * {@link #dispatchPending(int)} method.</p>
     */
    default NotificationOutboxDispatchResult dispatchPendingBatch(int limit) throws Exception {
        int dispatched = dispatchPending(limit);
        return new NotificationOutboxDispatchResult(dispatched, dispatched);
    }

    /** Snapshot used only for low-cardinality operational diagnostics. */
    default NotificationOutboxStatus outboxStatus() throws Exception {
        return new NotificationOutboxStatus(0L, 0L, 0L, null, null);
    }

    List<NotificationEvent> readAfter(long sequence, int limit) throws Exception;

    /**
     * Snapshot a cursor at a completed publication boundary. Implementations that serialize publication must not
     * return while an earlier publication can still become visible behind the returned cursor.
     */
    long latestSequence() throws Exception;

    /**
     * Delete journal rows whose journal-publication retention clock is older than the cutoff.
     */
    int deleteOlderThan(long publishedAtExclusive) throws Exception;

    /**
     * Bounded retention variant used by background maintenance. Non-JDBC implementations may retain their
     * existing unbounded behavior.
     */
    default int deleteOlderThan(long publishedAtExclusive, int limit) throws Exception {
        return deleteOlderThan(publishedAtExclusive);
    }

    /**
     * Result of one bounded outbox dispatch attempt.
     *
     * <p>Publish-fence timing is populated only by implementations that actually acquire the global publication
     * fence. The two-argument constructor preserves journals without fence diagnostics, while the five-argument
     * constructor preserves journals that expose only aggregate fence wait/hold timing.</p>
     *
     * <p>When phase timings are available they form a complete partition of {@code publishFenceHoldNanos}:
     * prepare covers bounded outbox locking/read/validation and first-attempt poison deferral; journal mutation
     * covers publication timestamp capture plus journal binding/inserts; finalize covers healthy outbox deletes and
     * transaction commit.</p>
     */
    record NotificationOutboxDispatchResult(
            int dispatched,
            int processed,
            boolean publishFenceAcquired,
            long publishFenceWaitNanos,
            long publishFenceHoldNanos,
            boolean publishFencePhaseTimingsAvailable,
            long publishFencePrepareNanos,
            long publishFenceJournalMutationNanos,
            long publishFenceFinalizeNanos) {
        public NotificationOutboxDispatchResult(int dispatched, int processed) {
            this(dispatched, processed, false, 0L, 0L, false, 0L, 0L, 0L);
        }

        public NotificationOutboxDispatchResult(
                int dispatched,
                int processed,
                boolean publishFenceAcquired,
                long publishFenceWaitNanos,
                long publishFenceHoldNanos) {
            this(
                    dispatched,
                    processed,
                    publishFenceAcquired,
                    publishFenceWaitNanos,
                    publishFenceHoldNanos,
                    false,
                    0L,
                    0L,
                    0L);
        }

        public NotificationOutboxDispatchResult {
            if (dispatched < 0 || processed < 0 || dispatched > processed) {
                throw new IllegalArgumentException("dispatch counts must satisfy 0 <= dispatched <= processed");
            }
            if (publishFenceWaitNanos < 0
                    || publishFenceHoldNanos < 0
                    || publishFencePrepareNanos < 0
                    || publishFenceJournalMutationNanos < 0
                    || publishFenceFinalizeNanos < 0) {
                throw new IllegalArgumentException("publish fence timings must be non-negative");
            }
            if (!publishFenceAcquired
                    && (publishFenceWaitNanos != 0L
                    || publishFenceHoldNanos != 0L
                    || publishFencePhaseTimingsAvailable
                    || publishFencePrepareNanos != 0L
                    || publishFenceJournalMutationNanos != 0L
                    || publishFenceFinalizeNanos != 0L)) {
                throw new IllegalArgumentException("publish fence timings require an acquired fence");
            }
            if (!publishFencePhaseTimingsAvailable
                    && (publishFencePrepareNanos != 0L
                    || publishFenceJournalMutationNanos != 0L
                    || publishFenceFinalizeNanos != 0L)) {
                throw new IllegalArgumentException("publish fence phase timings require phase timing availability");
            }
            if (publishFencePhaseTimingsAvailable) {
                long phaseTotal;
                try {
                    phaseTotal = Math.addExact(
                            Math.addExact(publishFencePrepareNanos, publishFenceJournalMutationNanos),
                            publishFenceFinalizeNanos);
                } catch (ArithmeticException overflow) {
                    throw new IllegalArgumentException("publish fence phase timings overflow", overflow);
                }
                if (phaseTotal != publishFenceHoldNanos) {
                    throw new IllegalArgumentException("publish fence phase timings must equal total hold time");
                }
            }
        }
    }

    record NotificationOutboxStatus(
            long pending,
            long deferred,
            long maxDispatchAttempts,
            Long oldestCreatedAt,
            Long oldestReadyCreatedAt,
            Long observedAt) {
        public NotificationOutboxStatus(
                long pending,
                long deferred,
                long maxDispatchAttempts,
                Long oldestCreatedAt) {
            this(
                    pending,
                    deferred,
                    maxDispatchAttempts,
                    oldestCreatedAt,
                    deferred == 0 ? oldestCreatedAt : null,
                    null);
        }

        public NotificationOutboxStatus(
                long pending,
                long deferred,
                long maxDispatchAttempts,
                Long oldestCreatedAt,
                Long oldestReadyCreatedAt) {
            this(
                    pending,
                    deferred,
                    maxDispatchAttempts,
                    oldestCreatedAt,
                    oldestReadyCreatedAt,
                    null);
        }

        public NotificationOutboxStatus {
            if (pending < 0) throw new IllegalArgumentException("pending must be non-negative");
            if (deferred < 0 || deferred > pending) {
                throw new IllegalArgumentException("deferred must be in [0,pending]");
            }
            if (maxDispatchAttempts < 0) {
                throw new IllegalArgumentException("maxDispatchAttempts must be non-negative");
            }
            if (observedAt != null && observedAt < 0L) {
                throw new IllegalArgumentException("observedAt must be non-negative");
            }
            long ready = pending - deferred;
            if (pending == 0) {
                oldestCreatedAt = null;
                oldestReadyCreatedAt = null;
                maxDispatchAttempts = 0L;
            } else if (ready == 0) {
                oldestReadyCreatedAt = null;
            }
        }

        /**
         * Effective wall-clock boundary from which the oldest currently due row has been continuously eligible.
         *
         * <p>The record component name {@code oldestReadyCreatedAt} is retained for compatibility with earlier
         * diagnostics-only callers. JDBC implementations populate it with {@code max(created_at,next_attempt_at)} for
         * due rows so poison backoff time is not misreported as ready-queue waiting time.</p>
         */
        public Long oldestReadySince() {
            return oldestReadyCreatedAt;
        }

        public long ready() {
            return pending - deferred;
        }
    }
}
