package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Vertex translates legacy Chat functions for native calls; translation must not mutate the caller's body. */
class VertexLegacyFunctionTest {
    private static final String PRECISION = "0.123456789012345678901";

    @Test
    void translatesLegacyFunctionsWithoutAnyHistoryOnlyWhenEnabled() {
        var chat = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}]}
                """);
        assertThatThrownBy(() -> VertexGeminiWire.request(chat, false, false)).isInstanceOf(OpenAiApi.Failure.class);
        var vertex = VertexGeminiWire.request(chat, true, false);
        assertThat(vertex.at("/tools/0/functionDeclarations/0/name").asText()).isEqualTo("lookup");
        assertThat(vertex.at("/contents/0/role").asText()).isEqualTo("user");
        assertThat(vertex.at("/contents/0/parts/0/text").asText()).isEqualTo("weather?");
    }

    @Test
    void rejectsLegacyStrictFunctionInsteadOfSilentlyDowngrading() {
        var chat = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","strict":true,"parameters":{"type":"object"}}]}
                """);
        assertRejected(chat);
        // Modern strict tools are equally unsupported.
        var modern = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "tools":[{"type":"function","function":{"name":"lookup","strict":true,"parameters":{"type":"object"}}}]}
                """);
        assertThatThrownBy(() -> VertexGeminiWire.request(modern, true, false)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void convertsSuccessiveLegacyCallsInOrderWithoutMutatingTheInput() {
        String arguments = "{\"ratio\":" + PRECISION + "}";
        var chat = request(
                """
                {"model":"alias","messages":[
                  {"role":"system","content":"rule"},
                  {"role":"user","content":"first"},
                  {"role":"assistant","function_call":{"name":"lookup","arguments":%s}},
                  {"role":"function","name":"lookup","content":"one"},
                  {"role":"assistant","content":"interim"},
                  {"role":"assistant","function_call":{"name":"lookup","arguments":"{}"}},
                  {"role":"function","name":"lookup","content":"two"},
                  {"role":"user","content":"next"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}]}
                """
                        .formatted(OpenAiChatJson.JSON.writeValueAsString(arguments)));
        String before = chat.toString();
        assertThatThrownBy(() -> VertexGeminiWire.request(chat, false, false)).isInstanceOf(OpenAiApi.Failure.class);
        var vertex = VertexGeminiWire.request(chat, true, false);
        assertThat(vertex.at("/contents/0/parts/0/text").asText()).isEqualTo("first");
        assertThat(vertex.at("/contents/1/role").asText()).isEqualTo("model");
        assertThat(vertex.at("/contents/1/parts/0/functionCall/name").asText()).isEqualTo("lookup");
        assertThat(vertex.at("/contents/1/parts/0/functionCall/args/ratio").asText())
                .isEqualTo(PRECISION);
        assertThat(vertex.at("/contents/2/parts/0/functionResponse/name").asText())
                .isEqualTo("lookup");
        assertThat(vertex.at("/contents/2/parts/0/functionResponse/response/output")
                        .asText())
                .isEqualTo("one");
        assertThat(vertex.at("/contents/3/parts/0/text").asText()).isEqualTo("interim");
        assertThat(vertex.at("/contents/4/parts/0/functionCall/args").size()).isZero();
        assertThat(vertex.at("/contents/5/parts/0/functionResponse/response/output")
                        .asText())
                .isEqualTo("two");
        assertThat(vertex.at("/contents/6/parts/0/text").asText()).isEqualTo("next");
        // System history is omitted, so contents index only the user/assistant/function turns.
        assertThat(vertex.at("/contents/2/role").asText()).isEqualTo("user");
        assertThat(vertex.at("/contents/3/role").asText()).isEqualTo("model");
        assertThat(vertex.at("/contents/4/role").asText()).isEqualTo("model");
        assertThat(vertex.at("/contents/5/role").asText()).isEqualTo("user");
        assertThat(vertex.at("/contents/6/role").asText()).isEqualTo("user");
        assertThat(vertex.path("contents").size()).isEqualTo(7);
        assertThat(vertex.at("/tools/0/functionDeclarations/0/parametersJsonSchema/type")
                        .asText())
                .isEqualTo("object");
        assertThat(chat.toString()).isEqualTo(before);
        assertThat(chat.path("messages").size()).isEqualTo(8);
        assertThat(chat.at("/messages/2/function_call/arguments").asText()).isEqualTo(arguments);
    }

    @Test
    void translatesCompleteModernFunctionHistoryAndRejectsInvalidCallIds() {
        var chat = request(
                """
                {"model":"alias","messages":[
                  {"role":"user","content":"weather?"},
                  {"role":"assistant","tool_calls":[{"id":"call_1","type":"function",
                     "function":{"name":"lookup","arguments":"{}"}}]},
                  {"role":"tool","tool_call_id":"call_1",
                   "content":[{"type":"text","text":"alpha"},{"type":"text","text":"beta"}]}],
                 "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}],
                 "tool_choice":"required"}
                """);
        var vertex = VertexGeminiWire.request(chat, true, false);
        assertThat(vertex.at("/contents/1/parts/0/functionCall/name").asText()).isEqualTo("lookup");
        assertThat(vertex.at("/contents/1/parts/0/functionCall/args").size()).isZero();
        assertThat(vertex.at("/contents/2/parts/0/functionResponse/name").asText())
                .isEqualTo("lookup");
        assertThat(vertex.at("/contents/2/parts/0/functionResponse/response/output")
                        .asText())
                .isEqualTo("alphabeta");
        assertThat(vertex.at("/toolConfig/functionCallingConfig/mode").asText()).isEqualTo("ANY");
        assertThat(vertex.at("/toolConfig/functionCallingConfig/allowedFunctionNames")
                        .isMissingNode())
                .isTrue();
        // Structured mode accepts only a single textual JSON object as the tool result.
        assertThatThrownBy(() -> VertexGeminiWire.request(chat.deepCopy(), true, true))
                .isInstanceOf(OpenAiApi.Failure.class);

        var duplicate = chat.deepCopy();
        var duplicated = (ArrayNode) duplicate.at("/messages/1/tool_calls");
        duplicated.add(duplicated.get(0).deepCopy());
        assertRejected(duplicate);

        var blank = chat.deepCopy();
        ((ObjectNode) blank.at("/messages/1/tool_calls/0")).put("id", "  ");
        assertRejected(blank);

        var unknown = chat.deepCopy();
        ((ObjectNode) unknown.at("/messages/2")).put("tool_call_id", "call_missing");
        assertRejected(unknown);
    }

    @Test
    void keepsRejectingModernToolsWithParallelToolCallsDisabled() {
        var chat = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}],
                 "parallel_tool_calls":false}
                """);
        assertThatThrownBy(() -> VertexGeminiWire.request(chat, true, false)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void mapsNamedAndScalarToolChoicesToVertexModes() {
        var named = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}],
                 "function_call":{"name":"lookup"}}
                """);
        var any = VertexGeminiWire.request(named, true, false);
        assertThat(any.at("/toolConfig/functionCallingConfig/mode").asText()).isEqualTo("ANY");
        assertThat(any.at("/toolConfig/functionCallingConfig/allowedFunctionNames/0")
                        .asText())
                .isEqualTo("lookup");
        var none = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}],
                 "function_call":"none"}
                """);
        assertThat(VertexGeminiWire.request(none, true, false)
                        .at("/toolConfig/functionCallingConfig/mode")
                        .asText())
                .isEqualTo("NONE");
        var auto = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """);
        assertThat(VertexGeminiWire.request(auto, true, false)
                        .at("/toolConfig/functionCallingConfig/mode")
                        .asText())
                .isEqualTo("AUTO");
    }

    @Test
    void decodesPlainTextAndPreciseFunctionCallsButRejectsAmbiguousFinishes() {
        var text = VertexGeminiWire.response(candidate("hello", "STOP"), true);
        assertThat(text.at("/choices/0/finish_reason").asText()).isEqualTo("stop");
        assertThat(text.at("/choices/0/message/content").asText()).isEqualTo("hello");
        assertThat(text.at("/choices/0/message/tool_calls").isMissingNode()).isTrue();
        assertThat(text.at("/choices/0/message/function_call").isMissingNode()).isTrue();
        var call = VertexGeminiWire.response(
                candidate(
                        null,
                        "STOP",
                        "{\"functionCall\":{\"name\":\"lookup\",\"args\":{\"ratio\":" + PRECISION + "}}}"),
                true);
        assertThat(call.at("/choices/0/finish_reason").asText()).isEqualTo("function_call");
        assertThat(call.at("/choices/0/message/content").isNull()).isTrue();
        assertThat(call.at("/choices/0/message/function_call/name").asText()).isEqualTo("lookup");
        assertThat(call.at("/choices/0/message/function_call/arguments").asText())
                .isEqualTo("{\"ratio\":" + PRECISION + "}");
        assertThat(call.at("/choices/0/message/tool_calls").isMissingNode()).isTrue();
        var dup = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}";
        assertRejectedResponse(candidate(null, "STOP", dup, dup));
        assertRejectedResponse(candidate(null, "MAX_TOKENS", dup));
        assertRejectedResponse(candidate(null, "SAFETY", dup));
    }

    @Test
    void streamsFunctionCallsOnlyWhenCompleteAndStopped() {
        var call = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}";
        var events = new VertexGeminiWire.Events("alias", 4096, true);
        var first = candidate(null, null, call);
        var stopped = candidate(null, "STOP", call);
        // A partial, unfinished event is accepted and withheld; a second call in the same stream is refused.
        events.accept(first, ignored -> {});
        assertThatThrownBy(() -> events.accept(stopped, ignored -> {})).isInstanceOf(OpenAiApi.Failure.class);
        var stalled = new VertexGeminiWire.Events("alias", 4096, true);
        stalled.accept(first, ignored -> {});
        assertThatThrownBy(() -> stalled.end(ignored -> {})).isInstanceOf(OpenAiApi.Failure.class);
        var truncated = new VertexGeminiWire.Events("alias", 4096, true);
        truncated.accept(first, ignored -> {});
        assertThatThrownBy(() -> truncated.accept(candidate(null, "MAX_TOKENS"), ignored -> {}))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void reportsSafetyBlocksAndWithheldCallsAsTerminalFailures() {
        var call = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}";
        var safety = "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}".getBytes(StandardCharsets.UTF_8);
        var blocked = new VertexGeminiWire.Events("alias", 4096, true);
        var chunks = new ArrayList<ObjectNode>();
        blocked.accept(safety, chunks::add);
        blocked.end(chunks::add);
        assertThat(chunks.get(chunks.size() - 1).at("/choices/0/finish_reason").asText())
                .isEqualTo("content_filter");
        for (var chunk : chunks)
            assertThat(chunk.at("/choices/0/delta/function_call").isMissingNode())
                    .isTrue();

        var unfinished = new VertexGeminiWire.Events("alias", 4096, true);
        var withheld = new ArrayList<ObjectNode>();
        unfinished.accept(candidate(null, null, call), withheld::add);
        assertThatThrownBy(() -> unfinished.accept(safety, withheld::add)).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(withheld).isEmpty();

        var duplicated = new VertexGeminiWire.Events("alias", 4096, true);
        var emitted = new ArrayList<ObjectNode>();
        assertThatThrownBy(() -> duplicated.accept(candidate(null, "STOP", call, call), emitted::add))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(emitted).isEmpty();
    }

    @Test
    void preservesPreciseLegacyArgumentsThroughACompactTextAndCallEvent() {
        var call = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{\"ratio\":" + PRECISION + "}}}";
        var events = new VertexGeminiWire.Events("alias", 4096, true);
        var chunks = new ArrayList<ObjectNode>();
        events.accept(candidate("thinking", "STOP", call), chunks::add);
        assertThat(chunks).isNotEmpty();
        for (var chunk : chunks)
            assertThat(chunk.at("/choices/0/delta/function_call").isMissingNode())
                    .as("no function_call is visible before end()")
                    .isTrue();
        events.end(chunks::add);
        var terminal = chunks.get(chunks.size() - 1);
        assertThat(terminal.at("/choices/0/finish_reason").asText()).isEqualTo("function_call");
        assertThat(terminal.at("/choices/0/delta/function_call/name").asText()).isEqualTo("lookup");
        assertThat(terminal.at("/choices/0/delta/function_call/arguments").asText())
                .isEqualTo("{\"ratio\":" + PRECISION + "}");
        assertThat(terminal.at("/choices/0/delta/tool_calls").isMissingNode()).isTrue();
    }

    @Test
    void rejectsMalformedLegacyCallsWithoutEmittingTheInvalidFrame() {
        // Legacy streams store the whole native call, so each malformed shape is rejected within its frame before that
        // frame emits text.
        for (var call : new String[] {
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":[]}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":\"{}\"}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":null}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":true}}",
            "{\"functionCall\":{\"args\":{}}}",
            "{\"functionCall\":{\"name\":\"\",\"args\":{}}}",
            "{\"functionCall\":{\"name\":7,\"args\":{}}}",
            "{\"thought\":true,\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}",
            "[{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}]"
        }) {
            assertRejectedResponse(candidate(null, "STOP", call));
            var events = new VertexGeminiWire.Events("alias", 4096, true);
            var chunks = new ArrayList<ObjectNode>();
            // Leading text is accepted and withheld; the malformed call in the same frame is still refused.
            assertThatThrownBy(() -> events.accept(candidate("partial", "STOP", call), chunks::add))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(chunks).as(call).isEmpty();
        }
        // Ordinary text in an earlier frame is emitted once; the later malformed call adds no further frames.
        var later = new VertexGeminiWire.Events("alias", 4096, true);
        var emitted = new ArrayList<ObjectNode>();
        later.accept(candidate("partial", null), emitted::add);
        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).at("/choices/0/delta/content").asText()).isEqualTo("partial");
        assertThatThrownBy(() -> later.accept(
                        candidate(null, "STOP", "{\"functionCall\":{\"name\":\"lookup\",\"args\":[]}}"), emitted::add))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(emitted).hasSize(1);
        // An empty envelope is neither a prompt block nor a candidate.
        assertRejectedResponse("{}".getBytes(StandardCharsets.UTF_8));
        var empty = new VertexGeminiWire.Events("alias", 4096, true);
        assertThatThrownBy(() -> empty.accept("{}".getBytes(StandardCharsets.UTF_8), ignored -> {}))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> empty.end(ignored -> {})).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsFragmentedOrMalformedCallsBeforeEmittingTheFrame() {
        var streamed =
                "{\"functionCall\":{\"name\":\"lookup\",\"partialArgs\":[{\"jsonPath\":\"q\",\"stringValue\":\"x\"}]}}";
        for (var call : new String[] {
            "{\"functionCall\":{\"name\":\"lookup\",\"partialArgs\":[]}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"partialArgs\":null}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"partialArgs\":[\"{\"]}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"partialArgs\":null}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"willContinue\":true}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"willContinue\":null}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"willContinue\":\"false\"}}",
            "{\"functionCall\":{\"name\":\"lookup\",\"args\":{},\"partialArgs\":[]}}",
            "{\"functionCall\":{\"partialArgs\":[{\"jsonPath\":\"q\",\"stringValue\":\"x\"}]}}",
            "{\"functionCall\":null}",
            "{\"functionCall\":\"lookup\"}",
            streamed
        }) {
            // Leading text is accepted and withheld; the incomplete call in the same frame is still refused.
            var body = candidate("partial", "STOP", call);
            assertThatThrownBy(() -> VertexGeminiWire.response(body, false))
                    .as(call)
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertRejectedResponse(body);
            for (boolean legacy : new boolean[] {false, true}) {
                var events = new VertexGeminiWire.Events("alias", 4096, legacy);
                var chunks = new ArrayList<ObjectNode>();
                assertThatThrownBy(() -> events.accept(body, chunks::add))
                        .as(call)
                        .isInstanceOf(OpenAiApi.Failure.class);
                assertThat(chunks).as(call).isEmpty();
            }
        }
    }

    @Test
    void acceptsCompleteNativeCallsWithoutContinuationMarkersInBothBufferedModes() {
        // Omitted args and absent markers remain complete calls.
        var omitted = "{\"functionCall\":{\"name\":\"lookup\"}}";
        var finished = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{\"q\":\"x\"},\"willContinue\":false}}";
        for (boolean legacy : new boolean[] {false, true}) {
            assertThat(argumentsOf(VertexGeminiWire.response(candidate(null, "STOP", omitted), legacy), legacy))
                    .isEqualTo("{}");
            assertThat(argumentsOf(VertexGeminiWire.response(candidate(null, "STOP", finished), legacy), legacy))
                    .isEqualTo("{\"q\":\"x\"}");
            // The modern stream emits the tool on the first frame; legacy emits it on the last.
            for (var call : new String[] {omitted, finished}) {
                var events = new VertexGeminiWire.Events("alias", 4096, legacy);
                var chunks = new ArrayList<ObjectNode>();
                events.accept(candidate(null, "STOP", call), chunks::add);
                events.end(chunks::add);
                assertThat(argumentsOf(legacy ? chunks.getLast() : chunks.getFirst(), legacy))
                        .isEqualTo(omitted.equals(call) ? "{}" : "{\"q\":\"x\"}");
            }
        }
    }

    private static String argumentsOf(ObjectNode node, boolean legacy) {
        String path = node.at("/choices/0/message").isMissingNode() ? "/choices/0/delta" : "/choices/0/message";
        return legacy
                ? node.at(path + "/function_call/arguments").asText()
                : node.at(path + "/tool_calls/0/function/arguments").asText();
    }

    @Test
    void mapsBufferedLegacyPromptSafetyBlockToContentFilterLikeTheStream() {
        var safety = "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}".getBytes(StandardCharsets.UTF_8);
        var blocked = VertexGeminiWire.response(safety, true);
        assertThat(blocked.at("/choices/0/finish_reason").asText()).isEqualTo("content_filter");
        assertThat(blocked.at("/choices/0/message/content").isNull()).isTrue();
        assertThat(blocked.at("/choices/0/message/function_call").isMissingNode())
                .isTrue();
        assertThat(blocked.at("/choices/0/message/tool_calls").isMissingNode()).isTrue();
    }

    @Test
    void modernStreamEmitsToolCallsWhileLegacyEmitsOneWithheldFunctionCall() {
        var call = "{\"functionCall\":{\"name\":\"lookup\",\"args\":{}}}";
        var modern = new ArrayList<ObjectNode>();
        var modernEvents = new VertexGeminiWire.Events("alias", 4096);
        modernEvents.accept(candidate(null, "STOP", call), modern::add);
        modernEvents.end(modern::add);
        assertThat(modern.get(0).at("/choices/0/delta/tool_calls/0/type").asText())
                .isEqualTo("function");
        assertThat(modern.get(0)
                        .at("/choices/0/delta/tool_calls/0/function/name")
                        .asText())
                .isEqualTo("lookup");
        assertThat(modern.get(0).at("/choices/0/delta/function_call").isMissingNode())
                .isTrue();
        assertThat(modern.get(modern.size() - 1).at("/choices/0/finish_reason").asText())
                .isEqualTo("tool_calls");

        var legacy = new ArrayList<ObjectNode>();
        var legacyEvents = new VertexGeminiWire.Events("alias", 4096, true);
        legacyEvents.accept(candidate(null, "STOP", call), legacy::add);
        assertThat(legacy).isEmpty();
        legacyEvents.end(legacy::add);
        var terminal = legacy.get(legacy.size() - 1);
        assertThat(terminal.at("/choices/0/finish_reason").asText()).isEqualTo("function_call");
        assertThat(terminal.at("/choices/0/delta/function_call/name").asText()).isEqualTo("lookup");
        assertThat(terminal.at("/choices/0/delta/tool_calls").isMissingNode()).isTrue();
    }

    @Test
    void supportsLegacyFunctionsForGemini2AndClaudeTargets() {
        assertThat(VertexLlm.supportsLegacyFunctions("gemini-2.0-flash")).isTrue();
        assertThat(VertexLlm.supportsLegacyFunctions("gemini-2.5-pro")).isTrue();
        assertThat(VertexLlm.supportsLegacyFunctions("gemini-3.5-flash")).isFalse();
        assertThat(VertexLlm.supportsLegacyFunctions("claude-sonnet-4")).isTrue();
        assertThat(VertexLlm.supportsLegacyFunctions("claude-sonnet-4-6@default"))
                .isTrue();
        assertThat(VertexLlm.supportsLegacyFunctions("claude-sonnet-4@20250514"))
                .isTrue();
        assertThat(VertexLlm.supportsLegacyFunctions("claude-bad@../other")).isFalse();
        assertThat(VertexLlm.supportsLegacyFunctions(null)).isFalse();
    }

    @Test
    void preflightsOnlySupportedClaudeLegacyCallsWithoutRewritingTheFallback() {
        var vertex = new VertexLlm();
        String model = "claude-sonnet-4-6@default";
        var body = request(
                """
                {"model":"alias","messages":[{"role":"user","content":"weather?"}],
                 "functions":[{"name":"lookup","parameters":{"type":"object"}}]}
                """);
        var original = body.deepCopy();
        assertThat(vertex.supportsRequest(body, null, model)).isTrue();
        assertThat(body).isEqualTo(original);
        assertThat(vertex.supportsRequest(body, null, "claude-other@invalid")).isFalse();
        assertThat(vertex.supportsRequest(body.deepCopy().put("n", 2), null, model))
                .isFalse();
        assertThat(vertex.supportsRequest(body.deepCopy().put("temperature", 1.1), null, model))
                .isFalse();
        assertThat(vertex.supportsRequest(body.deepCopy().put("n", 4294967297L), null, model))
                .isFalse();
        assertThat(vertex.supportsRequest(body.deepCopy().put("n", 1.5), null, model))
                .isFalse();
        assertThat(vertex.supportsRequest(body.deepCopy().put("n", 1), null, model))
                .isTrue();
        assertThat(vertex.supportsRequest(body.deepCopy().put("function_call", "none"), null, model))
                .isTrue();
        assertThat(vertex.supportsRequest(body.deepCopy().put("parallel_tool_calls", false), null, model))
                .isFalse();
        var strict = body.deepCopy();
        ((ObjectNode) strict.at("/functions/0")).put("strict", true);
        assertThat(vertex.supportsRequest(strict, null, model)).isFalse();
        var remote = request(
                """
                {"model":"alias","messages":[{"role":"user","content":[{"type":"image_url",
                   "image_url":{"url":"https://example.org/pic.png"}}]}],"functions":[{"name":"lookup"}]}
                """);
        assertThat(vertex.supportsRequest(remote, null, model)).isFalse();
        body.remove("functions");
        assertThat(vertex.supportsRequest(body, null, model)).isFalse();
        body.putArray("tools").addObject().put("type", "function").set("function", original.at("/functions/0"));
        assertThat(vertex.supportsRequest(body, null, model)).isFalse();
    }

    private static byte[] candidate(String text, String finish, String... extra) {
        var parts = new StringBuilder();
        if (text != null) parts.append(String.format("{\"text\":\"%s\"}", text));
        for (var p : extra) parts.append(parts.isEmpty() ? "" : ",").append(p);
        return String.format(
                        "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[%s]}%s}]}",
                        parts, finish == null ? "" : ",\"finishReason\":\"" + finish + "\"")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static void assertRejectedResponse(byte[] body) {
        assertThatThrownBy(() -> VertexGeminiWire.response(body, true)).isInstanceOf(OpenAiApi.Failure.class);
    }

    private static void assertRejected(ObjectNode chat) {
        for (boolean structured : new boolean[] {false, true})
            assertThatThrownBy(() -> VertexGeminiWire.request(chat, true, structured))
                    .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode request(String json) {
        return OpenAiChatJson.request(json.getBytes(StandardCharsets.UTF_8));
    }
}
