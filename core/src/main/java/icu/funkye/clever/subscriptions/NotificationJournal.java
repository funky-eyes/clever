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
}
