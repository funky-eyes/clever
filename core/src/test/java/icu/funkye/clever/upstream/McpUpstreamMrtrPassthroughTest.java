package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class McpUpstreamMrtrPassthroughTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void retryFieldsReachUpstreamWithoutSemanticMutation() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                captured.set(request.deepCopy());
                String id = request.path("id").asText();
                byte[] response = completeResponse(id);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            McpUpstreamClient client = clientForLoopback();
            ObjectNode params = JSON.createObjectNode();
            params.put("name", "helper");
            params.putObject("arguments").put("query", "original");
            ObjectNode responses = params.putObject("inputResponses");
            responses
                    .putObject("confirm")
                    .put("action", "accept")
                    .putObject("content")
                    .put("ok", true);
            responses.putObject("sample").put("model", "model-1").put("stopReason", "endTurn");
            JsonNode expectedResponses = responses.deepCopy();
            String state = "  opaque\u0000state\nwith whitespace  ";
            params.put("requestState", state);

            JsonNode result = client.invoke(gateway(server), "tools/call", "helper", params, null);

            assertThat(result.path("resultType").asText()).isEqualTo("complete");
            JsonNode forwarded = captured.get().path("params");
            assertThat(forwarded.path("requestState").asText()).isEqualTo(state);
            assertThat(forwarded.get("inputResponses")).isEqualTo(expectedResponses);
            assertThat(forwarded.path("arguments").path("query").asText()).isEqualTo("original");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void validInputRequiredResultIsReturnedForDownstreamFulfilment() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                ObjectNode response = JSON.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.set("id", request.get("id").deepCopy());
                ObjectNode result = response.putObject("result");
                result.put("resultType", "input_required");
                ObjectNode elicitation = result.putObject("inputRequests")
                        .putObject("confirm")
                        .put("method", "elicitation/create")
                        .putObject("params");
                elicitation.put("message", "continue?");
                elicitation.putObject("requestedSchema").put("type", "object").putObject("properties");
                result.put("requestState", "opaque-state");
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            McpUpstreamClient client = clientForLoopback();
            ObjectNode params = JSON.createObjectNode();
            params.put("name", "helper");
            params.putObject("arguments").put("query", "needs-confirmation");
            params.putObject("_meta")
                    .putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("elicitation");

            JsonNode result = client.invoke(gateway(server), "tools/call", "helper", params, null);

            assertThat(result.path("resultType").asText()).isEqualTo("input_required");
            assertThat(result.path("inputRequests")
                            .path("confirm")
                            .path("method")
                            .asText())
                    .isEqualTo("elicitation/create");
            assertThat(result.path("requestState").asText()).isEqualTo("opaque-state");
        } finally {
            server.stop(0);
        }
    }

    private static McpUpstreamClient clientForLoopback() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
    }

    private static GatewayRecord gateway(HttpServer server) {
        return new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
    }

    private static byte[] completeResponse(String id) {
        return ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"resultType\":\"complete\",\"content\":[]}}")
                .getBytes(StandardCharsets.UTF_8);
    }
}
