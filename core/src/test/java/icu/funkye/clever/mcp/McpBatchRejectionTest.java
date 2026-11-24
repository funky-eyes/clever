package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpBatchRejectionTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void modernStreamableHttpRejectsJsonRpcBatchBeforeRoutingHeaderValidation() {
        String body =
                """
                [
                  {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}},
                  {"jsonrpc":"2.0","id":2,"method":"ping","params":{}}
                ]
                """;
        GatewayRequest request = minimalRequest(body);

        assertThatThrownBy(() -> validator().validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error -> {
                    McpProtocolException protocol = (McpProtocolException) error;
                    assertThat(protocol.httpStatus()).isEqualTo(400);
                    assertThat(protocol.rpcCode()).isEqualTo(-32600);
                    assertThat(protocol.getMessage()).contains("JSON-RPC 2.0 object");
                });
    }

    @Test
    void rejectsASecondRootJsonValueBeforeRoutingHeaderValidation() {
        String body =
                """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                {"jsonrpc":"2.0","id":2,"method":"ping","params":{}}
                """;

        assertInvalidJson(minimalRequest(body));
    }

    @Test
    void rejectsDuplicateRootFieldsBeforeRoutingHeaderValidation() {
        String body =
                """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","method":"tools/call","params":{}}
                """;

        assertInvalidJson(minimalRequest(body));
    }

    @Test
    void rejectsDuplicateNestedSecurityMetadataBeforeRoutingHeaderValidation() {
        String body =
                """
                {
                  "jsonrpc":"2.0",
                  "id":1,
                  "method":"tools/list",
                  "params":{
                    "_meta":{
                      "io.modelcontextprotocol/protocolVersion":"2026-07-28",
                      "io.modelcontextprotocol/protocolVersion":"attacker-version",
                      "io.modelcontextprotocol/clientCapabilities":{}
                    }
                  }
                }
                """;

        assertInvalidJson(minimalRequest(body));
    }

    @Test
    void trailingJsonWhitespaceRemainsValid() throws Exception {
        String body =
                """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}


                """;
        GatewayRequest request = new GatewayRequest(
                "POST",
                "/mcp",
                null,
                Map.of(
                        "content-type", List.of("application/json"),
                        "accept", List.of("application/json, text/event-stream"),
                        "mcp-protocol-version", List.of("2026-07-28"),
                        "mcp-method", List.of("tools/list")),
                body.getBytes(StandardCharsets.UTF_8),
                null);

        assertThat(validator().validate(request).method()).isEqualTo("tools/list");
    }

    private static void assertInvalidJson(GatewayRequest request) {
        assertThatThrownBy(() -> validator().validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error -> {
                    McpProtocolException protocol = (McpProtocolException) error;
                    assertThat(protocol.httpStatus()).isEqualTo(400);
                    assertThat(protocol.rpcCode()).isEqualTo(-32700);
                    assertThat(protocol.getMessage()).isEqualTo("Invalid JSON");
                });
    }

    private static McpRequestValidator validator() {
        return new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
    }

    private static GatewayRequest minimalRequest(String body) {
        return new GatewayRequest(
                "POST",
                "/mcp",
                null,
                Map.of(
                        "content-type", List.of("application/json"),
                        "accept", List.of("application/json, text/event-stream")),
                body.getBytes(StandardCharsets.UTF_8),
                null);
    }
}
