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
    int deleteOlderThan(long createdAtExclusive) throws Exception;
}
