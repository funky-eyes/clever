package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TaskWorkloadOwnershipTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void delegatedTaskRequiresSameUserAndSameWorkload() throws Exception {
        TaskBinding binding = binding("user-1", "agent-a");
        TaskProxyService service = service(binding);

        assertThat(service.requireAuthorized(params(), request(dual("user-1", "agent-a"))))
                .isEqualTo(binding);
        assertHidden(service, human("user-1"));
        assertHidden(service, dual("user-1", "agent-b"));
        assertHidden(service, dual("user-2", "agent-a"));
    }

    @Test
    void humanOnlyTaskCannotBeClaimedThroughWorkload() throws Exception {
        TaskBinding binding = binding("user-1", null);
        TaskProxyService service = service(binding);

        assertThat(service.requireAuthorized(params(), request(human("user-1")))).isEqualTo(binding);
        assertHidden(service, dual("user-1", "agent-a"));
    }

    @Test
    void workloadOnlyTaskRequiresSameWorkload() throws Exception {
        TaskBinding binding = binding("agent-a", "agent-a");
        TaskProxyService service = service(binding);

        assertThat(service.requireAuthorized(params(), request(workload("agent-a")))).isEqualTo(binding);
        assertHidden(service, workload("agent-b"));
    }

    @Test
    void legacyUnknownOwnershipCannotBeClaimed() {
        TaskProxyService service = service(binding("user-1", TaskBinding.LEGACY_UNKNOWN_WORKLOAD));
        assertHidden(service, human("user-1"));
        assertHidden(service, dual("user-1", "agent-a"));
    }

    private static void assertHidden(TaskProxyService service, Principal principal) {
        assertThatThrownBy(() -> service.requireAuthorized(params(), request(principal)))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Task not found");
    }

    private static TaskProxyService service(TaskBinding binding) {
        return new TaskProxyService(null, new SingleTaskStore(binding), null);
    }

    private static TaskBinding binding(String subject, String workloadId) {
        return new TaskBinding(
                "task-1", TaskBinding.PROVIDER_MCP_GATEWAY, "gateway-1", "upstream-1",
                subject, workloadId, "tools/call", null, null, "tools.execute",
                Visibility.PUBLIC, null, null, null, 1L, null, 1L,
                null, null, null, null, null);
    }

    private static ObjectNode params() {
        return JSON.createObjectNode().put("taskId", "task-1");
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
    }

    private static Principal human(String userId) {
        return new Principal(userId, CredentialType.SESSION, Set.of("tools.execute"), Map.of(), null, false,
                new UserIdentity(userId, userId, userId + "@example.com", userId), null);
    }

    private static Principal dual(String userId, String workloadId) {
        return new Principal(userId, CredentialType.SESSION, Set.of("tools.execute"), Map.of(), null, false,
                new UserIdentity(userId, userId, userId + "@example.com", userId),
                new WorkloadIdentity(workloadId, WorkloadKind.AGENT, workloadId, null));
    }

    private static Principal workload(String workloadId) {
        return new Principal(workloadId, CredentialType.WORKLOAD_TOKEN, Set.of("tools.execute"), Map.of(), null, false,
                null, new WorkloadIdentity(workloadId, WorkloadKind.AGENT, workloadId, null));
    }

    private record SingleTaskStore(TaskBinding binding) implements TaskStore {
        @Override public boolean available() { return true; }
        @Override public TaskBinding create(TaskBinding value) { return value; }
        @Override public Optional<TaskBinding> get(String id) {
            return binding.id().equals(id) ? Optional.of(binding) : Optional.empty();
        }
        @Override public boolean delete(String id) { return false; }
        @Override public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) { return false; }
        @Override public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}
        @Override public void completePoll(String id, String owner, Long pollIntervalMs, Long nextPollAt, long now) {}
        @Override public void failPoll(String id, String owner, Long nextPollAt, long now) {}
        @Override public void updateStatusFingerprint(String id, String fingerprint, long now) {}
    }
}
