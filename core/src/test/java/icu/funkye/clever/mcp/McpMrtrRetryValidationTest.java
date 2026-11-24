package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpMrtrRetryValidationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void acceptsMrtrRetryFieldsWithoutMutatingOpaqueStateOrBareResponses() throws Exception {
        ObjectNode params = baseParams("tools/call", "helper");
        ObjectNode inputResponses = params.putObject("inputResponses");
        inputResponses
                .putObject("confirm")
                .put("action", "accept")
                .putObject("content")
                .put("answer", "yes");
        ObjectNode sample = inputResponses.putObject("sample");
        sample.put("model", "model-1");
        sample.put("role", "assistant");
        sample.putObject("content").put("type", "text").put("text", "sampled");
        sample.put("stopReason", "endTurn");
        inputResponses.putObject("roots").putArray("roots").addObject().put("uri", "file:///workspace");
        String opaqueState = "  opaque\u0000state\nwith whitespace  ";
        params.put("requestState", opaqueState);
        JsonNode expectedResponses = inputResponses.deepCopy();

        McpEnvelope envelope = validator().validate(request("tools/call", "helper", params));

        assertThat(envelope.params().path("requestState").asText()).isEqualTo(opaqueState);
        assertThat(envelope.params().get("inputResponses")).isEqualTo(expectedResponses);
    }

    @Test
    void rootsInputResponseRequiresFileUris() {
        ObjectNode params = baseParams("tools/call", "helper");
        params.putObject("inputResponses")
                .putObject("roots")
                .putArray("roots")
                .addObject()
                .put("uri", "https://example.test/workspace");

        assertProtocolInvalid(request("tools/call", "helper", params), "must match an MCP input response result");
    }

    @Test
    void acceptsEitherRetryFieldIndependentlyForSupportedMethods() throws Exception {
        ObjectNode stateOnly = baseParams("prompts/get", "prompt-1");
        stateOnly.put("requestState", "state-only");
        assertThat(validator()
                        .validate(request("prompts/get", "prompt-1", stateOnly))
                        .params()
                        .path("requestState")
                        .asText())
                .isEqualTo("state-only");

        ObjectNode responsesOnly = baseParams("resources/read", "demo://resource");
        responsesOnly.putObject("inputResponses").putObject("answer").put("action", "decline");
        assertThat(validator()
                        .validate(request("resources/read", "demo://resource", responsesOnly))
                        .params()
                        .path("inputResponses")
                        .path("answer")
                        .path("action")
                        .asText())
                .isEqualTo("decline");
    }

    @Test
    void acceptsTaskUpdateInputResponsesWithoutTreatingThemAsMrtrRetry() throws Exception {
        ObjectNode params = baseParams("tasks/update", "task-1");
        params.putObject("inputResponses")
                .putObject("answer")
                .put("action", "accept")
                .putObject("content")
                .put("value", "ok");

        McpEnvelope envelope = validator().validate(request("tasks/update", "task-1", params));

        assertThat(envelope.params()
                        .path("inputResponses")
                        .path("answer")
                        .path("action")
                        .asText())
                .isEqualTo("accept");
    }

    @Test
    void taskUpdateRejectsMrtrRequestStateButDefersEntryValidationUntilOutstandingKeysAreKnown() throws Exception {
        ObjectNode withState = baseParams("tasks/update", "task-1");
        withState.putObject("inputResponses").putObject("answer").put("action", "accept");
        withState.put("requestState", "mrtr-state");

        ObjectNode nonObjectResponses = baseParams("tasks/update", "task-1");
        nonObjectResponses.putArray("inputResponses").add("invalid");

        ObjectNode staleScalarResponse = baseParams("tasks/update", "task-1");
        staleScalarResponse.putObject("inputResponses").put("already-answered", "ignored");

        ObjectNode staleUnknownObjectResponse = baseParams("tasks/update", "task-1");
        staleUnknownObjectResponse
                .putObject("inputResponses")
                .putObject("already-answered")
                .put("vendorField", "not-an-input-response");

        assertProtocolInvalid(request("tasks/update", "task-1", withState), "Invalid tasks/update params");
        assertProtocolInvalid(
                request("tasks/update", "task-1", nonObjectResponses), "inputResponses must be an object");

        assertThat(validator()
                        .validate(request("tasks/update", "task-1", staleScalarResponse))
                        .params()
                        .path("inputResponses")
                        .path("already-answered")
                        .asText())
                .isEqualTo("ignored");
        assertThat(validator()
                        .validate(request("tasks/update", "task-1", staleUnknownObjectResponse))
                        .params()
                        .path("inputResponses")
                        .path("already-answered")
                        .path("vendorField")
                        .asText())
                .isEqualTo("not-an-input-response");
    }

    @Test
    void rejectsRetryFieldsOnMethodsThatCannotReturnInputRequired() {
        ObjectNode params = baseParams("tools/list", null);
        params.put("requestState", "state");

        assertProtocolInvalid(request("tools/list", null, params), "not valid for tools/list");
    }

    @Test
    void rejectsMalformedRetryFieldShapesBeforeDispatch() {
        ObjectNode numericState = baseParams("tools/call", "helper");
        numericState.put("requestState", 42);

        ObjectNode arrayResponses = baseParams("tools/call", "helper");
        arrayResponses.putArray("inputResponses").addObject().put("action", "accept");

        ObjectNode scalarEntry = baseParams("tools/call", "helper");
        scalarEntry.putObject("inputResponses").put("answer", "not-a-bare-response");

        ObjectNode invalidBareResult = baseParams("tools/call", "helper");
        invalidBareResult.putObject("inputResponses").putObject("answer").put("model", "missing-role-and-content");

        for (GatewayRequest malformed : List.of(
                request("tools/call", "helper", numericState),
                request("tools/call", "helper", arrayResponses),
                request("tools/call", "helper", scalarEntry),
                request("tools/call", "helper", invalidBareResult))) {
            assertProtocolInvalid(malformed, "Invalid MRTR retry params");
        }
    }

    private static void assertProtocolInvalid(GatewayRequest request, String message) {
        assertThatThrownBy(() -> validator().validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error -> {
                    McpProtocolException protocol = (McpProtocolException) error;
                    assertThat(protocol.httpStatus()).isEqualTo(400);
                    assertThat(protocol.rpcCode()).isEqualTo(-32602);
                    assertThat(protocol.getMessage()).contains(message);
                });
    }

    private static McpRequestValidator validator() {
        return new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
    }

    private static ObjectNode baseParams(String method, String name) {
        ObjectNode params = JSON.createObjectNode();
        if ("tools/call".equals(method)) {
            params.put("name", name);
            params.putObject("arguments");
        } else if ("prompts/get".equals(method)) {
            params.put("name", name);
            params.putObject("arguments");
        } else if ("resources/read".equals(method)) {
            params.put("uri", name);
        } else if ("tasks/update".equals(method)) {
            params.put("taskId", name);
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        if ("tasks/update".equals(method)) {
            capabilities.putObject("extensions").putObject("io.modelcontextprotocol/tasks");
        }
        return params;
    }

    private static GatewayRequest request(String method, String name, ObjectNode params) {
        ObjectNode rpc = JSON.createObjectNode();
        rpc.put("jsonrpc", "2.0");
        rpc.put("id", 1);
        rpc.put("method", method);
        rpc.set("params", params);
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        headers.put("content-type", List.of("application/json"));
        headers.put("accept", List.of("application/json, text/event-stream"));
        headers.put("mcp-protocol-version", List.of(McpGatewayHandler.PROTOCOL_VERSION));
        headers.put("mcp-method", List.of(method));
        if (name != null) headers.put("mcp-name", List.of(McpHeaderCodec.encodeHeaderValue(name)));
        return new GatewayRequest(
                "POST", "/mcp", null, Map.copyOf(headers), rpc.toString().getBytes(StandardCharsets.UTF_8), null);
    }
}
