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
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "input_required");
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
    void rejectsMalformedInputRequiredShape() {
        for (ObjectNode result : List.of(
                inputRequiredOnly(),
                withRequests(JSON.createObjectNode()),
                withRequestState(JSON.createObjectNode().put("requestState", 42)),
                withRequests(JSON.createObjectNode().putObject("inputRequests").put("bad", "not-a-request")),
                withRequests(JSON.createObjectNode().putObject("inputRequests").putObject("bad").put("method", "tools/call")),
                withRequests(JSON.createObjectNode().putObject("inputRequests").putObject("bad")
                        .put("method", "elicitation/create").putArray("params")))) {
            assertThatThrownBy(() -> McpResultSemantics.validateInputRequiredResult("tools/call", result))
                    .as(result.toString())
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid input_required");
        }
    }

    private static ObjectNode stateOnly(String state) {
        ObjectNode result = inputRequiredOnly();
        result.put("requestState", state);
        return result;
    }

    private static ObjectNode inputRequiredOnly() {
        return JSON.createObjectNode().put("resultType", "input_required");
    }

    private static ObjectNode withRequests(ObjectNode fields) {
        ObjectNode result = inputRequiredOnly();
        fields.fields().forEachRemaining(entry -> result.set(entry.getKey(), entry.getValue()));
        return result;
    }

    private static ObjectNode withRequestState(ObjectNode fields) {
        return withRequests(fields);
    }
}
