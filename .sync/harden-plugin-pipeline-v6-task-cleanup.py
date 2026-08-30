from pathlib import Path

def replace(path, old, new):
    p=Path(path); text=p.read_text()
    if text.count(old)!=1: raise SystemExit(f'anchor mismatch {path}: {text.count(old)}')
    p.write_text(text.replace(old,new))

# A rejected post-hook must not leave an unreachable Clever task binding behind.
p='core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java'
marker='''    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result, GatewayRequest request) throws Exception {
        return bindToolResultIfTask(tool, result, request, null);
    }

'''
addition='''    public JsonNode bindToolResultIfTask(ToolRecord tool, JsonNode result, GatewayRequest request) throws Exception {
        return bindToolResultIfTask(tool, result, request, null);
    }

    /**
     * Remove a Clever-owned task binding when a downstream policy rejects the just-created response.
     * The method never interprets non-task payloads and never accepts an upstream id outside a rewritten
     * Clever task envelope, so synchronous tool results cannot be accidentally deleted.
     */
    public boolean discardBoundTaskIfPresent(JsonNode result) throws Exception {
        if (result == null || !"task".equals(result.path("resultType").asText())) return false;
        JsonNode id = result.get("taskId");
        if (id == null || !id.isTextual() || id.asText().isBlank()) return false;
        return tasks.delete(id.asText());
    }

'''
replace(p,marker,addition)

p='core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java'
old='''        try {
            return plugins.afterTool(name, arguments, result, request.principal(), serverScopeId(), audienceName);
        } catch (PluginExecutionException e) {
            throw pluginFailure(e);
        }
'''
new='''        try {
            return plugins.afterTool(name, arguments, result, request.principal(), serverScopeId(), audienceName);
        } catch (PluginExecutionException e) {
            try {
                tasks.discardBoundTaskIfPresent(result);
            } catch (Exception cleanupFailure) {
                throw new McpServiceException(-32603, "Plugin policy cleanup failed");
            }
            throw pluginFailure(e);
        }
'''
replace(p,old,new)

# Direct task-lifecycle regression with a minimal recording store; no network/upstream fixture required.
Path('core/src/test/java/icu/funkye/clever/tasks/TaskProxyServiceBindingCleanupTest.java').write_text(r'''package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
''')
print('added plugin-rejected task binding cleanup and lifecycle regression')
