package icu.funkye.clever.subscriptions;

import java.util.List;

public interface NotificationJournal {
    long publish(NotificationEventDraft event) throws Exception;
    List<NotificationEvent> readAfter(long sequence, int limit) throws Exception;
    long latestSequence() throws Exception;
    int deleteOlderThan(long createdAtExclusive) throws Exception;
}
