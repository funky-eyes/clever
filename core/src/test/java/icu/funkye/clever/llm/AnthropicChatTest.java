package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicChatTest {
    private static final String TOOL =
            """
            {"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}
            """;

    @Test
    void convertsInstructionsToolsAndCorrelatedResults() {
        var input = OpenAiChatJson.request(bytes(
                """
                {"model":"alias","max_completion_tokens":20,"tools":[%s],"tool_choice":"required",
                 "parallel_tool_calls":false,
                 "messages":[{"role":"system","content":"system"},{"role":"user","content":"hello"},
                   {"role":"assistant","tool_calls":[{"id":"call_1","type":"function","function":{
                      "name":"lookup","arguments":"{}"}}]},
                   {"role":"tool","tool_call_id":"call_1","content":"result"}]}
                """
                        .formatted(TOOL)));
        var result = AnthropicChat.request(input, "private");
        assertThat(result.path("model").asText()).isEqualTo("private");
        assertThat(result.path("max_tokens").asInt()).isEqualTo(20);
        assertThat(result.path("system").path(0).path("text").asText()).isEqualTo("system");
        assertThat(result.path("tools")
                        .path(0)
                        .path("input_schema")
                        .path("type")
                        .asText())
                .isEqualTo("object");
        assertThat(result.path("tool_choice").path("type").asText()).isEqualTo("any");
        assertThat(result.path("tool_choice").path("disable_parallel_tool_use").asBoolean())
                .isTrue();
        assertThat(result.path("messages")
                        .path(1)
                        .path("content")
                        .path(0)
                        .path("input")
                        .isObject())
                .isTrue();
        assertThat(result.path("messages")
                        .path(2)
                        .path("content")
                        .path(0)
                        .path("tool_use_id")
                        .asText())
                .isEqualTo("call_1");
        input.put("temperature", 1.5);
        assertThatThrownBy(() -> AnthropicChat.request(input, "private")).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void normalizesCachedAndCacheCreationTokensAndDropsProviderFields() {
        var nativeResponse = AnthropicChat.response(
                bytes(
                        """
                {"type":"message","id":"msg_1","role":"assistant","model":"private","stop_reason":"end_turn",
                 "content":[{"type":"text","text":"hi"}],"non_public":"private",
                 "usage":{"input_tokens":5,"output_tokens":3,"cache_read_input_tokens":2,
                          "cache_creation_input_tokens":4}}
                """));
        var output = OpenAiChatJson.response(nativeResponse, "alias", OpenAiTools.Selection.NONE);
        assertThat(output.path("model").asText()).isEqualTo("alias");
        assertThat(output.toString()).doesNotContain("private");
        assertThat(OpenAiChatJson.reported(output.path("usage")))
                .isEqualTo(new LlmUsageStore.Counts(11, 3, 2L, 14, 4L));
        assertThatThrownBy(
                        () -> AnthropicChat.usage(
                                OpenAiChatJson.object(
                                        bytes(
                                                """
                {"input_tokens":9223372036854775807,"output_tokens":1}
                """))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void convertsNativeEventOrderingAndRequiresTheTerminalEvent() {
        var chunks = new OpenAiStreamChunks("alias", true);
        var events = new AnthropicEvents(chunks);
        assertThatThrownBy(() -> events.project(bytes("{\"type\":\"message_stop\"}")))
                .isInstanceOf(OpenAiApi.Failure.class);
        var start = events.project(
                bytes(
                        """
                {"type":"message_start","message":{"type":"message","id":"msg_1","role":"assistant",
                 "model":"private","content":[],"usage":{"input_tokens":3,"output_tokens":0}}}
                """));
        assertThat(text(start)).contains("\"role\":\"assistant\"").doesNotContain("private");
        events.project(
                bytes(
                        """
                {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}
                """));
        assertThat(
                        text(
                                events.project(
                                        bytes(
                                                """
                {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"你好"}}
                """))))
                .contains("你好");
        events.project(bytes("{\"type\":\"content_block_stop\",\"index\":0}"));
        events.project(
                bytes(
                        """
                {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}
                """));
        assertThat(events.donePending()).isFalse();
        assertThat(text(events.project(bytes("{\"type\":\"message_stop\"}")))).contains("\"total_tokens\":5");
        assertThat(events.donePending()).isTrue();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
