package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpBatchRejectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void modernStreamableHttpRejectsJsonRpcBatchBeforeRoutingHeaderValidation() {
        String body = """
                [
                  {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}},
                  {"jsonrpc":"2.0","id":2,"method":"ping","params":{}}
                ]
                """;
        GatewayRequest request = new GatewayRequest("POST", "/mcp", null, Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream")),
                body.getBytes(StandardCharsets.UTF_8), null);
        McpRequestValidator validator = new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);

        assertThatThrownBy(() -> validator.validate(request))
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
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                {"jsonrpc":"2.0","id":2,"method":"ping","params":{}}
                """;
        GatewayRequest request = new GatewayRequest("POST", "/mcp", null, Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream")),
                body.getBytes(StandardCharsets.UTF_8), null);
        McpRequestValidator validator = new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error -> {
                    McpProtocolException protocol = (McpProtocolException) error;
                    assertThat(protocol.httpStatus()).isEqualTo(400);
                    assertThat(protocol.rpcCode()).isEqualTo(-32700);
                    assertThat(protocol.getMessage()).isEqualTo("Invalid JSON");
                });
    }

    @Test
    void trailingJsonWhitespaceRemainsValid() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}

                   
                """;
        GatewayRequest request = new GatewayRequest("POST", "/mcp", null, Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream"),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/list")),
                body.getBytes(StandardCharsets.UTF_8), null);
        McpRequestValidator validator = new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);

        assertThat(validator.validate(request).method()).isEqualTo("tools/list");
    }
}
