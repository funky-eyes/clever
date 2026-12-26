package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.RETRIEVE;
import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmHeadroomTurnTest {
    @Test
    void responsesRelayOnlyNeedsTheToolCallsAndRoundUsageNotTheAssistantText() {
        var ccr = new LlmHeadroomTurn("turn", Wire.RESPONSES, Set.of("known"));
        var provider = (ObjectNode)
                JSON.readTree(
                        """
                {"id":"resp_1","usage":{"output_tokens":2},"output":[
                   {"type":"message","content":[{"type":"output_text","text":"private assistant answer"}]},
                   {"type":"reasoning","encrypted_content":"private reasoning"},
                   {"type":"function_call","call_id":"r","name":"headroom_retrieve","arguments":"{}"}]}
                """);
        var projected = ccr.responseForSidecar(provider);
        assertThat(projected.toString()).doesNotContain("private");
        assertThat(projected.at("/choices/0/message/content").isNull()).isTrue();
        assertThat(projected.at("/choices/0/message/tool_calls/0/id").textValue())
                .isEqualTo("r");
        assertThat(projected.at("/usage/output_tokens").intValue()).isEqualTo(2);
        assertThat(provider.toString()).contains("private assistant answer", "private reasoning");
        provider.withArray("output").remove(2);
        var done = ccr.responseForSidecar(provider);
        assertThat(done.at("/choices/0/message/tool_calls").isArray()).isTrue();
        assertThat(done.at("/choices/0/message/tool_calls").isEmpty()).isTrue();
        assertThat(done.at("/choices/0/finish_reason").textValue()).isEqualTo("stop");
    }

    private final LlmHeadroomTurn turn = new LlmHeadroomTurn("turn", Wire.MESSAGES, Set.of("known"));
    private final ObjectNode request = JSON.createObjectNode();
    private final ObjectNode response = JSON.createObjectNode();
    private final ObjectNode receipt = JSON.createObjectNode()
            .put("turn_id", "turn")
            .put("action", "redrive")
            .put("round", 1);

    LlmHeadroomTurnTest() {
        var history = request.putArray("messages");
        history.addObject().put("role", "user").put("content", "question");
        var tools = request.putArray("tools");
        for (var name : Set.of("lookup", RETRIEVE))
            tools.addObject().put("name", name).putObject("input_schema").put("type", "object");
        var retrieve = toolUse("r", RETRIEVE);
        retrieve.withObject("/input").put("hash", "known");
        var blocks = response.putArray("content");
        blocks.addObject().put("type", "text").put("text", "provider");
        blocks.add(toolUse("a", "lookup")).add(retrieve);
        var proposed = receipt.putObject("request").putArray("messages").addAll(history);
        proposed.addObject().put("role", "assistant").putArray("content").add(retrieve.deepCopy());
        proposed.addObject()
                .put("role", "user")
                .putArray("content")
                .addObject()
                .put("type", "tool_result")
                .put("tool_use_id", "r")
                .put("content", "result");
    }

    @Test
    void onlyReplaysProviderTextAndRetrievalAtTheCallLimit() {
        var blocks = response.withArray("content");
        for (int i = 2; i < 16; i++) blocks.add(toolUse("app-" + i, "lookup"));
        var next = turn.next(request, response, receipt, 0);
        assertThat(next.at("/messages/1/content"))
                .isEqualTo(JSON.createArrayNode().add(blocks.get(0)).add(blocks.get(2)));
        assertThat(next.at("/messages/2/content/0/tool_use_id").textValue()).isEqualTo("r");
        assertThat(request.path("messages").size()).isOne();
        assertThat(blocks.size()).isEqualTo(17);

        blocks.add(toolUse("one-too-many", "lookup"));
        rejectsRound();
    }

    @Test
    void rejectsUnknownApplicationAndDuplicateOrMissingIdsBeforeFiltering() {
        var blocks = response.withArray("content");
        for (var invalid : new ObjectNode[] {
            toolUse("b", "unknown"), toolUse("r", "lookup"), toolUse("a", "lookup"), toolUse("", "lookup")
        }) {
            blocks.add(invalid);
            rejectsRound();
            blocks.remove(blocks.size() - 1);
        }
        blocks.remove(2);
        rejectsRound();
    }

    @Test
    void countsAllToolUsesBeforeDeferringApplicationCalls() {
        var choice = request.putObject("tool_choice").put("type", "auto").put("disable_parallel_tool_use", true);
        rejectsRound();
        choice.put("disable_parallel_tool_use", false);
        assertThat(turn.next(request, response, receipt, 0)
                        .at("/messages/1/content")
                        .size())
                .isEqualTo(2);
        choice.put("disable_parallel_tool_use", true);
        response.withArray("content").remove(1);
        assertThat(turn.next(request, response, receipt, 0)
                        .at("/messages/1/content/0/text")
                        .textValue())
                .isEqualTo("provider");
    }

    @Test
    void validatesTheReceiptAgainstTheOriginalRetrieval() {
        var assistant = (ObjectNode) receipt.at("/request/messages/1/content/0");
        assistant.put("id", "a");
        rejectsRound();
        assistant.put("id", "r").withObject("/input").put("hash", "unknown");
        rejectsRound();
        assistant.withObject("/input").put("hash", "known").put("extra", "injected");
        rejectsRound();
        assistant.withObject("/input").remove("extra");
        ((ObjectNode) receipt.at("/request/messages/2/content/0")).put("tool_use_id", "a");
        rejectsRound();
    }

    @Test
    void replaysOnlyValidatedTextBlocksFromMessagesToolResults() {
        var result = (ObjectNode) receipt.at("/request/messages/2/content/0");
        var parts = result.putArray("content");
        rejectsRound();
        parts.addObject().put("type", "text").put("text", "first").put("private", "discard");
        var last = parts.addObject().put("type", "text").put("text", "第二段");
        var replay = turn.next(request, response, receipt, 0).at("/messages/2/content/0/content");
        assertThat(replay.size()).isEqualTo(2);
        assertThat(replay.get(0))
                .isEqualTo(JSON.createObjectNode().put("type", "text").put("text", "first"));
        assertThat(replay.get(1)).isEqualTo(last);
        last.put("type", "image");
        rejectsRound();
        last.put("type", "text").put("text", "<<ccr:known>>");
        rejectsRound();
        last.put("text", " ");
        rejectsRound();
    }

    @Test
    void chatDefersTheApplicationCallButRejectsItInTheReceipt() {
        var chat = new LlmHeadroomTurn("turn", Wire.CHAT, Set.of("known"));
        request.putArray("tools")
                .addObject()
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup");
        var message = response.putArray("choices")
                .addObject()
                .putObject("message")
                .put("role", "assistant")
                .putNull("content");
        var calls = message.putArray("tool_calls");
        var retrieve = calls.addObject().put("type", "function").put("id", "r");
        retrieve.putObject("function").put("name", RETRIEVE).put("arguments", "{\"hash\":\"known\"}");
        var application = calls.addObject().put("type", "function").put("id", "a");
        application.putObject("function").put("name", "lookup").put("arguments", "{}");
        var history = receipt.withObject("/request").putArray("messages").addAll(request.withArray("messages"));
        var offered = history.addObject()
                .put("role", "assistant")
                .put("reasoning_content", "sidecar")
                .putArray("tool_calls")
                .add(retrieve);
        history.addObject().put("role", "tool").put("tool_call_id", "r").put("content", "result");
        var next = chat.next(request, response, receipt, 0);
        assertThat(next.at("/messages/1/tool_calls"))
                .isEqualTo(JSON.createArrayNode().add(retrieve));
        assertThat(next.at("/messages/2/tool_call_id").textValue()).isEqualTo("r");
        assertThat(next.at("/messages/1").has("reasoning_content")).isFalse();
        message.put("reasoning_content", "provider").put("refusal", "internal");
        var assistant = chat.next(request, response, receipt, 0).at("/messages/1");
        assertThat(assistant.path("reasoning_content").stringValue(null)).isEqualTo("provider");
        assertThat(assistant.has("refusal")).isFalse();
        offered.add(application);
        assertThatThrownBy(() -> chat.next(request, response, receipt, 0)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void responsesStillRejectsMixedCalls() {
        var responses = new LlmHeadroomTurn("turn", Wire.RESPONSES, Set.of("known"));
        var input = JSON.createObjectNode();
        input.putArray("input").addObject().put("role", "user").put("content", "question");
        var output = JSON.createObjectNode();
        var calls = output.putArray("output");
        calls.addObject()
                .put("type", "function_call")
                .put("name", RETRIEVE)
                .put("call_id", "r")
                .put("arguments", "{\"hash\":\"known\"}");
        var history = receipt.withObject("/request").putArray("messages").addAll(input.withArray("input"));
        history.add(responses.responseForSidecar(output).at("/choices/0/message"));
        history.addObject().put("role", "tool").put("tool_call_id", "r").put("content", "result");
        assertThat(responses
                        .next(input, output, receipt, 0)
                        .at("/input/2/output")
                        .textValue())
                .isEqualTo("result");
        calls.addObject()
                .put("type", "function_call")
                .put("name", "lookup")
                .put("call_id", "a")
                .put("arguments", "{}");
        assertThatThrownBy(() -> responses.next(input, output, receipt, 0)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsLoneSurrogatesInTheInjectedRetrievalToolText() {
        var valid = JSON.createArrayNode();
        valid.addObject()
                .put("name", RETRIEVE)
                .put("description", "检索压缩上下文 📚")
                .putObject("input_schema")
                .put("type", "object")
                .putObject("properties")
                .putObject("hash")
                .put("type", "string");
        var installed = JSON.createObjectNode();
        turn.installTool(installed, valid);
        assertThat(installed.at("/tools/0/description").textValue()).isEqualTo("检索压缩上下文 📚");
        assertThat(installed.at("/tools/0/name").textValue()).isEqualTo(RETRIEVE);

        for (var invalid : new String[] {"raw \uD800 high", "raw \uDC00 low"}) {
            var offered = valid.deepCopy();
            ((ObjectNode) offered.path(0)).put("description", invalid);
            var target = JSON.createObjectNode();
            assertThatThrownBy(() -> turn.installTool(target, offered)).isInstanceOf(LlmHeadroom.Unavailable.class);
            assertThat(target.has("tools")).isFalse();
        }
        var nested = valid.deepCopy();
        ((ObjectNode) nested.path(0).path("input_schema").path("properties"))
                .set("\uDC00key", JSON.createObjectNode().put("type", "string"));
        var target = JSON.createObjectNode();
        assertThatThrownBy(() -> turn.installTool(target, nested)).isInstanceOf(LlmHeadroom.Unavailable.class);
        assertThat(target.has("tools")).isFalse();
    }

    private void rejectsRound() {
        assertThatThrownBy(() -> turn.next(request, response, receipt, 0)).isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode toolUse(String id, String name) {
        var block =
                JSON.createObjectNode().put("type", "tool_use").put("id", id).put("name", name);
        block.putObject("input");
        return block;
    }
}
