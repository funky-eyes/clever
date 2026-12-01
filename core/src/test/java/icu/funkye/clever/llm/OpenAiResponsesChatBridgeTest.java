package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesChatBridgeTest {
    @Test
    void groupsParallelToolCallsAndPreservesIdsForReplay() {
        var input = OpenAiResponses.request(
                bytes(
                        """
                {"model":"bridge","instructions":"Use the lookup","max_output_tokens":60,"input":[
                  {"role":"user","content":[{"type":"input_text","text":"你好"}]},
                  {"type":"function_call","call_id":"call_one","name":"lookup","arguments":"{}"},
                  {"type":"function_call","call_id":"call_two","name":"lookup","arguments":"{}"},
                  {"type":"function_call_output","call_id":"call_two","output":"second"},
                  {"type":"function_call_output","call_id":"call_one","output":"first"}
                ]}
                """));
        var chat = OpenAiResponsesChatBridge.request(input);
        var messages = chat.path("messages");
        assertThat(messages.path(0).path("role").asText()).isEqualTo("developer");
        assertThat(messages.path(1).path("content").path(0).path("text").asText())
                .isEqualTo("你好");
        assertThat(messages.path(2).path("tool_calls").path(1).path("id").asText())
                .isEqualTo("call_two");
        assertThat(messages.path(3).path("tool_call_id").asText()).isEqualTo("call_two");
        assertThat(messages.path(4).path("tool_call_id").asText()).isEqualTo("call_one");
        assertThat(chat.path("max_completion_tokens").asInt()).isEqualTo(60);
        assertThat(chat.has("store")).isFalse();
    }

    @Test
    void rejectsNonChatOrderingBeforeSendingAnyRequest() {
        var input = OpenAiResponses.request(
                bytes(
                        """
                {"model":"bridge","input":[
                  {"type":"function_call","call_id":"call_a","name":"lookup","arguments":"{}"},
                  {"role":"user","content":"new turn"},
                  {"type":"function_call_output","call_id":"call_a","output":"first"}
                ]}
                """));
        assertThatThrownBy(() -> OpenAiResponsesChatBridge.request(input))
                .isInstanceOf(OpenAiApi.Failure.class)
                .hasMessageContaining("matching")
                .hasMessageContaining("before the next turn");
    }

    @Test
    void emitsLiveDeltasAndWaitsForDoneBeforePublishingIncompleteTerminalUsage() {
        var input = OpenAiResponses.request(bytes("{\"model\":\"bridge\",\"input\":\"hello\",\"stream\":true}"));
        var events = new OpenAiResponseEvents("bridge", input, null);
        var bridge = new OpenAiResponsesChatEvents("bridge", OpenAiTools.Selection.NONE, events, null, 4096, false);
        var frames = new ArrayList<JsonNode>();
        String chunk =
                """
                {"object":"chat.completion.chunk","id":"private","created":1,"model":"vendor",
                 "choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":"length"}],
                 "usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}}
                """;
        frames.add(event(bridge.project(bytes(chunk))));
        for (byte[] frame; (frame = bridge.pending()) != null; ) frames.add(event(frame));
        assertThat(frames.stream().map(frame -> frame.path("type").asText()))
                .containsExactly(
                        "response.created",
                        "response.output_item.added",
                        "response.content_part.added",
                        "response.output_text.delta");
        assertThat(events.terminal()).isNull();
        assertThat(frames.getLast().path("delta").asText()).isEqualTo("你好");

        frames.add(event(bridge.project(bytes("[DONE]"))));
        for (byte[] frame; (frame = bridge.pending()) != null; ) frames.add(event(frame));
        var result = frames.getLast().path("response");
        assertThat(frames.getLast().path("type").asText()).isEqualTo("response.incomplete");
        assertThat(result.path("model").asText()).isEqualTo("bridge");
        assertThat(result.path("incomplete_details").path("reason").asText()).isEqualTo("max_output_tokens");
        assertThat(result.path("output")
                        .path(0)
                        .path("content")
                        .path(0)
                        .path("text")
                        .asText())
                .isEqualTo("你好");
        assertThat(events.counts.total()).isEqualTo(5);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode event(byte[] frame) {
        var data = new String(frame, StandardCharsets.UTF_8)
                .lines()
                .filter(line -> line.startsWith("data: "))
                .findFirst()
                .orElseThrow();
        return OpenAiChatJson.object(bytes(data.substring("data: ".length())));
    }
}
