package icu.funkye.clever.subscriptions;

import java.util.List;

public interface NotificationJournal {
    long publish(NotificationEventDraft event) throws Exception;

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
        return new NotificationOutboxStatus(0L, 0L, 0L, null);
    }

    List<NotificationEvent> readAfter(long sequence, int limit) throws Exception;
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

    record NotificationOutboxDispatchResult(int dispatched, int processed) {
        public NotificationOutboxDispatchResult {
            if (dispatched < 0 || processed < 0 || dispatched > processed) {
                throw new IllegalArgumentException("dispatch counts must satisfy 0 <= dispatched <= processed");
            }
        }
    }

    record NotificationOutboxStatus(
            long pending,
            long deferred,
            long maxDispatchAttempts,
            Long oldestCreatedAt) {
        public NotificationOutboxStatus {
            if (pending < 0) throw new IllegalArgumentException("pending must be non-negative");
            if (deferred < 0 || deferred > pending) {
                throw new IllegalArgumentException("deferred must be in [0,pending]");
            }
            if (maxDispatchAttempts < 0) {
                throw new IllegalArgumentException("maxDispatchAttempts must be non-negative");
            }
            if (pending == 0) {
                oldestCreatedAt = null;
                maxDispatchAttempts = 0L;
            }
        }
    }
}
