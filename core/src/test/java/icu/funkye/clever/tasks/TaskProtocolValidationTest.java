package icu.funkye.clever.tasks;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;

class TaskProtocolValidationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void taskRequiresLastUpdatedAtAndTtlField() throws Exception {
        ObjectNode missingLastUpdated = task("working");
        missingLastUpdated.remove("lastUpdatedAt");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(missingLastUpdated, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("lastUpdatedAt");

        ObjectNode missingTtl = task("working");
        missingTtl.remove("ttlMs");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(missingTtl, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("ttlMs");
    }

    @Test
    void statusSpecificPayloadsAreRequired() throws Exception {
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(task("input_required"), true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("inputRequests");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(task("completed"), true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("result");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(task("failed"), true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("error");
    }

    @Test
    void nullableTtlAndOptionalPollIntervalAreValid() throws Exception {
        ObjectNode working = task("working");
        working.putNull("ttlMs");
        working.remove("pollIntervalMs");
        TaskProxyService.validateTaskShape(working, true);
    }

    @Test
    void taskIdMustBeAString() {
        ObjectNode malformed = task("working");
        malformed.put("taskId", 123);

        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(malformed, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("taskId");
    }

    @Test
    void inputRequiredTaskValidatesEmbeddedRequestShape() {
        ObjectNode unsupportedMethod = task("input_required");
        unsupportedMethod.putObject("inputRequests")
                .putObject("request-1")
                .put("method", "tools/call")
                .putObject("params");

        ObjectNode scalarRequest = task("input_required");
        scalarRequest.putObject("inputRequests").put("request-1", "bad");

        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(unsupportedMethod, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("unsupported request method");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(scalarRequest, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("request objects");
    }

    @Test
    void optionalTaskFieldsRejectExplicitNull() {
        ObjectNode nullPollInterval = task("working");
        nullPollInterval.putNull("pollIntervalMs");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(nullPollInterval, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("pollIntervalMs");

        ObjectNode nullStatusMessage = task("working");
        nullStatusMessage.putNull("statusMessage");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(nullStatusMessage, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("statusMessage");
    }

    private static ObjectNode task(String status) {
        ObjectNode task = JSON.createObjectNode();
        task.put("resultType", "task");
        task.put("taskId", "upstream-task");
        task.put("status", status);
        task.put("createdAt", "2026-08-26T00:00:00Z");
        task.put("lastUpdatedAt", "2026-08-26T00:00:01Z");
        task.put("ttlMs", 60_000);
        task.put("pollIntervalMs", 1_000);
        return task;
    }
}
