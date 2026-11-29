package icu.funkye.clever.benchmark;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

final class McpScenario {
    static final String PROTOCOL_VERSION = "2026-07-28";

    enum Method {
        LIST("tools/list"),
        CALL("tools/call");

        final String rpc;

        Method(String rpc) {
            this.rpc = rpc;
        }

        static Method parse(String value) {
            return switch (value) {
                case "tools/list" -> LIST;
                case "tools/call" -> CALL;
                default -> throw new IllegalArgumentException("--method must be tools/list or tools/call");
            };
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private McpScenario() {}

    static BenchmarkRunner.Operation operation(
            HttpTransport transport,
            HttpTransport.Protocol protocol,
            String token,
            Method method,
            String tool,
            String expectedText) {
        Map<String, String> headers = new HashMap<>(Map.of(
                "Authorization",
                "Bearer " + token,
                "Accept",
                "application/json, text/event-stream",
                "MCP-Protocol-Version",
                PROTOCOL_VERSION,
                "Mcp-Method",
                method.rpc));
        if (method == Method.CALL) headers.put("Mcp-Name", tool);
        return (worker, id) -> {
            try {
                var reply = transport.post(worker, headers, request(method, tool, id));
                return failureKind(reply, protocol, method, id, expectedText);
            } catch (TimeoutException e) {
                return "timeout";
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                return cause instanceof TimeoutException
                        ? "timeout"
                        : "transport_" + cause.getClass().getSimpleName();
            }
        };
    }

    private static byte[] request(Method method, String tool, int id) {
        var request =
                JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method.rpc);
        var params = request.putObject("params");
        var metadata = params.putObject("_meta");
        metadata.put("io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION);
        metadata.putObject("io.modelcontextprotocol/clientCapabilities");
        if (method == Method.CALL) params.put("name", tool).putObject("arguments");
        return JSON.writeValueAsBytes(request);
    }

    static String failureKind(
            HttpTransport.Reply reply, HttpTransport.Protocol version, Method method, int id, String expectedText) {
        if (reply.protocol() != version) return "protocol_mismatch";
        if (reply.status() != 200) return "http_" + reply.status();
        if (reply.contentTypes().size() != 1) return "invalid_content_type";
        String mediaType = reply.contentTypes().getFirst();
        int semicolon = mediaType.indexOf(';');
        if (semicolon >= 0) mediaType = mediaType.substring(0, semicolon);
        if (!"application/json".equalsIgnoreCase(mediaType.trim())) return "invalid_content_type";

        JsonNode envelope;
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
            var input = new InputStreamReader(new ByteArrayInputStream(reply.body()), decoder);
            envelope = JSON.readTree(input);
        } catch (tools.jackson.core.JacksonException failure) {
            return "invalid_json";
        }
        if (envelope == null
                || !envelope.isObject()
                || !"2.0".equals(envelope.path("jsonrpc").stringValue())
                || !envelope.path("id").isInt()
                || envelope.path("id").intValue() != id) {
            return "invalid_envelope";
        }
        if (envelope.has("error")) return "jsonrpc_error";
        var result = envelope.path("result");
        if (method == Method.LIST) return result.path("tools").isArray() ? null : "invalid_tool_list";

        var content = result.path("content");
        var isError = result.get("isError");
        if (isError != null && (!isError.isBoolean() || isError.booleanValue())) return "tool_error";
        if (!"complete".equals(result.path("resultType").stringValue()) || !content.isArray()) {
            return "invalid_tool_result";
        }
        for (var part : content) {
            if ("text".equals(part.path("type").stringValue())
                    && expectedText.equals(part.path("text").stringValue())) {
                return null;
            }
        }
        return "invalid_tool_result";
    }
}
