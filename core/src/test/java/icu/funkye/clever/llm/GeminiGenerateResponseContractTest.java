package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeminiGenerateResponseContractTest {
    @Test
    void preservesBufferedFunctionsAndAccountsForCachedAndThoughtTokens() {
        var chat = object(
                """
                {"model":"alias","id":"request","choices":[{"finish_reason":"tool_calls","message":{
                  "role":"assistant","content":"Checking","tool_calls":[{"id":"call-a","type":"function",
                   "function":{"name":"lookup","arguments":"{\\"city\\":\\"东京\\"}"}}]}}],
                   "usage":{"prompt_tokens":10,"completion_tokens":7,"total_tokens":17,
                    "prompt_tokens_details":{"cached_tokens":4},"completion_tokens_details":{"reasoning_tokens":3}}}
                """);
        var result = GeminiGenerateContent.response(OpenAiApi.json(200, chat), 16384);
        assertThat(result.status()).isEqualTo(200);
        var body = OpenAiChatJson.object(result.body());
        assertThat(body.at("/modelVersion").stringValue(null)).isEqualTo("alias");
        assertThat(body.at("/candidates/0/finishReason").stringValue(null)).isEqualTo("STOP");
        assertThat(body.at("/candidates/0/content/parts/0/text").stringValue(null))
                .isEqualTo("Checking");
        assertThat(body.at("/candidates/0/content/parts/1/functionCall/id").stringValue(null))
                .isEqualTo("call-a");
        assertThat(body.at("/candidates/0/content/parts/1/functionCall/args/city")
                        .stringValue(null))
                .isEqualTo("东京");
        assertThat(body.at("/usageMetadata/cachedContentTokenCount").intValue()).isEqualTo(4);
        assertThat(body.at("/usageMetadata/thoughtsTokenCount").intValue()).isEqualTo(3);
        assertThat(body.at("/usageMetadata/candidatesTokenCount").intValue()).isEqualTo(4);

        var tool = (ObjectNode) chat.at("/choices/0/message/tool_calls/0/function");
        tool.put("arguments", "[]");
        assertProviderError(chat);
        tool.remove("arguments");
        assertProviderError(chat);
        tool.put("arguments", "{}");
        ((ObjectNode) chat.at("/choices/0/message/tool_calls/0")).put("id", "\n");
        assertProviderError(chat);
    }

    @Test
    void mapsFinishReasonsAndRejectsUnusableCountsAndEnvelopeShapes() {
        var source = object(
                """
                {"model":"alias","id":"request","choices":[{"finish_reason":"length","message":{}}]}
                """);
        var choice = (ObjectNode) source.at("/choices/0");
        assertThat(GeminiGenerateResponse.buffered(source)
                        .at("/candidates/0/finishReason")
                        .stringValue(null))
                .isEqualTo("MAX_TOKENS");
        choice.put("finish_reason", "content_filter");
        assertThat(GeminiGenerateResponse.buffered(source)
                        .at("/candidates/0/finishReason")
                        .stringValue(null))
                .isEqualTo("SAFETY");
        choice.put("finish_reason", "stop").putObject("message").put("refusal", "internal policy detail");
        assertThat(GeminiGenerateResponse.buffered(source).toString())
                .contains("SAFETY")
                .doesNotContain("internal policy detail");
        choice.putObject("message");
        choice.put("finish_reason", "unexpected");
        assertProviderError(source);
        choice.put("finish_reason", "stop");
        var usage = source.putObject("usage")
                .put("prompt_tokens", 3)
                .put("completion_tokens", 1)
                .put("total_tokens", 4);
        usage.putObject("completion_tokens_details").put("reasoning_tokens", 2);
        assertProviderError(source);
        usage.put("total_tokens", 6);
        var split = GeminiGenerateResponse.buffered(source).path("usageMetadata");
        assertThat(split.path("candidatesTokenCount").intValue()).isEqualTo(1);
        assertThat(split.path("thoughtsTokenCount").intValue()).isEqualTo(2);
        usage.remove("completion_tokens_details");
        usage.put("prompt_tokens", 1L << 32);
        assertProviderError(source);
        source.remove("model");
        assertProviderError(source);
        assertProviderError(object("{\"model\":\"alias\",\"id\":\"request\",\"choices\":[]}"));
    }

    @Test
    void preservesHeartbeatAndMapsTruncatedAndRejectedStreams() throws Exception {
        var aborts = new AtomicInteger();
        var reply = GatewayResponse.stream(
                200,
                Map.of("content-type", "text/event-stream"),
                sink -> {
                    assertThat(sink.isOpen()).isTrue();
                    sink.writeUtf8(": keep-alive\n\n");
                    sink.write(
                            frame(
                                    """
                    {"model":"alias","id":"request","choices":[{"delta":{"refusal":"private"}, "finish_reason":"stop"}]}
                    """));
                },
                aborts::incrementAndGet);
        var response = GeminiGenerateContent.response(reply, 16384);
        var frames = stream(response);
        assertThat(frames).hasSize(3);
        assertThat(frames.getFirst()).isEqualTo(": keep-alive\n\n");
        assertThat(frames.get(1)).contains("SAFETY").doesNotContain("private");
        assertThat(frames.getLast()).contains("UNAVAILABLE");
        response.abortStream();
        assertThat(aborts).hasValue(1);

        for (String invalid : List.of(
                "not json",
                "{\"choices\":{}}",
                """
                {"model":"alias","id":"request","choices":[{"delta":{"tool_calls":[{"index":128}]}}]}
                """)) {
            var source = GatewayResponse.stream(
                    200,
                    Map.of("content-type", "text/event-stream"),
                    sink -> sink.write(frame(invalid)),
                    aborts::incrementAndGet);
            assertThat(stream(GeminiGenerateContent.response(source, 16384)))
                    .singleElement()
                    .asString()
                    .contains("UNAVAILABLE");
        }
        assertThat(aborts).hasValue(4);
    }

    @Test
    void mapsHttpFailuresToGoogleErrorStatuses() {
        var mapped = Map.of(
                400,
                "INVALID_ARGUMENT",
                401,
                "UNAUTHENTICATED",
                403,
                "PERMISSION_DENIED",
                404,
                "NOT_FOUND",
                409,
                "ABORTED",
                429,
                "RESOURCE_EXHAUSTED",
                500,
                "INTERNAL",
                503,
                "UNAVAILABLE",
                504,
                "DEADLINE_EXCEEDED");
        for (var error : mapped.entrySet()) {
            var reply = GeminiGenerateContent.response(
                    GatewayResponse.text(error.getKey(), "unstructured internal data"), 16384);
            assertThat(reply.status()).isEqualTo(error.getKey());
            assertThat(object(new String(reply.body(), StandardCharsets.UTF_8))
                            .at("/error/status")
                            .stringValue(null))
                    .isEqualTo(error.getValue());
            assertThat(new String(reply.body(), StandardCharsets.UTF_8)).doesNotContain("unstructured internal data");
        }
    }

    @Test
    void validatesGeminiActionAndMediaBeforeParsingOrDispatch() {
        assertFailure("alias", Map.of(), "{}", 65536, 404);
        assertFailure("alias%3A:generateContent", Map.of(), "{}", 65536, 400);
        assertFailure("alias:generateContent", Map.of(), "{}", 65536, 415);
        assertFailure(
                "alias:generateContent",
                Map.of("content-type", List.of("application/json", "application/json")),
                "{}",
                65536,
                415);
        assertFailure(
                "alias:generateContent",
                Map.of("content-type", List.of("application/json")),
                "{\"contents\":",
                65536,
                400);
        assertFailure("alias:generateContent", Map.of("content-type", List.of("application/json")), "{}", 1, 413);
        String valid = "{\"contents\":[{\"parts\":[{\"text\":\"hi\"}]}]}";
        assertFailure(
                "alias:generateContent",
                Map.of("content-type", List.of("application/json")),
                valid,
                valid.length(),
                413);
    }

    private static void assertFailure(
            String action, Map<String, List<String>> headers, String body, int limit, int status) {
        var request = new GatewayRequest(
                "POST",
                "/v1beta/models/" + action,
                null,
                headers,
                body.getBytes(StandardCharsets.UTF_8),
                null,
                Map.of("action", action));
        assertThatThrownBy(() -> GeminiGenerateContent.request(request, limit))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(status));
    }

    private static void assertProviderError(ObjectNode chat) {
        var response = GeminiGenerateContent.response(OpenAiApi.json(200, chat), 16384);
        assertThat(response.status()).isEqualTo(502);
        assertThat(object(new String(response.body(), StandardCharsets.UTF_8))
                        .at("/error/status")
                        .stringValue(null))
                .isEqualTo("UNAVAILABLE");
    }

    private static ObjectNode object(String json) {
        return OpenAiChatJson.object(json.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] frame(String json) {
        return OpenAiStreamChunks.frame(json.strip().getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> stream(GatewayResponse response) throws Exception {
        var frames = new ArrayList<String>();
        response.stream().produce(new GatewayStreamSink() {
            @Override
            public void write(byte[] bytes) {
                frames.add(new String(bytes, StandardCharsets.UTF_8));
            }

            @Override
            public boolean isOpen() {
                return true;
            }
        });
        return frames;
    }
}
