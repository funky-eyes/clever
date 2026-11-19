package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpHeaderCodecCanonicalBase64Test {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void canonicalPaddedBase64DecodesButUnpaddedAndNonCanonicalTrailingBitsAreRejected() {
        assertThat(McpHeaderCodec.decodeHeaderValue("=?base64?SGVsbG8=?=")).isEqualTo("Hello");
        assertThat(McpHeaderCodec.decodeHeaderValue("=?base64??=")).isEmpty();

        assertThatThrownBy(() -> McpHeaderCodec.decodeHeaderValue("=?base64?SGVsbG8?="))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("canonical");
        assertThatThrownBy(() -> McpHeaderCodec.decodeHeaderValue("=?base64?AB==?="))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("canonical");
    }

    @Test
    void nonCanonicalRecognizedParameterHeaderMapsToHeaderMismatch() throws Exception {
        JsonNode tool = JSON.readTree(
                """
                {"inputSchema":{"type":"object","properties":{
                  "tenant":{"type":"string","x-mcp-header":"Tenant"}
                }}}
                """);
        JsonNode arguments = JSON.readTree("{\"tenant\":\"Hello\"}");
        GatewayRequest request = new GatewayRequest(
                "POST", "/mcp", "", Map.of("mcp-param-tenant", List.of("=?base64?SGVsbG8?=")), new byte[0], null);

        assertThatThrownBy(() -> McpHeaderCodec.validateToolCall(tool, arguments, request))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32020))
                .hasMessageContaining("Malformed Mcp-Param-Tenant");
    }
}
