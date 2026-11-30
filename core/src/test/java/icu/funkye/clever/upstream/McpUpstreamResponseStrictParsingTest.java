package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamResponseStrictParsingTest {

    @Test
    void containerJsonRpcVersionsAreRejectedAsProtocolErrorsForJsonAndSse() {
        for (String version : List.of("{}", "[]")) {
            String response = "{\"jsonrpc\":" + version + ",\"id\":\"1\",\"result\":{\"resultType\":\"complete\"}}";
            assertThatThrownBy(() -> invokeResponse("application/json", response))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                    .hasMessageContaining("JSON-RPC envelope");
            assertThatThrownBy(() -> invokeResponse("text/event-stream", "data: " + response + "\n\n"))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32603))
                    .hasMessageContaining("Upstream SSE");
        }
    }

    @Test
    void jsonResponseRejectsTrailingRootAndDuplicateFields() {
        for (String body : List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\"}}"
                        + "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"id\":\"attacker\"," + "\"result\":{\"resultType\":\"complete\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\","
                        + "\"result\":{\"resultType\":\"complete\"},"
                        + "\"result\":{\"resultType\":\"task\"}}")) {
            assertInvalidParserResponse("application/json", body);
        }
    }

    @Test
    void sseDataRejectsTrailingRootAndDuplicateFields() {
        for (String data : List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\"}}"
                        + "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"id\":\"attacker\","
                        + "\"result\":{\"resultType\":\"complete\"}}")) {
            assertInvalidParserResponse("text/event-stream", "data: " + data + "\n\n");
        }
    }

    @Test
    void sseRejectsSyntacticJsonThatIsNotAJsonRpcMessage() {
        String finalResponse = completeResponse();
        for (String invalid : List.of(
                "{\"garbage\":true}",
                "{\"jsonrpc\":\"1.0\",\"method\":\"notifications/message\"}",
                "{\"jsonrpc\":\"2.0\",\"method\":42}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"result\":{}}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"server-1\",\"method\":\"elicitation/create\",\"params\":{}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"id\":{},\"params\":{}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":[]}")) {
            String stream = "data: " + invalid + "\n\n" + "data: " + finalResponse + "\n\n";
            assertThatThrownBy(() -> invokeResponse("text/event-stream", stream))
                    .as(invalid)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Upstream SSE");
        }
    }

    @Test
    void validSseNotificationBeforeFinalResponseRemainsAccepted() throws Exception {
        String notification =
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\"," + "\"params\":{\"level\":\"info\"}}";
        String stream = "data: " + notification + "\n\n" + "data: " + completeResponse() + "\n\n";

        assertThat(invokeResponse("text/event-stream", stream)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
    }

    @Test
    void responseIdTypeMustExactlyMatchTheStringRequestId() {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"resultType\":\"complete\"}}";

        assertThatThrownBy(() -> invokeResponse("application/json", body))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("id mismatch");
    }

    @Test
    void responseMustContainExactlyOneOfResultOrError() {
        for (String body : List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\","
                        + "\"result\":{\"resultType\":\"complete\"},"
                        + "\"error\":{\"code\":-32001,\"message\":\"denied\"}}")) {
            assertThatThrownBy(() -> invokeResponse("application/json", body))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("exactly one of result or error");
        }
    }

    @Test
    void malformedErrorObjectIsRejectedButValidErrorIsPreserved() {
        for (String error : List.of(
                "null",
                "{\"code\":\"-32042\",\"message\":\"denied\"}",
                "{\"code\":-32042.5,\"message\":\"denied\"}",
                "{\"code\":2147483648,\"message\":\"denied\"}",
                "{\"code\":-32042}",
                "{\"code\":-32042,\"message\":42}")) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"error\":" + error + "}";
            assertThatThrownBy(() -> invokeResponse("application/json", body))
                    .as(error)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("error object is invalid");
        }

        String valid = "{\"jsonrpc\":\"2.0\",\"id\":\"1\","
                + "\"error\":{\"code\":-32042,\"message\":\"denied\",\"data\":{\"reason\":\"policy\"}}}";
        assertThatThrownBy(() -> invokeResponse("application/json", valid))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error -> {
                    McpServiceException service = (McpServiceException) error;
                    assertThat(service.code()).isEqualTo(-32042);
                    assertThat(service.getMessage()).isEqualTo("denied");
                    assertThat(service.data().path("reason").asText()).isEqualTo("policy");
                });
    }

    @Test
    void cacheableResultRequiresValidCacheHints() {
        for (String result : List.of(
                "{\"resultType\":\"complete\",\"cacheScope\":\"private\"}",
                "{\"resultType\":\"complete\",\"ttlMs\":0}",
                "{\"resultType\":\"complete\",\"ttlMs\":-1,\"cacheScope\":\"private\"}",
                "{\"resultType\":\"complete\",\"ttlMs\":1.5,\"cacheScope\":\"private\"}",
                "{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"shared\"}")) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}";

            assertThatThrownBy(() -> invokeResponse("application/json", body))
                    .as(result)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("cacheable MCP result");
        }
    }

    @Test
    void arbitrarilyLargeNonNegativeIntegerTtlRemainsSchemaValid() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":"
                + "{\"resultType\":\"complete\",\"tools\":[],"
                + "\"ttlMs\":123456789012345678901234567890,"
                + "\"cacheScope\":\"private\"}}";

        assertThat(invokeResponse("application/json", body).path("resultType").asText())
                .isEqualTo("complete");
    }

    @Test
    void completeListResultRequiresToolsArrayAndStringCursor() {
        for (String result : List.of(
                "{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\"}",
                "{\"resultType\":\"complete\",\"tools\":{},\"ttlMs\":0,\"cacheScope\":\"private\"}",
                "{\"resultType\":\"complete\",\"tools\":[],\"nextCursor\":42,"
                        + "\"ttlMs\":0,\"cacheScope\":\"private\"}")) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}";

            assertThatThrownBy(() -> invokeResponse("application/json", body))
                    .as(result)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("tools/list");
        }
    }

    @Test
    void malformedResultMetadataIsRejected() {
        for (String result : List.of(
                "{\"resultType\":\"complete\",\"_meta\":\"invalid\"}",
                "{\"resultType\":\"complete\",\"_meta\":{\"bad//key\":true}}")) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":" + result + "}";

            assertThatThrownBy(() -> invokeResponse("application/json", body))
                    .as(result)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("result _meta");
        }
    }

    @Test
    void missingOrDuplicateContentTypeResponseFieldsAreRejected() {
        String response = completeResponse();
        assertThatThrownBy(() -> invokeResponse(List.of(), response))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("missing Content-Type");

        for (List<String> values : List.of(
                List.of("application/json", "application/json"), List.of("application/json", "text/event-stream"))) {
            assertThatThrownBy(() -> invokeResponse(values, response))
                    .as(values.toString())
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("ambiguous Content-Type");
        }
    }

    @Test
    void malformedContentTypeParametersAreRejected() {
        String response = completeResponse();
        for (String contentType : List.of(
                "application/json;",
                "application/json; profile",
                "application/json; profile=",
                "application/json; profile=bad value",
                "application/json; charset=utf-8; CHARSET=ascii",
                "text/event-stream; charset=\"unterminated",
                "text/event-stream; profile=bad value")) {
            String body = contentType.startsWith("text/event-stream") ? "data: " + response + "\n\n" : response;
            assertThatThrownBy(() -> invokeResponse(contentType, body))
                    .as(contentType)
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Content-Type");
        }
    }

    @Test
    void validParameterizedJsonAndSseContentTypesRemainAccepted() throws Exception {
        String response = completeResponse();
        assertThat(invokeResponse("Application/JSON; charset=utf-8", response)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
        assertThat(invokeResponse("Text/Event-Stream; charset=\"utf-8\"", "data: " + response + "\n\n")
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
    }

    @Test
    void requestScopedSseRejectsResponsesForOtherIds() {
        String foreign = "{\"jsonrpc\":\"2.0\",\"id\":\"foreign\","
                + "\"result\":{\"resultType\":\"complete\",\"tools\":[],"
                + "\"ttlMs\":0,\"cacheScope\":\"private\"}}";
        String stream = "data: " + foreign + "\n\n" + "data: " + completeResponse() + "\n\n";

        assertThatThrownBy(() -> invokeResponse("text/event-stream", stream))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("request-scoped SSE response id mismatch");
    }

    @Test
    void requestScopedSseRejectsNumericResponseIdForStringRequestId() {
        String foreign = "{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"result\":{\"resultType\":\"complete\",\"tools\":[],"
                + "\"ttlMs\":0,\"cacheScope\":\"private\"}}";

        assertThatThrownBy(() -> invokeResponse("text/event-stream", "data: " + foreign + "\n\n"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("request-scoped SSE response id mismatch");
    }

    @Test
    void sseStreamRejectsMoreThanOneFinalResponseForTheRequest() {
        String first = completeResponse();
        String second =
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\"," + "\"error\":{\"code\":-32001,\"message\":\"late error\"}}";
        String stream = "data: " + first + "\n\n" + "data: " + second + "\n\n";

        assertThatThrownBy(() -> invokeResponse("text/event-stream", stream))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("multiple final JSON-RPC responses");
    }

    @Test
    void validJsonAndSseResponsesRemainAccepted() throws Exception {
        String response = completeResponse();
        assertThat(invokeResponse("application/json", response)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
        assertThat(invokeResponse("text/event-stream", "data: " + response + "\n\n")
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
    }

    private static void assertInvalidParserResponse(String contentType, String body) {
        assertThatThrownBy(() -> invokeResponse(contentType, body))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("invalid MCP response");
    }

    private static JsonNode invokeResponse(String contentType, String body) throws Exception {
        return invokeResponse(List.of(contentType), body);
    }

    private static JsonNode invokeResponse(List<String> contentTypes, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                for (String contentType : contentTypes)
                    exchange.getResponseHeaders().add("content-type", contentType);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled());
            GatewayRecord gateway = new GatewayRecord(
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
            return client.invoke(gateway, "tools/list");
        } finally {
            server.stop(0);
        }
    }

    private static String completeResponse() {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":"
                + "{\"resultType\":\"complete\",\"tools\":[],\"ttlMs\":0,\"cacheScope\":\"private\"}}";
    }
}
