package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiGenerateContentTest {
    private static final String HISTORY =
            """
            {"contents":[
              {"parts":[{"text":"First"}]},
              {"role":"model","parts":[{"text":"Thinking about the weather."},
                {"functionCall":{"name":"weather","id":"call_first","args":{"city":"杭州"}}},
                {"functionCall":{"name":"weather","id":"call_second","args":{"city":"东京"}}}]},
              {"role":"tool","parts":[
                {"functionResponse":{"name":"weather","id":"call_second","response":{"temperature":21}}},
                {"functionResponse":{"name":"weather","id":"call_first","response":{"temperature":19}}}]}
            ],
             "tools":[{"functionDeclarations":[{"name":"weather",
               "parameters":{"type":"OBJECT","properties":{"city":{"type":"STRING"}}}}]}],
             "toolConfig":{"functionCallingConfig":{"mode":"ANY","allowedFunctionNames":["weather"]}}}
            """;

    @Test
    void enforcesSingleHeaderAndCanonicalPublicAction() throws Exception {
        var request =
                request("alias:streamGenerateContent", "alt=sse", Map.of("x-goog-api-key", List.of("token")), HISTORY);
        var result = GeminiGenerateContent.request(request, 65536);
        assertThat(result.headerValues("Authorization")).containsExactly("Bearer token");
        assertThat(result.headerValues("x-goog-api-key")).isEmpty();
        assertThat(result.query()).isNull();
        var chat = OpenAiChatJson.request(result.body());
        assertThat(chat.path("model").stringValue(null)).isEqualTo("alias");
        assertThat(chat.path("stream_options").path("include_usage").booleanValue())
                .isTrue();
        assertThatThrownBy(() -> GeminiGenerateContent.request(
                        request(
                                "alias:generateContent",
                                null,
                                Map.of("x-goog-api-key", List.of("one"), "X-Goog-Api-Key", List.of("two")),
                                HISTORY),
                        65536))
                .isInstanceOf(AuthenticationException.class);
        for (String query : List.of("alt=sse&alt=sse", "key=token", "alt=json", "alt=%XY")) {
            assertThatThrownBy(() -> GeminiGenerateContent.request(
                            request("alias:streamGenerateContent", query, Map.of(), HISTORY), 65536))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThatThrownBy(() ->
                        GeminiGenerateContent.request(request("alias:countTokens", null, Map.of(), HISTORY), 65536))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.status)
                        .isEqualTo(404));
    }

    @Test
    void preservesGeminiToolResultObjectForVertexAndAssociatesCallsById() throws Exception {
        var request = GeminiGenerateContent.request(request("alias:generateContent", null, Map.of(), HISTORY), 65536);
        var chat = OpenAiChatJson.request(request.body());
        assertThat(chat.path("messages").path(2).path("tool_call_id").stringValue(null))
                .isEqualTo("call_second");
        assertThat(chat.path("messages").path(3).path("tool_call_id").stringValue(null))
                .isEqualTo("call_first");
        var vertex = VertexGeminiWire.request(chat, true, true);
        var responses = vertex.path("contents").path(2).path("parts");
        assertThat(responses
                        .path(0)
                        .path("functionResponse")
                        .path("response")
                        .path("temperature")
                        .intValue())
                .isEqualTo(19);
        assertThat(responses
                        .path(1)
                        .path("functionResponse")
                        .path("response")
                        .path("temperature")
                        .intValue())
                .isEqualTo(21);
        var schema = vertex.path("tools")
                .path(0)
                .path("functionDeclarations")
                .path(0)
                .path("parametersJsonSchema");
        assertThat(schema.path("properties").path("city").path("type").stringValue(null))
                .isEqualTo("string");
        assertThatThrownBy(() -> VertexGeminiWire.request(chat, false, true)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMismatchedToolHistoryAndUnsupportedParts() {
        for (String invalid : List.of(
                HISTORY.replace("\"id\":\"call_second\",\"response\"", "\"id\":\"wrong\",\"response\""),
                HISTORY.replace(",\"id\":\"call_second\"", "").replace(",\"id\":\"call_first\"", ""),
                HISTORY.replace("\"text\":\"First\"", "\"fileData\":{\"fileUri\":\"local\"}"),
                HISTORY.replace("\"text\":\"First\"", "\"text\":\"First\",\"thoughtSignature\":\"abc\""),
                HISTORY.replace("\"parameters\":", "\"parametersJsonSchema\":")
                        .replace("\"type\":\"OBJECT\"", "\"$ref\":\"https://example.test/schema\""))) {
            assertThatThrownBy(() -> GeminiGenerateContent.request(
                            request("alias:generateContent", null, Map.of(), invalid), 65536))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.status)
                            .isEqualTo(400));
        }
    }

    @Test
    void projectsDataOnlySseWithStructuredToolArgumentsAndUsage() throws Exception {
        var result = stream(List.of(
                "{\"choices\":[{\"delta\":{\"content\":\"東京\"}}]}",
                """
                {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_123",
                  "function":{"name":"weather","arguments":"{\\"city\\":"}}]}}]}
                """,
                """
                {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"杭\\u5dde\\"}"}}]},
                  "finish_reason":"tool_calls"}]}
                """,
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":6,\"completion_tokens\":4,\"total_tokens\":10}}"));
        assertThat(result).hasSize(3);
        assertThat(result.getFirst()).contains("\"text\":\"東京\"");
        assertThat(result.get(1))
                .contains("\"functionCall\":", "\"id\":\"call_123\"", "\"city\":\"杭州\"", "\"finishReason\":\"STOP\"");
        assertThat(result.getLast()).contains("\"totalTokenCount\":10").doesNotContain("[DONE]");
    }

    @Test
    void convertsBufferedAndLateErrorsToGoogleStatus() throws Exception {
        var failure = GeminiGenerateContent.response(
                OpenAiApi.json(
                        429,
                        OpenAiChatJson.JSON
                                .createObjectNode()
                                .set(
                                        "error",
                                        OpenAiChatJson.JSON.createObjectNode().put("message", "Quota exceeded."))),
                65536);
        assertThat(failure.status()).isEqualTo(429);
        assertThat(new String(failure.body(), StandardCharsets.UTF_8))
                .contains("\"status\":\"RESOURCE_EXHAUSTED\"", "\"code\":429", "Quota exceeded.");
        var result = stream(List.of(
                "{\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}",
                "{\"error\":{\"code\":\"upstream_timeout\",\"message\":\"private\"}}"));
        assertThat(result).hasSize(2);
        assertThat(result.getLast())
                .contains("DEADLINE_EXCEEDED", "\"code\":504")
                .doesNotContain("private");
    }

    @Test
    void appliesResponseCapToTheProjectedBufferedBody() {
        var source = OpenAiChatJson.object(
                """
                {"model":"alias","id":"a","choices":[{"message":{"content":"x"},"finish_reason":"stop"}]}
                """
                        .getBytes(StandardCharsets.UTF_8));
        var response = OpenAiApi.json(200, source);
        int sourceSize = response.body().length;
        assertThat(GeminiGenerateContent.response(response, sourceSize).status())
                .isEqualTo(502);
        assertThat(GeminiGenerateContent.response(response, 1024).status()).isEqualTo(200);
    }

    private static List<String> stream(List<String> frames) throws Exception {
        var source = GatewayResponse.stream(200, Map.of("content-type", "text/event-stream"), sink -> {
            for (String frame : frames) {
                var input = OpenAiChatJson.object(frame.getBytes(StandardCharsets.UTF_8));
                if (!input.has("error")) input.put("model", "alias").put("id", "conversation");
                var chunk = OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(input));
                sink.write(java.util.Arrays.copyOfRange(chunk, 0, 13));
                sink.write(java.util.Arrays.copyOfRange(chunk, 13, chunk.length));
            }
            sink.write(OpenAiStreamChunks.DONE);
        });
        var framesOut = new ArrayList<String>();
        GeminiGenerateContent.response(source, 65536).stream().produce(new GatewayStreamSink() {
            @Override
            public void write(byte[] chunk) {
                framesOut.add(new String(chunk, StandardCharsets.UTF_8));
            }

            @Override
            public boolean isOpen() {
                return true;
            }
        });
        return framesOut;
    }

    private static GatewayRequest request(String action, String query, Map<String, List<String>> headers, String body) {
        var requestHeaders = new java.util.HashMap<>(headers);
        requestHeaders.put("content-type", List.of("application/json"));
        return new GatewayRequest(
                "POST",
                "/v1beta/models/" + action,
                query,
                requestHeaders,
                body.getBytes(StandardCharsets.UTF_8),
                null,
                Map.of("action", action));
    }
}
