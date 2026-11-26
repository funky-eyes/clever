package icu.funkye.clever.mcp;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class McpToolOutcomeMetricsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void httpSuccessWithToolErrorIsNotCountedAsSuccessfulToolCall() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var handler = new McpGatewayHandler(new ToolService(), null, false, null, null, metrics);
        String version = McpGatewayHandler.PROTOCOL_VERSION;
        String body = JSON.writeValueAsString(Map.of(
                "jsonrpc",
                "2.0",
                "id",
                1,
                "method",
                "tools/call",
                "params",
                Map.of(
                        "name",
                        "test",
                        "arguments",
                        Map.of(),
                        "_meta",
                        Map.of(
                                "io.modelcontextprotocol/protocolVersion",
                                version,
                                "io.modelcontextprotocol/clientCapabilities",
                                Map.of()))));
        var request = new GatewayRequest(
                "POST",
                "/mcp",
                "",
                Map.of(
                        "content-type",
                        List.of("application/json"),
                        "accept",
                        List.of("application/json, text/event-stream"),
                        "mcp-protocol-version",
                        List.of(version),
                        "mcp-method",
                        List.of("tools/call"),
                        "mcp-name",
                        List.of("test")),
                body.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1234));
        var response = handler.handle(request);
        assertThat(response.status()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("result").path("isError").booleanValue())
                .isTrue();
        assertThat(metrics.prometheus())
                .contains("clever_mcp_requests_total{method=\"tools/call\",outcome=\"tool_error\"} 1");
    }

    private static final class ToolService implements McpGatewayService {
        public ObjectNode capabilities() {
            return JSON.createObjectNode().set("tools", JSON.createObjectNode());
        }

        public ArrayNode listTools(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        public ArrayNode listResources(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        public ArrayNode listPrompts(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
            ObjectNode result = JSON.createObjectNode().put("isError", true);
            result.putArray("content").addObject().put("type", "text").put("text", "tool failed");
            return result;
        }

        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        public JsonNode getTask(JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        public JsonNode updateTask(JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        public JsonNode cancelTask(JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
