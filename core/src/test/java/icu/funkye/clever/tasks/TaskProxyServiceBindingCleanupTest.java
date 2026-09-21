package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.Map;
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
    void expiredTaskIsOnlyDeletedAfterCallerAuthorization() throws Exception {
        long expiredAt = System.currentTimeMillis() - 1_000L;
        TaskBinding binding = new TaskBinding(
                "task-1", TaskBinding.PROVIDER_MCP_GATEWAY, "g1", "upstream-1",
                "bootstrap", null, "tools/call", "tool", null, "tools.execute",
                Visibility.PUBLIC, null, null, null,
                expiredAt - 60_000L, expiredAt, expiredAt - 60_000L,
                null, null, null, null, null);
        RecordingTaskStore store = new RecordingTaskStore(binding);
        TaskProxyService service = new TaskProxyService(null, store, null);
        ObjectNode params = JSON.createObjectNode().put("taskId", binding.id());

        GatewayRequest unauthorized = request(Principal.anonymous());
        assertThatThrownBy(() -> service.requireAuthorized(params, unauthorized, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task not found");
        assertThat(store.deleteCalls).hasValue(0);

        GatewayRequest owner = request(Principal.bootstrap());
        assertThatThrownBy(() -> service.requireAuthorized(params, owner, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Task has expired");
        assertThat(store.deleteCalls).hasValue(1);
        assertThat(store.deletedId).isEqualTo(binding.id());
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null)
                .withPrincipal(principal);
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
        private final TaskBinding binding;
        private String deletedId;

        private RecordingTaskStore() {
            this(null);
        }

        private RecordingTaskStore(TaskBinding binding) {
            this.binding = binding;
        }

        @Override public TaskBinding create(TaskBinding binding) { return binding; }
        @Override public Optional<TaskBinding> get(String id) {
            return binding != null && binding.id().equals(id) ? Optional.of(binding) : Optional.empty();
        }
        @Override public boolean delete(String id) { deleteCalls.incrementAndGet(); deletedId = id; return true; }
        @Override public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) { return false; }
        @Override public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}
        @Override public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) {}
        @Override public void failPoll(String id, String owner, Long nextPollAt, long now) {}
        @Override public void updateStatusFingerprint(String id, String fingerprint, long now) {}
    }
}
