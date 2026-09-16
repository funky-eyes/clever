package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class McpResultSemanticsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void acceptsInputRequiredOnlyForMrtrMethods() throws Exception {
        for (String method : List.of("tools/call", "prompts/get", "resources/read")) {
            ObjectNode result = stateOnly("opaque-state");
            McpResultSemantics.validateInputRequiredResult(method, result);
            assertThat(McpResultSemantics.isInputRequired(result)).isTrue();
            assertThat(McpResultSemantics.supportsInputRequired(method)).isTrue();
        }
        assertThat(McpResultSemantics.supportsInputRequired("tools/list")).isFalse();
        assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/list", stateOnly("state")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("not valid for tools/list");
    }

    @Test
    void acceptsEmbeddedInputRequestsAndOpaqueStateWithoutInterpretingState() throws Exception {
        ObjectNode result = inputRequiredOnly();
        ObjectNode requests = result.putObject("inputRequests");
        requests.putObject("confirm")
                .put("method", "elicitation/create")
                .putObject("params")
                .put("message", "continue?");
        requests.putObject("sample")
                .put("method", "sampling/createMessage")
                .putObject("params");
        requests.putObject("roots")
                .put("method", "roots/list")
                .putObject("params");
        result.put("requestState", "  opaque\u0000state  ");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);
        assertThat(result.path("requestState").asText()).isEqualTo("  opaque\u0000state  ");
    }

    @Test
    void presenceRuleAllowsEmptyInputRequestMap() throws Exception {
        ObjectNode result = inputRequiredOnly();
        result.putObject("inputRequests");

        McpResultSemantics.validateInputRequiredResult("tools/call", result);
    }

    @Test
    void retryShapeValidationIsStructuralAndPreservesOpaqueValues() throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("requestState", "  opaque\u0000state  ");
        params.putObject("inputResponses")
                .putObject("answer")
                .put("action", "accept");

        McpResultSemantics.validateRetryParams("tools/call", params);
        assertThat(params.path("requestState").asText()).isEqualTo("  opaque\u0000state  ");
    }

    @Test
    void rejectsMalformedInputRequiredShape() {
        for (ObjectNode result : List.of(
                inputRequiredOnly(),
                numericRequestState(),
                inputRequestValue("not-a-request"),
                inputRequest("tools/call", JSON.createObjectNode()),
                inputRequest("elicitation/create", JSON.createArrayNode()))) {
            assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", result))
                    .as(result.toString())
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid input_required");
        }
    }

    @Test
    void rejectsMalformedRetryShape() {
        ObjectNode unsupported = JSON.createObjectNode().put("requestState", "state");
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/list", unsupported))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("not valid for tools/list");

        ObjectNode numericState = JSON.createObjectNode().put("requestState", 42);
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/call", numericState))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("requestState");

        ObjectNode scalarResponse = JSON.createObjectNode();
        scalarResponse.putObject("inputResponses").put("answer", "bad");
        assertThatThrownBy(() -> McpResultSemantics.validateRetryParams("tools/call", scalarResponse))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("bare response objects");
    }

    private static ObjectNode stateOnly(String state) {
        ObjectNode result = inputRequiredOnly();
        result.put("requestState", state);
        return result;
    }

    private static ObjectNode inputRequiredOnly() {
        return JSON.createObjectNode().put("resultType", "input_required");
    }

    private static ObjectNode numericRequestState() {
        ObjectNode result = inputRequiredOnly();
        result.put("requestState", 42);
        return result;
    }

    private static ObjectNode inputRequestValue(String value) {
        ObjectNode result = inputRequiredOnly();
        result.putObject("inputRequests").put("bad", value);
        return result;
    }

    private static ObjectNode inputRequest(String method, com.fasterxml.jackson.databind.JsonNode params) {
        ObjectNode result = inputRequiredOnly();
        ObjectNode request = result.putObject("inputRequests").putObject("bad");
        request.put("method", method);
        request.set("params", params);
        return result;
    }
}
