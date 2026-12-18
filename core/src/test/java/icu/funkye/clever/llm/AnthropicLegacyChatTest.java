package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #455 legacy OpenAI-wire {@code functions}/{@code function_call} behavior when a legacy request is translated to
 * Anthropic native tools, plus the buffered and SSE projections back onto the legacy wire shape.
 */
class AnthropicLegacyChatTest {
    private static final URI ANTHROPIC = URI.create("https://api.anthropic.com");

    private static final String LEGACY_REQUEST =
            """
            {"model":"m","messages":[
              {"role":"user","content":"hi"},
              {"role":"assistant","content":null,
               "function_call":{"name":"lookup","arguments":"{\\"q\\":\\"x\\"}"}},
              {"role":"function","name":"lookup","content":"sunny"}],
             "functions":[{"name":"lookup","parameters":{"type":"object"}}],
             "function_call":"auto"}
            """;

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(JsonNode node) {
        return JSON.writeValueAsString(node);
    }

    private static JsonNode findBlock(ObjectNode response, String type) {
        for (var message : response.path("messages")) {
            for (var block : message.path("content"))
                if (type.equals(block.path("type").textValue())) return block;
        }
        return JSON.readTree("null");
    }

    @Test
    void translatesLegacyFunctionCallIntoNativeAnthropicTools() {
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        var before = body.deepCopy();

        var result = AnthropicChat.request(body, "claude-3", ANTHROPIC);

        var toolUse = findBlock(result, "tool_use");
        var toolResult = findBlock(result, "tool_result");
        assertThat(toolUse.path("name").textValue()).isEqualTo("lookup");
        assertThat(toolUse.path("input").path("q").textValue()).isEqualTo("x");
        assertThat(toolResult.path("tool_use_id").textValue())
                .isEqualTo(toolUse.path("id").textValue());
        assertThat(toolResult.path("content").path(0).path("text").textValue()).isEqualTo("sunny");
        assertThat(result.path("tools").path(0).path("name").textValue()).isEqualTo("lookup");
        assertThat(result.path("tools")
                        .path(0)
                        .path("input_schema")
                        .path("type")
                        .textValue())
                .isEqualTo("object");
        assertThat(result.path("tool_choice").path("type").textValue()).isEqualTo("auto");

        assertThat(body).isEqualTo(before);
    }

