package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpMediaTypeHeaderSemanticsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] VALID_BODY = ("""
            {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
            """).getBytes(StandardCharsets.UTF_8);

    @Test
    void repeatedAcceptFieldLinesAreCombinedAsOneHttpListField() throws Exception {
        GatewayRequest request = request(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json; q=1", "text/event-stream; q=1"),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/list")));

        assertThat(validator().validate(request).method()).isEqualTo("tools/list");
    }

    @Test
    void duplicateContentTypeIsRejectedInsteadOfChoosingOneValue() {
        for (List<String> contentTypes : List.of(
                List.of("application/json", "text/plain"),
                List.of("application/json", "application/json"))) {
            GatewayRequest request = request(Map.of(
                    "content-type", contentTypes,
                    "accept", List.of("application/json, text/event-stream")));

            assertThatThrownBy(() -> validator().validate(request))
                    .as(contentTypes.toString())
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(415);
                        assertThat(protocol.rpcCode()).isEqualTo(-32600);
                    });
        }
    }

    @Test
    void zeroQualityRequiredMediaTypeIsNotAcceptable() {
        GatewayRequest request = request(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream;q=0")));

        assertThatThrownBy(() -> validator().validate(request))
                .isInstanceOf(McpProtocolException.class)
                .satisfies(error -> {
                    McpProtocolException protocol = (McpProtocolException) error;
                    assertThat(protocol.httpStatus()).isEqualTo(406);
                    assertThat(protocol.rpcCode()).isEqualTo(-32600);
                });
    }

    private static McpRequestValidator validator() {
        return new McpRequestValidator(JSON, McpGatewayHandler.PROTOCOL_VERSION);
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", null, headers, VALID_BODY, null);
    }
}
