package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TaskProxyServiceBindingCleanupTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void discardOnlyDeletesRewrittenCleverTaskEnvelope() throws Exception {
        RecordingTaskStore store = new RecordingTaskStore();
        TaskProxyService service = new TaskProxyService(null, store, null);

        ObjectNode task = JSON.createObjectNode().put("resultType", "task").put("taskId", "clever-1");
        assertThat(service.discardBoundTaskIfPresent(task)).isTrue();
        assertThat(store.deletedId).isEqualTo("clever-1");
        assertThat(store.deleteCalls).hasValue(1);

        ObjectNode complete = JSON.createObjectNode().put("resultType", "complete").put("taskId", "must-not-delete");
        assertThat(service.discardBoundTaskIfPresent(complete)).isFalse();
        assertThat(service.discardBoundTaskIfPresent(JSON.createObjectNode().put("resultType", "task"))).isFalse();
        assertThat(service.discardBoundTaskIfPresent(JSON.createObjectNode().put("resultType", "task").put("taskId", ""))).isFalse();
        assertThat(service.discardBoundTaskIfPresent(null)).isFalse();
        assertThat(store.deleteCalls).hasValue(1);
    }

    @Test
    void missingTaskCapabilityIsRecordedAsClientError() {
        RecordingTaskStore store = new RecordingTaskStore();
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        TaskProxyService service = new TaskProxyService(null, store, null, null, metrics);

        assertThatThrownBy(() -> service.get(JSON.createObjectNode(), null))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> assertThat(((McpServiceException) error).code()).isEqualTo(-32021));

        assertThat(metrics.prometheus()).contains(
                "clever_task_operations_total{operation=\"get\",outcome=\"client_error\"} 1");
    }

    private static final class RecordingTaskStore implements TaskStore {
        private final AtomicInteger deleteCalls = new AtomicInteger();
        private String deletedId;
        @Override public TaskBinding create(TaskBinding binding) { return binding; }
        @Override public Optional<TaskBinding> get(String id) { return Optional.empty(); }
        @Override public boolean delete(String id) { deleteCalls.incrementAndGet(); deletedId = id; return true; }
        @Override public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) { return false; }
        @Override public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}
        @Override public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) {}
        @Override public void failPoll(String id, String owner, Long nextPollAt, long now) {}
        @Override public void updateStatusFingerprint(String id, String fingerprint, long now) {}
    }
}
