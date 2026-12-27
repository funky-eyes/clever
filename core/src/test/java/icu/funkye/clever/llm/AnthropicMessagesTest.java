package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicMessagesTest {
    @Test
    void countRepliesRejectNonNullErrorsOfAnyJsonType() {
        for (var field : List.of("input_tokens", "inputTokens")) {
            var count = JSON.createObjectNode().put(field, 17);
            count.putNull("error");
            assertThat(AnthropicMessages.countResponse(bytes(count.toString()), field)
                            .path("input_tokens")
                            .longValue())
                    .isEqualTo(17L);
            for (var value : List.of("false", "0", "[]", "{}", "\"\"", "{\"message\":\"\"}", "{\"code\":0}")) {
                count.set("error", JSON.readTree(value));
                assertThatThrownBy(() -> AnthropicMessages.countResponse(bytes(count.toString()), field))
                        .as(value)
                        .isInstanceOf(OpenAiApi.Failure.class);
            }
        }
    }

    @Test
    void aNativeMessageMustNotCarryANonNullProviderError() {
        var clean = (ObjectNode) JSON.readTree(start()).path("message");
        for (var source : List.of("false", "0", "\"private-provider-error\"", "{}", "[]")) {
            var mixed = clean.deepCopy();
            mixed.set("error", JSON.readTree(source));
            assertThatThrownBy(() -> AnthropicMessages.message(mixed, "alias"))
                    .isInstanceOf(OpenAiApi.Failure.class)
                    .hasNoCause()
                    .hasMessageNotContaining("private-provider-error");
            assertThat(mixed.path("model").textValue()).isEqualTo("private-model");
        }
        var allowed = clean.deepCopy().putNull("error");
        allowed.putArray("content")
                .addObject()
                .put("type", "tool_use")
                .put("id", "toolu_1")
                .put("name", "get")
                .putObject("input")
                .put("error", "field");
        var message = AnthropicMessages.message(allowed, "alias");
        assertThat(message.path("model").textValue()).isEqualTo("alias");
        assertThat(message.path("error").isNull()).isTrue();
        assertThat(message.at("/content/0/input/error").textValue()).isEqualTo("field");
        assertThat(AnthropicMessages.message(clean, "alias").has("error")).isFalse();
    }

    @Test
    void mixedMessageStartDoesNotCommitTheModelOrItsUsage() {
        var events = new AnthropicMessageEvents("alias", Set.of(), null, false);
        var event = JSON.readTree(start());
        var message = (ObjectNode) event.path("message");
        message.putObject("error").put("message", "private-provider-error");
        assertThatThrownBy(() -> frame(events, event.toString()))
                .isInstanceOf(OpenAiApi.Failure.class)
                .hasMessageNotContaining("private-provider-error");
        assertThat(events.counts()).isNull();
        assertThat(events.terminal()).isNull();
        message.putNull("error");
        assertThat(frame(events, event.toString()))
                .contains("\"model\":\"alias\"")
                .doesNotContain("private-model");
    }

    @Test
    void tokenCountUsesItsOwnRequestAndResponseShapes() {
        String input =
                """
                {"model":"alias","messages":[{"role":"user","content":"你好"}]}
                """;
        var request = AnthropicMessages.countRequest(bytes(input));
        assertThat(request.stream()).isFalse();
        assertThat(request.body().path("model").textValue()).isEqualTo("alias");
        for (var field : Set.of("\"max_tokens\":2", "\"stream\":false", "\"temperature\":0.5")) {
            assertThatThrownBy(() -> AnthropicMessages.countRequest(bytes("{" + field + "," + input.substring(1))))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThat(AnthropicMessages.countResponse(bytes("{\"input_tokens\":0,\"error\":null,\"other\":\"private\"}"))
                        .toString())
                .isEqualTo("{\"input_tokens\":0}");
        for (var response : Set.of(
                "{}",
                "{\"input_tokens\":-1}",
                "{\"input_tokens\":17,\"error\":{\"type\":\"api_error\",\"message\":\"private\"}}",
                "{\"input_tokens\":17,\"error\":\"private\"}",
                "{\"input_tokens\":\"3\"}",
                "{\"input_tokens\":1.5}",
                "{\"input_tokens\":9223372036854775808}",
                "{\"input_tokens\":0,\"input_tokens\":1}")) {
            assertThatThrownBy(() -> AnthropicMessages.countResponse(bytes(response)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void validatesNativeToolHistoryBeforeDispatch() {
        String call =
                """
                {"role":"assistant","content":[{"type":"tool_use","id":"toolu_1","name":"get","input":{}}]}
                """;
        String result =
                """
                {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"result"}]}
                """;
        String request =
                """
                {"model":"alias","max_tokens":128,"messages":[%s,%s],
                 "tools":[{"name":"get","input_schema":{"type":"object"}}]}
                """
                        .formatted(call, result);
        assertThat(AnthropicMessages.request(bytes(request)).outputTools()).containsExactly("get");
        assertThatThrownBy(() -> AnthropicMessages.request(
                        bytes(request.replace("tool_use_id\":\"toolu_1", "tool_use_id\":\"other"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> AnthropicMessages.request(
                        bytes(request.replace("\"model\":\"alias\"", "\"model\":\"alias\",\"model\":\"other\""))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> AnthropicMessages.request(bytes(request + " {}")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void acceptsStableSystemTextForGenerationAndCountingWithoutInterruptingTools() {
        String history =
                """
                "messages":[
                  {"role":"user","content":"question"},
                  {"role":"assistant","content":[{"type":"tool_use","id":"toolu_1","name":"get","input":{}}]},
                  {"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"result"}]},
                  {"role":"system","content":[{"type":"text","text":"Use the result."}]}
                ]
                """;
        var generate = AnthropicMessages.request(bytes("{\"model\":\"alias\",\"max_tokens\":64," + history + "}"));
        var count = AnthropicMessages.countRequest(bytes("{\"model\":\"alias\"," + history + "}"));
        assertThat(generate.options().enabled()).isFalse();
        assertThat(generate.body().path("messages")).isEqualTo(count.body().path("messages"));
        assertThat(count.body().at("/messages/3/content/0/text").asText()).isEqualTo("Use the result.");

        String pending = history.replace(
                "{\"role\":\"user\",\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"toolu_1\",\"content\":\"result\"}]},",
                "");
        assertThatThrownBy(() -> AnthropicMessages.countRequest(bytes("{\"model\":\"alias\"," + pending + "}")))
                .isInstanceOf(OpenAiApi.Failure.class);
        String unsupported = history.replace(
                "{\"type\":\"text\",\"text\":\"Use the result.\"}", "{\"type\":\"tool_removal\",\"name\":\"get\"}");
        assertThatThrownBy(() -> AnthropicMessages.countRequest(bytes("{\"model\":\"alias\"," + unsupported + "}")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void acceptsBoundedBetaListsAndRejectsAmbiguousProtocolSettings() {
        var valid = AnthropicRequestOptions.read(new GatewayRequest(
                "POST",
                "/v1/messages",
                "beta=true",
                Map.of(
                        "anthropic-version",
                        List.of(AnthropicMessages.VERSION),
                        "Anthropic-Beta",
                        List.of("claude-code-20250219, interleaved-thinking-2025-05-14", "effort-2025-11-24")),
                new byte[0],
                null));
        assertThat(valid.beta()).isEqualTo("claude-code-20250219, interleaved-thinking-2025-05-14,effort-2025-11-24");
        assertThat(valid.endpoint("messages")).isEqualTo("messages?beta=true");
        for (var values : List.of(
                List.of(""),
                List.of("option,,"),
                List.of("option\r\ninjected"),
                List.of("ｂeta"),
                List.of("x".repeat(129)),
                java.util.Collections.nCopies(33, "option"))) {
            assertThatThrownBy(() -> AnthropicRequestOptions.read(new GatewayRequest(
                            "POST", "/v1/messages", null, Map.of("anthropic-beta", values), new byte[0], null)))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThatThrownBy(() -> AnthropicRequestOptions.read(new GatewayRequest(
                        "POST", "/v1/messages", "beta=true&beta=false", Map.of(), new byte[0], null)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> AnthropicRequestOptions.read(new GatewayRequest(
                        "POST",
                        "/v1/messages",
                        null,
                        Map.of(
                                "anthropic-version",
                                List.of(AnthropicMessages.VERSION),
                                "Anthropic-Version",
                                List.of(AnthropicMessages.VERSION)),
                        new byte[0],
                        null)))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void thinkingStreamBlocksRequireBetaAndAnOrderedSignature() {
        String thinking =
                """
                {"type":"content_block_start","index":0,
                 "content_block":{"type":"thinking","thinking":"","signature":""}}
                """;
        String signature =
                """
                {"type":"content_block_delta","index":0,
                 "delta":{"type":"signature_delta","signature":"opaque"}}
                """;
        String delta =
                """
                {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hello"}}
                """;
        var stable = new AnthropicMessageEvents("alias", Set.of(), null, false);
        frame(stable, start());
        assertThatThrownBy(() -> frame(stable, thinking)).isInstanceOf(OpenAiApi.Failure.class);
        var beta = new AnthropicMessageEvents("alias", Set.of(), null, true);
        frame(beta, start());
        frame(beta, thinking);
        assertThat(frame(beta, delta)).contains("hello");
        assertThat(frame(beta, signature)).contains("opaque");
        assertThatThrownBy(() -> frame(beta, delta)).isInstanceOf(OpenAiApi.Failure.class);
        frame(beta, """
                {"type":"content_block_stop","index":0}
                """);
    }

    @Test
    void nativeStreamKeepsToolFragmentsAndCumulativeUsage() {
        var events = new AnthropicMessageEvents("alias", Set.of("get"), null, false);
        assertThat(events.project(bytes("{\"type\":\"ping\"}"))).isNull();
        assertThat(frame(events, start()))
                .contains("event: message_start", "\"model\":\"alias\"")
                .doesNotContain("private-model");
        assertThat(
                        frame(
                                events,
                                """
                {"type":"content_block_start","index":0,
                 "content_block":{"type":"tool_use","id":"toolu_1","name":"get","input":{}}}
                """))
                .contains("event: content_block_start", "toolu_1");
        assertThat(frame(events, toolDelta("{\"city\":"))).contains("input_json_delta");
        assertThat(frame(events, toolDelta("\"東京\"}"))).contains("東京");
        frame(events, "{\"type\":\"content_block_stop\",\"index\":0}");
        frame(
                events,
                """
                {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":3}}
                """);
        assertThat(frame(events, "{\"type\":\"message_stop\"}")).contains("event: message_stop");
        assertThat(events.terminal()).isEqualTo(SUCCESS);
        assertThat(events.counts()).isEqualTo(new LlmUsageStore.Counts(11, 3, 2L, 14, 4L));
    }

    @Test
    void rejectsOutOfOrderEventsAndSanitizesProviderErrors() {
        var events = new AnthropicMessageEvents("alias", Set.of(), null, false);
        assertThatThrownBy(() -> frame(events, "{\"type\":\"message_stop\"}")).isInstanceOf(OpenAiApi.Failure.class);
        frame(events, start());
        assertThatThrownBy(() -> frame(events, "{\"type\":\"content_block_stop\",\"index\":0}"))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(
                        frame(
                                events,
                                """
                {"type":"error","error":{"type":"api_error","message":"private diagnostic"}}
                """))
                .contains("event: error", "\"type\":\"api_error\"")
                .doesNotContain("private diagnostic");
        assertThat(events.terminal()).isEqualTo(UPSTREAM_ERROR);
    }

    private static String start() {
        return """
                {"type":"message_start","message":{"type":"message","id":"msg_1","role":"assistant",
                 "model":"private-model","content":[],"stop_reason":null,
                 "usage":{"input_tokens":5,"output_tokens":0,"cache_read_input_tokens":2,"cache_creation_input_tokens":4}}}
                """;
    }

    private static String toolDelta(String json) {
        ObjectNode event =
                JSON.createObjectNode().put("type", "content_block_delta").put("index", 0);
        event.putObject("delta").put("type", "input_json_delta").put("partial_json", json);
        return event.toString();
    }

    private static String frame(AnthropicMessageEvents events, String json) {
        return new String(events.project(bytes(json)), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
