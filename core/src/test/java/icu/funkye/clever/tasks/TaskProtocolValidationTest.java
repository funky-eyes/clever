package icu.funkye.clever.tasks;

import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskProtocolValidationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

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
    void createTaskResultUsesBaseTaskShapeWithoutDetailedPayloads() throws Exception {
        TaskProxyService.validateTaskShape(task("input_required"), true);
        TaskProxyService.validateTaskShape(task("completed"), true);
        TaskProxyService.validateTaskShape(task("failed"), true);
        TaskProxyService.validateTaskShape(task("cancelled"), true);
    }

    @Test
    void detailedTaskRequiresStatusSpecificPayloads() {
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(detailedTask("input_required"), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("inputRequests");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(detailedTask("completed"), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("result");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(detailedTask("failed"), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("error");
    }

    @Test
    void terminalPayloadsFollowUnderlyingToolAndJsonRpcShapes() throws Exception {
        ObjectNode completed = detailedTask("completed");
        completed.putObject("result").putArray("content");
        TaskProxyService.validateTaskShape(completed, false);

        ObjectNode badCompleted = detailedTask("completed");
        badCompleted.putObject("result").put("content", "not-an-array");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(badCompleted, false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("content array");

        ObjectNode badCompletedErrorFlag = detailedTask("completed");
        ObjectNode completedResult = badCompletedErrorFlag.putObject("result");
        completedResult.putArray("content");
        completedResult.put("isError", "false");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(badCompletedErrorFlag, false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("isError");

        ObjectNode failed = detailedTask("failed");
        failed.putObject("error").put("code", -32603).put("message", "boom");
        TaskProxyService.validateTaskShape(failed, false);

        ObjectNode wideCode = detailedTask("failed");
        wideCode.putObject("error").put("code", 2_147_483_648L).put("message", "vendor error");
        TaskProxyService.validateTaskShape(wideCode, false);

        ObjectNode badFailed = detailedTask("failed");
        badFailed.putObject("error").put("code", "bad").put("message", "boom");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(badFailed, false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("JSON-RPC error");
    }

    @Test
    void taskTimingFieldsMustBeNonNegativeMcpSafeIntegers() {
        ObjectNode negativeTtl = task("working");
        negativeTtl.put("ttlMs", -1);
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(negativeTtl, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("non-negative safe integer");

        ObjectNode negativePoll = task("working");
        negativePoll.put("pollIntervalMs", -1);
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(negativePoll, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("non-negative safe integer");

        ObjectNode tooLargeTtl = task("working");
        tooLargeTtl.put("ttlMs", 9_007_199_254_740_992L);
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(tooLargeTtl, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("safe integer");

        ObjectNode tooLargePoll = task("working");
        tooLargePoll.put("pollIntervalMs", 9_007_199_254_740_992L);
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(tooLargePoll, true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("safe integer");
    }

    @Test
    void taskLastUpdatedAtCannotPrecedeCreation() {
        assertThatThrownBy(() -> TaskProxyService.requireTaskTimestampOrder(
                        java.time.Instant.parse("2026-08-26T00:00:01Z"),
                        java.time.Instant.parse("2026-08-26T00:00:00.999999999Z")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("precedes createdAt");
    }

    @Test
    void taskTimestampMustFitEpochMillisecondRange() {
        assertThatThrownBy(() -> TaskProxyService.parseTaskTimestamp("+1000000000-12-31T23:59:59.999999999Z"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("epoch milliseconds");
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
        ObjectNode unsupportedMethod = detailedTask("input_required");
        unsupportedMethod
                .putObject("inputRequests")
                .putObject("request-1")
                .put("method", "tools/call")
                .putObject("params");

        ObjectNode scalarRequest = detailedTask("input_required");
        scalarRequest.putObject("inputRequests").put("request-1", "bad");

        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(unsupportedMethod, false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("unsupported request method");
        assertThatThrownBy(() -> TaskProxyService.validateTaskShape(scalarRequest, false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("request objects");
    }

    @Test
    void taskInputResponsesMustMatchTheirOutstandingRequestMethod() throws Exception {
        ObjectNode requests = JSON.createObjectNode();
        requests.putObject("ask")
                .put("method", "elicitation/create")
                .putObject("params")
                .put("message", "Continue?")
                .putObject("requestedSchema")
                .put("type", "object")
                .putObject("properties");

        ObjectNode responses = JSON.createObjectNode();
        responses.putObject("ask").putArray("roots");
        responses.putObject("stale").put("action", "accept");

        assertThatThrownBy(() -> McpResultSemantics.filterTaskInputResponses(requests, responses))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("elicitation/create");

        ((ObjectNode) responses.get("ask")).removeAll().put("action", "accept");
        ObjectNode filtered = McpResultSemantics.filterTaskInputResponses(requests, responses);
        assertThat(filtered.propertyNames().iterator()).toIterable().containsExactly("ask");
        assertThat(filtered.has("stale")).isFalse();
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

    private static ObjectNode detailedTask(String status) {
        ObjectNode task = task(status);
        task.put("resultType", "complete");
        return task;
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
