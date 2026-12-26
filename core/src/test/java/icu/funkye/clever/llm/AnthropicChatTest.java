package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicChatTest {
    private static final URI MESSAGES = URI.create("https://api.anthropic.com/v1/messages");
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
        var result = AnthropicChat.request(input, "private", MESSAGES);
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
        assertThatThrownBy(() -> AnthropicChat.request(input, "private", MESSAGES))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void usesNativeInstructionsOnlyInValidPositions() {
        var input = OpenAiChatJson.request(
                bytes(
                        """
                {"model":"alias","messages":[
                  {"role":"system","content":"opening rule"},
                  {"role":"user","content":"first question"},
                  {"role":"developer","content":"first update"},
                  {"role":"system","content":[{"type":"text","text":""},{"type":"text","text":"second update"}]},
                  {"role":"assistant","content":"earlier answer"},
                  {"role":"system","content":"update after assistant"},
                  {"role":"user","content":"second question"},
                  {"role":"developer","content":"update before user"},
                  {"role":"user","content":"third question"},
                  {"role":"system","content":"final update"}
                ]}
                """));
        var wire = AnthropicChat.request(input, "claude-opus-4-8", MESSAGES);
        assertThat(wire.at("/system/0/text").asText()).isEqualTo("opening rule");
        assertThat(wire.path("messages").size()).isEqualTo(6);
        assertThat(wire.at("/messages/1/role").asText()).isEqualTo("system");
        assertThat(wire.at("/messages/1/content/0/text").asText()).isEqualTo("first update");
        assertThat(wire.at("/messages/2/role").asText()).isEqualTo("system");
        assertThat(wire.at("/messages/2/content").size()).isEqualTo(1);
        assertThat(wire.at("/messages/2/content/0/text").asText()).isEqualTo("second update");
        assertThat(wire.at("/messages/3/role").asText()).isEqualTo("assistant");
        assertThat(wire.at("/messages/4/role").asText()).isEqualTo("user");
        assertThat(wire.at("/messages/4/content/0/text").asText()).contains("application instruction");
        assertThat(wire.at("/messages/4/content/1/text").asText()).isEqualTo("update after assistant");
        assertThat(wire.at("/messages/4/content/2/text").asText()).isEqualTo("second question");
        assertThat(wire.at("/messages/4/content/3/text").asText()).contains("application instruction");
        assertThat(wire.at("/messages/4/content/4/text").asText()).isEqualTo("update before user");
        assertThat(wire.at("/messages/4/content/5/text").asText()).isEqualTo("third question");
        assertThat(wire.at("/messages/5/role").asText()).isEqualTo("system");
        assertThat(wire.at("/messages/5/content/0/text").asText()).isEqualTo("final update");
    }

    @Test
    void selectsNativeMessagesByUpstreamModelAndActualEndpoint() {
        var input = OpenAiChatJson.request(
                bytes(
                        """
                {"model":"claude-opus-4-8","messages":[
                  {"role":"user","content":"question"},
                  {"role":"developer","content":"update"}
                ]}
                """));
        for (String model : List.of(
                "claude-opus-4-8",
                "claude-opus-5",
                "claude-opus-5-5",
                "claude-fable-5-1",
                "claude-mythos-5-2",
                "claude-sonnet-5-5-20260928",
                "claude-haiku-5-5")) {
            var wire = AnthropicChat.request(input, model, MESSAGES);
            assertThat(wire.at("/messages/1/role").asText()).as(model).isEqualTo("system");
        }
        for (String model : List.of("claude-opus-4-7", "claude-sonnet-5", "claude-haiku-4-5", "unknown")) {
            var wire = AnthropicChat.request(input, model, MESSAGES);
            assertThat(wire.at("/messages/0/content/1/text").asText()).as(model).contains("application instruction");
            assertThat(wire.at("/messages/0/content/2/text").asText()).isEqualTo("update");
        }
        for (String endpoint : List.of(
                "https://compatible.example/v1/messages",
                "http://api.anthropic.com/v1/messages",
                "https://api.anthropic.com:8443/v1/messages",
                "https://api.anthropic.com/compat/v1/messages",
                "https://api.anthropic.com.example/v1/messages")) {
            var wire = AnthropicChat.request(input, "claude-opus-4-8", URI.create(endpoint));
            assertThat(wire.path("messages").size()).as(endpoint).isEqualTo(1);
            assertThat(wire.at("/messages/0/content/1/text").asText()).contains("application instruction");
        }
    }

    @Test
    void rejectsAnErrorAlongsideAPlausibleMessageBeforeDroppingProviderFields() {
        String envelope =
                """
                {"type":"message","id":"msg_1","role":"assistant","model":"private","stop_reason":"end_turn",
                 "content":[{"type":"text","text":"hi"}],"usage":{"input_tokens":5,"output_tokens":3},"error":%s}
                """;
        for (boolean legacy : List.of(false, true)) {
            assertThat(AnthropicChat.response(bytes(envelope.formatted("null")), legacy)
                            .at("/choices/0/message/content")
                            .textValue())
                    .isEqualTo("hi");
            assertThatThrownBy(() -> AnthropicChat.response(bytes(envelope.formatted("{}")), legacy))
                    .isInstanceOfSatisfying(
                            OpenAiApi.Failure.class, e -> assertThat(e.status).isEqualTo(502));
        }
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