    @Test
    void projectsNativeToolUseOntoLegacyBufferedFunctionCall() {
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        var reply =
                """
                {"type":"message","id":"m1","model":"claude","role":"assistant",
                 "content":[{"type":"tool_use","id":"id1","name":"lookup","input":{"q":"y"}}],
                 "stop_reason":"tool_use","usage":{"input_tokens":1,"output_tokens":2}}
                """;

        var projected =
                OpenAiChatJson.response(AnthropicChat.response(bytes(reply), true), "m", OpenAiTools.selection(body));

        assertThat(projected.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
        var message = projected.at("/choices/0/message");
        assertThat(message.path("function_call").path("name").textValue()).isEqualTo("lookup");
        assertThat(message.path("function_call").path("arguments").textValue()).isEqualTo("{\"q\":\"y\"}");
        assertThat(message.has("tool_calls")).isFalse();
    }

    @Test
    void projectsNativeToolUseStreamOntoHeldLegacyFunctionCall() {
        assertThat(stream(
                        START,
                        blockStart(),
                        jsonDelta("{\"q\":"),
                        jsonDelta("\"y\"}"),
                        stopBlock(),
                        finish("tool_use"),
                        STOP))
                .isEqualTo("{\"q\":\"y\"}");
    }

    @Test
    void projectsNativeToolUseStreamOntoModernToolCalls() {
        var projection = new AnthropicEvents(
                new OpenAiStreamChunks("m", false, null, new OpenAiTools.Selection(java.util.Set.of("lookup"), 1)));
        var started = projection.projectChunk(bytes(START));
        var block = projection.projectChunk(bytes(blockStart()));
        var delta = projection.projectChunk(bytes(jsonDelta("{}")));
        assertThat(projection.projectChunk(bytes(stopBlock()))).isNull();
        var finished = projection.projectChunk(bytes(finish("tool_use")));
        var ended = projection.projectChunk(bytes(STOP));

        assertThat(started.at("/choices/0/delta/tool_calls").isMissingNode()).isTrue();
        assertThat(block.at("/choices/0/delta/tool_calls/0/function/name").textValue())
                .isEqualTo("lookup");
        assertThat(block.at("/choices/0/delta/tool_calls/0/function/arguments").textValue())
                .isEmpty();
        assertThat(delta.at("/choices/0/delta/tool_calls/0/function/arguments").textValue())
                .isEqualTo("{}");
        assertThat(finished.at("/choices/0/finish_reason").textValue()).isEqualTo("tool_calls");
        assertThat(text(finished)).doesNotContain("function_call");
        assertThat(text(ended)).doesNotContain("function_call");
    }

    // --- Buffered negative cases -------------------------------------------------------------

    private static final String START =
            """
            {"type":"message_start","message":{"type":"message","id":"m1","model":"claude",
             "role":"assistant","content":[],"usage":{"input_tokens":1,"output_tokens":0}}}
            """;
    private static final String STOP = "{\"type\":\"message_stop\"}";

    private static String reply(String content, String stopReason) {
        return "{\"type\":\"message\",\"id\":\"m1\",\"model\":\"claude\",\"role\":\"assistant\","
                + "\"content\":[" + content + "],\"stop_reason\":\"" + stopReason + "\","
                + "\"usage\":{\"input_tokens\":1,\"output_tokens\":2}}";
    }

    private static ObjectNode buffered(String replyJson) {
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        return OpenAiChatJson.response(
                AnthropicChat.response(bytes(replyJson), true), "m", OpenAiTools.selection(body));
    }

    @Test
    void projectsNativeTextStopAsOrdinaryLegacyMessage() {
        var projected = buffered(reply("{\"type\":\"text\",\"text\":\"hello\"}", "end_turn"));

        assertThat(projected.at("/choices/0/finish_reason").textValue()).isEqualTo("stop");
        var message = projected.at("/choices/0/message");
        assertThat(message.path("content").textValue()).isEqualTo("hello");
        assertThat(message.has("function_call")).isFalse();
    }

    @Test
    void rejectsBufferedMultipleToolCallsAsLegacy() {
        var content = "{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"lookup\",\"input\":{}},"
                + "{\"type\":\"tool_use\",\"id\":\"id2\",\"name\":\"lookup\",\"input\":{}}";
        assertThatThrownBy(() -> buffered(reply(content, "tool_use")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsBufferedToolUseStopWithoutACall() {
        assertThatThrownBy(() -> buffered(reply("{\"type\":\"text\",\"text\":\"hi\"}", "tool_use")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsBufferedCallWithOrdinaryStop() {
        var content = "{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"lookup\",\"input\":{}}";
        assertThatThrownBy(() -> buffered(reply(content, "end_turn")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsBufferedCallWithUndeclaredName() {
        var content = "{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"other\",\"input\":{}}";
        assertThatThrownBy(() -> buffered(reply(content, "tool_use")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsBufferedCallWhenChoiceIsNone() {
        var body = OpenAiChatJson.request(
                bytes(
                        """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}],"function_call":"none"}
                """));
        var content = "{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"lookup\",\"input\":{}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(
                        AnthropicChat.response(bytes(reply(content, "tool_use")), true),
                        "m",
                        OpenAiTools.selection(body)))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsBufferedCallWithInvalidId() {
        var content = "{\"type\":\"tool_use\",\"id\":\"\",\"name\":\"lookup\",\"input\":{}}";
        assertThatThrownBy(() -> buffered(reply(content, "tool_use")))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    // --- Stream control / negative cases -----------------------------------------------------

    private static String stream(String... events) {
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        var projection =
                new AnthropicEvents(new OpenAiStreamChunks("m", false, null, OpenAiTools.legacySelection(body)));
        ObjectNode finish = null;
        for (var event : events) {
            var chunk = projection.projectChunk(bytes(event));
            if (chunk == null) continue;
            if ("function_call".equals(chunk.at("/choices/0/finish_reason").textValue())) {
                assertThat(finish).as("only one finish").isNull();
                assertThat(chunk.at("/choices/0/delta/function_call/name").textValue())
                        .isEqualTo("lookup");
                assertThat(text(chunk)).as("no modern tool leakage").doesNotContain("tool_calls");
                finish = chunk;
                continue;
            }
            var early = text(chunk);
            assertThat(early).as("held until finish").doesNotContain("function_call");
            assertThat(early).as("no modern tool leakage").doesNotContain("tool_calls");
            assertThat(early).as("no partial arguments").doesNotContain("q");
        }
        assertThat(finish).as("function_call finish emitted").isNotNull();
        return finish.at("/choices/0/delta/function_call/arguments").textValue();
    }

    private static String blockStart() {
        return "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"id1\",\"name\":\"lookup\",\"input\":{}}}";
    }

    private static String jsonDelta(String partial) {
        return "{\"type\":\"content_block_delta\",\"index\":0,"
                + "\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":"
                + JSON.writeValueAsString(partial) + "}}";
    }

    private static String stopBlock() {
        return "{\"type\":\"content_block_stop\",\"index\":0}";
    }

    private static String finish(String stopReason) {
        return "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason
                + "\"},\"usage\":{\"output_tokens\":2}}";
    }

    @Test
    void settlesEmptyArgumentsWithoutADelta() {
        assertThat(stream(START, blockStart(), stopBlock(), finish("tool_use"), STOP))
                .isEqualTo("{}");
    }

    @Test
    void treatsExplicitEmptyPartialJsonAsNoArgumentPayload() {
        assertThat(stream(START, blockStart(), jsonDelta(""), stopBlock(), finish("tool_use"), STOP))
                .isEqualTo("{}");
    }

    @Test
    void rejectsSecondToolUseInLegacyStream() {
        var second = "{\"type\":\"content_block_start\",\"index\":1,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"id2\",\"name\":\"lookup\",\"input\":{}}}";
        assertThatThrownBy(() -> stream(START, blockStart(), stopBlock(), second))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsInvalidJsonArgumentFragment() {
        assertThatThrownBy(() -> stream(START, blockStart(), jsonDelta("{"), stopBlock(), finish("tool_use"), STOP))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsInvalidToolUseIdInLegacyStream() {
        var badId = "{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"\",\"name\":\"lookup\",\"input\":{}}}";
        assertThatThrownBy(() -> stream(START, badId))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }

    @Test
    void rejectsMismatchedSettledStopReasonInLegacyStream() {
        assertThatThrownBy(() -> stream(START, blockStart(), jsonDelta("{}"), stopBlock(), finish("end_turn"), STOP))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }
}
