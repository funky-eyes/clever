package icu.funkye.clever.subscriptions;

import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class TaskEventStreamDeduplicatorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void duplicateJournalPublishesAreSuppressedOnlyAfterSuccessfulDelivery() {
        TaskEventStreamDeduplicator stream = new TaskEventStreamDeduplicator();
        NotificationEvent fromReplicaA = event(100, "task-a", "working", 1, "trace-a");
        NotificationEvent duplicateFromReplicaB = event(101, "task-a", "working", 1, "trace-b");

        String original = stream.fingerprint(fromReplicaA);
        assertThat(stream.alreadySent(fromReplicaA, original)).isFalse();
        // A write failure before markSent must keep the event eligible for replay.
        assertThat(stream.alreadySent(fromReplicaA, original)).isFalse();

        stream.markSent(fromReplicaA, original);
        assertThat(stream.alreadySent(duplicateFromReplicaB, stream.fingerprint(duplicateFromReplicaB)))
                .isTrue();
        assertThat(stream.trackedTasks()).isEqualTo(1);

        NotificationEvent newer = event(102, "task-a", "working", 2, "trace-c");
        String changed = stream.fingerprint(newer);
        assertThat(stream.alreadySent(newer, changed)).isFalse();
        stream.markSent(newer, changed);

        NotificationEvent terminal = event(103, "task-a", "completed", 3, "trace-d");
        assertThat(stream.alreadySent(terminal, stream.fingerprint(terminal))).isFalse();
        assertThat(stream.trackedTasks()).isEqualTo(1);
    }

    @Test
    void DifferentTaskIdsAndSubscriptionStreamsKeepIndependentState() {
        TaskEventStreamDeduplicator firstStream = new TaskEventStreamDeduplicator();
        TaskEventStreamDeduplicator secondStream = new TaskEventStreamDeduplicator();
        NotificationEvent first = event(11, "task-a", "working", 1, "trace");
        NotificationEvent secondTask = event(12, "task-b", "working", 1, "trace");

        firstStream.markSent(first, firstStream.fingerprint(first));
        assertThat(firstStream.alreadySent(secondTask, firstStream.fingerprint(secondTask)))
                .isFalse();
        assertThat(secondStream.alreadySent(first, secondStream.fingerprint(first)))
                .isFalse();
        firstStream.markSent(secondTask, firstStream.fingerprint(secondTask));
        assertThat(firstStream.trackedTasks()).isEqualTo(2);

        NotificationEvent catalog = new NotificationEvent(
                13,
                NotificationEventType.TOOLS_LIST_CHANGED,
                "tools.read",
                Visibility.PUBLIC,
                null,
                null,
                null,
                null,
                "tool-1",
                null,
                Set.of(),
                null,
                13);
        assertThat(firstStream.fingerprint(catalog)).isNull();
        assertThat(firstStream.alreadySent(catalog, null)).isFalse();
        firstStream.markSent(catalog, null);
        assertThat(firstStream.trackedTasks()).isEqualTo(2);
    }

    private static NotificationEvent event(
            long sequence, String taskId, String status, long version, String envelopeTrace) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("resultType", "complete");
        payload.put("taskId", taskId);
        payload.put("status", status);
        payload.put("createdAt", "2026-11-12T00:00:00Z");
        payload.put("lastUpdatedAt", "2026-11-12T00:00:" + String.format("%02d", version) + "Z");
        payload.put("ttlMs", 60_000L);
        payload.putObject("_meta").put("trace", envelopeTrace);
        if ("completed".equals(status)) {
            payload.putObject("result")
                    .putArray("content")
                    .addObject()
                    .put("type", "text")
                    .put("text", "done");
        }
        return new NotificationEvent(
                sequence,
                NotificationEventType.TASK_UPDATED,
                "tools.execute",
                Visibility.PUBLIC,
                null,
                null,
                "subject",
                "gateway-1",
                taskId,
                null,
                Set.of(),
                payload,
                sequence);
    }
}
