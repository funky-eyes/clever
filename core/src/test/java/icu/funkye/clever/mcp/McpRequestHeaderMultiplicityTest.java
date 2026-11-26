package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpRequestHeaderMultiplicityTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String VERSION = McpGatewayHandler.PROTOCOL_VERSION;

    @Test
    void duplicateProtocolMethodOrNameHeadersAreRejectedAsHeaderMismatch() {
        for (String duplicate : List.of("mcp-protocol-version", "mcp-method", "mcp-name")) {
            GatewayRequest request = requestWithDuplicate(duplicate);

            assertThatThrownBy(() -> new McpRequestValidator(JSON, VERSION).validate(request))
                    .as(duplicate)
                    .isInstanceOf(McpProtocolException.class)
                    .satisfies(error -> {
                        McpProtocolException protocol = (McpProtocolException) error;
                        assertThat(protocol.httpStatus()).isEqualTo(400);
                        assertThat(protocol.rpcCode()).isEqualTo(McpRequestValidator.HEADER_MISMATCH);
                        assertThat(protocol.getMessage()).contains("appear exactly once");
                    });
        }
    }

    private static GatewayRequest requestWithDuplicate(String duplicate) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("content-type", List.of("application/json"));
        headers.put("accept", List.of("application/json, text/event-stream"));
        headers.put("mcp-protocol-version", values(duplicate, "mcp-protocol-version", VERSION));
        headers.put("mcp-method", values(duplicate, "mcp-method", "tools/call"));
        headers.put("mcp-name", values(duplicate, "mcp-name", "helper"));
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"helper\",\"arguments\":{},\"_meta\":{"
                + "\"io.modelcontextprotocol/protocolVersion\":\"" + VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        return new GatewayRequest("POST", "/mcp", null, headers, body.getBytes(StandardCharsets.UTF_8), null);
    }

    private static List<String> values(String duplicate, String field, String value) {
        if (!duplicate.equals(field)) return List.of(value);
        List<String> result = new ArrayList<>();
        result.add(value);
        result.add(value);
        return List.copyOf(result);
    }
}
