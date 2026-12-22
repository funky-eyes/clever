package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiAnthropicBridgeTest {
    @Test
    void preservesImageDataAndReservesNativeOptionsForNativeTargets() {
        String request =
                """
                {"model":"alias","max_tokens":64,"messages":[{"role":"user","content":[
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGk="}}]}]}
                """;
        var translated = translated(request);
        assertThat(translated
                        .path("messages")
                        .path(0)
                        .path("content")
                        .path(0)
                        .path("image_url")
                        .path("url")
                        .textValue())
                .isEqualTo("data:image/png;base64,aGk=");
        assertThat(translated(request.replace("\"max_tokens\":64", "\"max_tokens\":64,\"top_k\":4")))
                .isNull();
        assertThat(translated(
                        request.replace("\"max_tokens\":64", "\"max_tokens\":64,\"metadata\":{\"user_id\":\"user\"}")))
                .isNull();
        assertThat(translated(request.replace(
                        "\"type\":\"image\"", "\"type\":\"image\",\"cache_control\":{\"type\":\"ephemeral\"}")))
                .isNull();
        assertThat(translated(request.replace(
                        "\"max_tokens\":64", "\"max_tokens\":64,\"stop_sequences\":[\"1\",\"2\",\"3\",\"4\",\"5\"]")))
                .isNull();
    }

    @Test
    void mapsFinishReasonsAndUsesRequiredNumericSdkFieldsForUnreportedUsage() {
        var source = JSON.createObjectNode()
                .put("id", "chat-1")
                .put("object", "chat.completion")
                .put("created", 1)
                .put("model", "private");
        var choice = source.putArray("choices").addObject().put("index", 0).put("finish_reason", "length");
        var message = choice.putObject("message").put("role", "assistant").put("content", "partial");
        var result = buffered(source);
        assertThat(result.path("model").textValue()).isEqualTo("alias");
        assertThat(result.path("stop_reason").textValue()).isEqualTo("max_tokens");
        assertThat(result.path("stop_sequence").isNull()).isTrue();
        assertThat(result.path("usage").toString()).isEqualTo("{\"input_tokens\":0,\"output_tokens\":0}");
        choice.put("finish_reason", "content_filter");
        message.putNull("content").put("refusal", "declined");
        result = buffered(source);
        assertThat(result.path("stop_reason").textValue()).isEqualTo("refusal");
        assertThat(result.path("content").path(0).path("text").textValue()).isEqualTo("declined");
    }

    @Test
    void streamsTextBeforeAnExplicitTerminalAndNeverEstimatesUnreportedUsage() {
        var events = events(8192);
        assertThat(text(events.project(chunk(JSON.createObjectNode().put("content", "你好"), null))))
                .startsWith("event: message_start");
        assertThat(text(events.pending())).startsWith("event: content_block_start");
        assertThat(text(events.pending())).contains("text_delta", "你好");
        assertThat(events.pending()).isNull();
        assertThat(events.terminal()).isNull();
        assertThat(events.project(chunk(JSON.createObjectNode(), "stop"))).isNull();
        assertThat(text(events.project(bytes("[DONE]")))).startsWith("event: content_block_stop");
        assertThat(events.terminal()).isNull();
        assertThat(text(events.pending())).contains("event: message_delta", "\"stop_reason\":\"end_turn\"");
        assertThat(events.terminal()).isNull();
        assertThat(text(events.pending())).startsWith("event: message_stop");
        assertThat(events.terminal()).isEqualTo(SUCCESS);
        assertThat(events.counts()).isNull();
    }

    @Test
    void streamsSplitToolArgumentsOnlyAtDoneAndKeepsUnsettledUsageOnOpenChoice() {
        var events = events(8192);
        var first = chunkNode(tool("{\"query\":"), null);
        first.putObject("usage")
                .put("prompt_tokens", 3)
                .put("completion_tokens", 0)
                .put("total_tokens", 3);
        assertThat(text(events.project(JSON.writeValueAsBytes(first)))).startsWith("event: message_start");
        assertThat(events.pending()).isNull();
        assertThat(events.counts()).isNull();
        assertThat(events.terminal()).isNull();

        // The continuation carries only index + function.arguments; the tool_use block is not emitted yet.
        assertThat(events.project(chunk(continuation("\"value\"}"), "tool_calls")))
                .isNull();
        assertThat(events.pending()).isNull();
        assertThat(events.terminal()).isNull();

        var block = text(events.project(bytes("[DONE]")));
        assertThat(block)
                .startsWith("event: content_block_start")
                .contains("\"type\":\"tool_use\"", "\"id\":\"call-1\"", "\"name\":\"lookup\"");
        assertThat(text(events.pending())).contains("event: content_block_delta", "input_json_delta", "query");
        assertThat(text(events.pending())).startsWith("event: content_block_stop");
        assertThat(text(events.pending())).contains("event: message_delta", "\"stop_reason\":\"tool_use\"");
        assertThat(text(events.pending())).startsWith("event: message_stop");
        assertThat(events.terminal()).isEqualTo(SUCCESS);
        assertThat(events.counts()).isNull();
    }

    @Test
    void rejectsPrematureDoneIncompleteToolJsonAndExcessiveAggregatedArguments() {
        var empty = events(8192);
        assertThatThrownBy(() -> empty.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
        var invalid = events(8192);
        invalid.project(chunk(tool("{\"unfinished\":"), null));
        invalid.project(chunk(JSON.createObjectNode(), "tool_calls"));
        assertThatThrownBy(() -> invalid.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(invalid.pending()).isNull();

        var oversized = events(512);
        oversized.project(chunk(tool("x".repeat(350)), null));
        var rest = JSON.createObjectNode();
        rest.putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .putObject("function")
                .put("arguments", "y".repeat(350));
        assertThatThrownBy(() -> oversized.project(chunk(rest, null))).isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode translated(String request) {
        return OpenAiAnthropicBridge.request(AnthropicMessages.request(bytes(request)));
    }

    private static ObjectNode buffered(ObjectNode source) {
        return OpenAiAnthropicBridge.response(OpenAiChatJson.response(source, "alias", OpenAiTools.Selection.NONE));
    }

    private static OpenAiAnthropicEvents events(int limit) {
        return new OpenAiAnthropicEvents("alias", new OpenAiTools.Selection(Set.of("lookup"), 1), null, limit);
    }

    private static ObjectNode tool(String fragment) {
        var delta = JSON.createObjectNode();
        delta.putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .put("id", "call-1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", fragment);
        return delta;
    }

    private static ObjectNode continuation(String fragment) {
        var delta = JSON.createObjectNode();
        delta.putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .putObject("function")
                .put("arguments", fragment);
        return delta;
    }

    private static byte[] chunk(JsonNode delta, String stop) {
        return JSON.writeValueAsBytes(chunkNode(delta, stop));
    }

    private static ObjectNode chunkNode(JsonNode delta, String stop) {
        var chunk = JSON.createObjectNode()
                .put("id", "chat-1")
                .put("object", "chat.completion.chunk")
                .put("created", 1)
                .put("model", "private");
        chunk.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", stop)
                .set("delta", delta);
        return chunk;
    }

    private static String text(byte[] frame) {
        return new String(frame, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
