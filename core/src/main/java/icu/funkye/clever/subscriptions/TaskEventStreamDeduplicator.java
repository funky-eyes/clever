package icu.funkye.clever.subscriptions;

import icu.funkye.clever.tasks.TaskStatusFingerprint;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Request-scoped duplicate suppression for events already published to the
 * durable journal. This is intentionally not a cross-subscriber or database
 * exactly-once promise: crash-safe outbox publication is a separate concern.
 *
 * Only Task IDs authorized by SubscriptionService's fixed task filter reach
 * this state, so memory is bounded by the accepted subscription size.
 */
final class TaskEventStreamDeduplicator {
    private final Map<String, String> lastDelivered = new HashMap<>();

    String fingerprint(NotificationEvent event) {
        if (event.type() != NotificationEventType.TASK_UPDATED) return null;
        return TaskStatusFingerprint.of(event.payload());
    }

    boolean alreadySent(NotificationEvent event, String fingerprint) {
        return fingerprint != null
                && Objects.equals(lastDelivered.get(event.entityId()), fingerprint);
    }

    void markSent(NotificationEvent event, String fingerprint) {
        if (fingerprint != null) lastDelivered.put(event.entityId(), fingerprint);
    }

    int trackedTasks() {
        return lastDelivered.size();
    }
}
