package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Legacy OpenAI-wire {@code functions}/{@code function_call} request, buffered and SSE behavior. */
class OpenAiLegacyFunctionTest {
    private static final String LEGACY_REQUEST =
            """
            {"model":"m","messages":[
              {"role":"user","content":"weather?"},
              {"role":"assistant","content":null,
               "function_call":{"name":"get_weather","arguments":"{\\"city\\":\\"x\\"}"}},
              {"role":"function","name":"get_weather","content":"sunny"}],
             "functions":[{"name":"get_weather","description":"d","parameters":{"type":"object"}}],
             "function_call":"auto"}
            """;

    private static OpenAiTools.Selection selection(String... names) {
        return new OpenAiTools.Selection(Set.of(names), 1, true);
    }

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static ObjectNode chunk(String id, ObjectNode... choices) {
        var chunk = JSON.createObjectNode()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", 1)
                .put("model", "m");
        var array = chunk.putArray("choices");
        for (var choice : choices) array.add(choice);
        return chunk;
    }

    private static ObjectNode choice(int index, String finish, ObjectNode delta) {
        var choice = JSON.createObjectNode().put("index", index);
        choice.set("delta", delta);
        if (finish == null) choice.putNull("finish_reason");
        else choice.put("finish_reason", finish);
        return choice;
    }

    private static ObjectNode delta() {
        return JSON.createObjectNode();
    }

    private static ObjectNode functionCallDelta(String name, String arguments) {
        var wrapper = delta();
        var call = wrapper.putObject("function_call");
        if (name != null) call.put("name", name);
        if (arguments != null) call.put("arguments", arguments);
        return wrapper;
    }

    @Test
    void acceptsLegacyTextualCallWithReasoningHistory() {
        String json =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":"plain"},
                  {"role":"assistant","content":"thinking","reasoning_content":"why",
                   "function_call":{"name":"get_weather","arguments":"{\\"city\\":\\"x\\"}"}},
                  {"role":"function","name":"get_weather","content":"sunny"},
                  {"role":"assistant","content":"done"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":{"name":"get_weather"}}
                """;
        var body = OpenAiChatJson.request(bytes(json));
        var selection = OpenAiTools.selection(body);
        assertThat(selection.names()).containsExactly("get_weather");
        assertThat(selection.legacy()).isTrue();
        assertThat(selection.maxCalls()).isOne();
    }

    @Test
    void acceptsLegacyBufferedTextAndReasoningContent() {
        String reply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":"seen","reasoning_content":"because",
                    "function_call":{"name":"lookup","arguments":"{\\"q\\":1}"}}}]}
                """;
        var projected = OpenAiChatJson.response(bytes(reply), "alias", selection("lookup"));
        assertThat(projected.at("/choices/0/message/content").textValue()).isEqualTo("seen");
        assertThat(projected.at("/choices/0/message/reasoning_content").textValue())
                .isEqualTo("because");
        assertThat(projected.at("/choices/0/message/function_call/arguments").textValue())
                .isEqualTo("{\"q\":1}");
    }

    @Test
    void rejectsMalformedLegacyDeclarations() {
        String template =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "functions":[%s],
                 "function_call":%s}
                """;
        String good = "{\"name\":\"lookup\",\"parameters\":{\"type\":\"object\"}}";
        for (String bad : List.of(
                // Duplicate names.
                good + "," + good,
                // Unknown definition field.
                "{\"name\":\"lookup\",\"x\":1,\"parameters\":{\"type\":\"object\"}}",
                // Parameters must be an object, not an array.
                "{\"name\":\"lookup\",\"parameters\":[]}",
                // Strict must be boolean.
                "{\"name\":\"lookup\",\"strict\":1,\"parameters\":{\"type\":\"object\"}}",
                // Description must be text.
                "{\"name\":\"lookup\",\"description\":{},\"parameters\":{\"type\":\"object\"}}")) {
            assertThatThrownBy(() -> OpenAiChatJson.request(bytes(template.formatted(bad, "\"auto\""))))
                    .as(bad)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        // A named function choice with an additional field is refused.
        assertThatThrownBy(
                        () -> OpenAiChatJson.request(bytes(template.formatted(good, "{\"name\":\"lookup\",\"x\":1}"))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMalformedLegacyHistories() {
        String functions = "[{\"name\":\"get_weather\",\"parameters\":{\"type\":\"object\"}},"
                + "{\"name\":\"other\",\"parameters\":{\"type\":\"object\"}}]";
        String template =
                """
                {"model":"m","messages":[%s],"functions":%s,"function_call":"auto"}
                """;
        String call = "{\"role\":\"assistant\",\"content\":null,"
                + "\"function_call\":{\"name\":\"get_weather\",\"arguments\":\"{}\"}}";
        for (String bad : List.of(
                // Missing result after a pending call.
                "{\"role\":\"user\",\"content\":\"hi\"}," + call + ",{\"role\":\"user\",\"content\":\"again\"}",
                // Extra result property.
                "{\"role\":\"user\",\"content\":\"hi\"}," + call
                        + ",{\"role\":\"function\",\"name\":\"get_weather\",\"content\":\"sunny\",\"x\":1}",
                // Result missing its name.
                "{\"role\":\"user\",\"content\":\"hi\"}," + call + ",{\"role\":\"function\",\"content\":\"sunny\"}",
                // Tool message in a legacy conversation.
                "{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":\"x\"},"
                        + "{\"role\":\"tool\",\"tool_call_id\":\"t\",\"content\":\"sunny\"}",
                // Assistant function_call with an extra field.
                "{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":null,"
                        + "\"x\":1,\"function_call\":{\"name\":\"get_weather\",\"arguments\":\"{}\"}}",
                // Result name does not match the pending call.
                "{\"role\":\"user\",\"content\":\"hi\"}," + call
                        + ",{\"role\":\"function\",\"name\":\"other\",\"content\":\"sunny\"}",
                // Invalid argument object on the historical call.
                "{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":null,"
                        + "\"function_call\":{\"name\":\"get_weather\",\"arguments\":\"[]\"}}",
                // Non-textual reasoning.
                "{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":null,"
                        + "\"reasoning_content\":5,\"function_call\":{\"name\":\"get_weather\",\"arguments\":\"{}\"}}",
                // Invalid content type.
                "{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":5,"
                        + "\"function_call\":{\"name\":\"get_weather\",\"arguments\":\"{}\"}}")) {
            assertThatThrownBy(() -> OpenAiChatJson.request(bytes(template.formatted(bad, functions))))
                    .as(bad)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        // A function result without any declared functions is refused.
        String orphan =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"},
                  {"role":"function","name":"get_weather","content":"sunny"}]}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(orphan))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMalformedLegacyBufferedResponsesForTextAndReasoning() {
        String template =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call","message":%s}]}
                """;
        var sel = selection("lookup");
        // Simultaneous tool_calls and function_call.
        String both = "{\"role\":\"assistant\",\"content\":null,"
                + "\"tool_calls\":[{\"id\":\"c\",\"type\":\"function\","
                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}],"
                + "\"function_call\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(both)), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Non-textual content beside a legacy call.
        String nonText = "{\"role\":\"assistant\",\"content\":5,"
                + "\"function_call\":{\"name\":\"lookup\",\"arguments\":\"{}\"}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(nonText)), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
        // An extra field on the function_call object.
        String extra = "{\"role\":\"assistant\",\"content\":null,"
                + "\"function_call\":{\"name\":\"lookup\",\"arguments\":\"{}\",\"x\":1}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(extra)), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
        // An invalid function name.
        String badName = "{\"role\":\"assistant\",\"content\":null,"
                + "\"function_call\":{\"name\":\"bad name\",\"arguments\":\"{}\"}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(badName)), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
        // A complete argument object over 64 KiB.
        String oversized = "{\"role\":\"assistant\",\"content\":null,"
                + "\"function_call\":{\"name\":\"lookup\",\"arguments\":\"{\\\"a\\\":\\\""
                + "x".repeat(70 * 1024) + "\\\"}\"}}";
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(oversized)), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamingLegacyRejectsScalarAndExtraFieldFragments() {
        // A scalar function_call is not an object.
        var scalar = delta().put("function_call", "nope");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, scalar))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // An object with an unknown field is refused.
        var extra = delta();
        extra.putObject("function_call")
                .put("name", "lookup")
                .put("arguments", "{}")
                .put("x", 1);
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, extra))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void validatesUnicodeInDecodedLegacyArgumentsWithoutRepairingOrDoubleDecoding() {
        String high = "\\uD83D";
        String low = "\\uDE03";
        for (String invalid : List.of(
                "{\"q\":\"" + (char) 0xd800 + "\"}",
                "{\"q\":[{\"nested\":\"" + high + "\"}]}",
                "{\"q\":[{\"" + low + "\":null}]}",
                "{\"q\":\"" + low + high + "\"}")) {
            assertThat(OpenAiTools.argumentsStrictJson(invalid)).isFalse();
        }
        for (String valid :
                List.of("{\"" + high + low + "\":[\"中文😃\",null,1,true,{}]}", "{\"literal\":\"\\\\uD800\"}")) {
            assertThat(OpenAiTools.argumentsStrictJson(valid)).isTrue();
        }
    }

    @Test
    void acceptsLegacyRequestDeclarationsAndHistory() {
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        assertThat(body.path("functions").isArray()).isTrue();
        assertThat(body.path("function_call").textValue()).isEqualTo("auto");
        assertThat(body.at("/messages/1/function_call/name").textValue()).isEqualTo("get_weather");
        assertThat(body.at("/messages/2/role").textValue()).isEqualTo("function");
        assertThat(body.at("/messages/2/name").textValue()).isEqualTo("get_weather");
        var selection = OpenAiTools.selection(body);
        assertThat(selection.names()).containsExactly("get_weather");
        assertThat(selection.maxCalls()).isOne();
    }

    @Test
    void namedFunctionChoiceIsAuthorizedAgainstDeclarations() {
        var body = OpenAiChatJson.request(bytes(
                LEGACY_REQUEST.replace("\"function_call\":\"auto\"", "\"function_call\":{\"name\":\"get_weather\"}")));
        assertThat(body.at("/function_call/name").textValue()).isEqualTo("get_weather");
    }

    @Test
    void acceptsLegacyBufferedFunctionCallResponse() {
        var reply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{\\"q\\":\\"x\\"}"}}}]}
                """;
        var projected = OpenAiChatJson.response(bytes(reply), "alias", selection("lookup"));
        assertThat(projected.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
        assertThat(projected.at("/choices/0/message/function_call/name").textValue())
                .isEqualTo("lookup");
        assertThat(projected.at("/choices/0/message/function_call/arguments").textValue())
                .isEqualTo("{\"q\":\"x\"}");
    }

    @Test
    void acceptsLegacyStreamFunctionCallPerChoice() {
        var chunks = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        var first = delta().put("role", "assistant");
        first.putObject("function_call").put("name", "lookup").put("arguments", "{\"q\":");
        var start = chunks.transform(chunk("c1", choice(0, null, first)));
        // Nothing is emitted until a validated finish_reason:function_call frame.
        assertThat(start.at("/choices/0/delta/function_call").isMissingNode()).isTrue();
        var second = delta();
        second.putObject("function_call").put("arguments", "\"x\"}");
        var mid = chunks.transform(chunk("c1", choice(0, null, second)));
        assertThat(mid.at("/choices/0/delta/function_call").isMissingNode()).isTrue();
        var terminal = chunks.transform(chunk("c1", choice(0, "function_call", delta())));
        assertThat(terminal.at("/choices/0/finish_reason").textValue()).isEqualTo("function_call");
        assertThat(terminal.at("/choices/0/delta/function_call/name").textValue())
                .isEqualTo("lookup");
        assertThat(terminal.at("/choices/0/delta/function_call/arguments").textValue())
                .isEqualTo("{\"q\":\"x\"}");
        assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
    }

    @Test
    void legacyStreamAcceptsJustOneFinalUsageEvenWhenHidden() {
        for (boolean include : List.of(true, false)) {
            for (boolean attached : List.of(true, false)) {
                var chunks = new OpenAiStreamChunks("x", include, null, selection("lookup"));
                var call = delta();
                call.putObject("function_call").put("name", "lookup").put("arguments", "{}");
                var finish = chunk("c1", choice(0, "function_call", call));
                var usage = JSON.createObjectNode()
                        .put("prompt_tokens", 5)
                        .put("completion_tokens", 7)
                        .put("total_tokens", 12);
                if (attached) finish.set("usage", usage);
                else finish.putNull("usage");
                chunks.transform(finish);
                if (!attached) chunks.transform(chunk("c1").set("usage", usage));
                assertThat(chunks.counts().total()).isEqualTo(12);
                var duplicate = chunk("c1");
                duplicate.set(
                        "usage",
                        attached
                                ? usage
                                : usage.deepCopy()
                                        .put("prompt_tokens", 91)
                                        .put("completion_tokens", 2)
                                        .put("total_tokens", 93));
                assertThatThrownBy(() -> chunks.transform(duplicate)).isInstanceOf(OpenAiApi.Failure.class);
                assertThat(chunks.counts().total()).isEqualTo(12);
            }
        }
    }

    @Test
    void keepsInterleavedLegacyChoicesIndependent() {
        var chunks = new OpenAiStreamChunks(
                "x", false, null, new OpenAiTools.Selection(Set.of("lookup"), 1, true), false, null, false, 2);
        // The stream state must key the legacy fragments per choice index, never mix them, and never leak a partial
        // function_call before a validated finish.
        var zero = delta();
        zero.putObject("function_call").put("name", "lookup").put("arguments", "{\"a\":");
        var one = delta();
        one.putObject("function_call").put("name", "lookup").put("arguments", "{\"b\":");
        var both = chunks.transform(chunk("c1", choice(0, null, zero), choice(1, null, one)));
        assertThat(both.at("/choices/0/delta/function_call").isMissingNode()).isTrue();
        assertThat(both.at("/choices/1/delta/function_call").isMissingNode()).isTrue();
        var zeroEnd = delta();
        zeroEnd.putObject("function_call").put("arguments", "1}");
        var oneEnd = delta();
        oneEnd.putObject("function_call").put("arguments", "2}");
        chunks.transform(chunk("c1", choice(1, null, oneEnd)));
        chunks.transform(chunk("c1", choice(0, null, zeroEnd)));
        var zeroFinish = chunks.transform(chunk("c1", choice(0, "function_call", delta())));
        assertThat(zeroFinish.at("/choices/0/delta/function_call/arguments").textValue())
                .isEqualTo("{\"a\":1}");
        var oneFinish = chunks.transform(chunk("c1", choice(1, "function_call", delta())));
        // A single-choice frame lands at /choices/0 even when its choice index is 1.
        assertThat(oneFinish.at("/choices/0/index").intValue()).isEqualTo(1);
        assertThat(oneFinish.at("/choices/0/delta/function_call/arguments").textValue())
                .isEqualTo("{\"b\":2}");
        assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
    }

    @Test
    void rejectsMalformedLegacyRequests() {
        for (String bad : List.of(
                LEGACY_REQUEST.replace("\"functions\":[{", "\"functions\":{\"x\":{"),
                LEGACY_REQUEST.replace("\"function_call\":\"auto\"", "\"function_call\":\"required\""),
                LEGACY_REQUEST.replace("\"function_call\":\"auto\"", "\"function_call\":{\"name\":\"other\"}"),
                LEGACY_REQUEST.replace(
                        "\"role\":\"function\",\"name\":\"get_weather\"",
                        "\"role\":\"function\",\"name\":\"missing\""))) {
            assertThatThrownBy(() -> OpenAiChatJson.request(bytes(bad))).as(bad).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsMixedLegacyAndToolDeclarations() {
        var mixed = LEGACY_REQUEST.replace(
                "\"function_call\":\"auto\"",
                "\"function_call\":\"auto\",\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"lookup\"}}]");
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(mixed))).isInstanceOf(OpenAiApi.Failure.class);
        var mixedChoice = LEGACY_REQUEST.replace(
                "\"function_call\":\"auto\"", "\"function_call\":\"auto\",\"tool_choice\":\"auto\"");
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(mixedChoice))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMalformedLegacyBufferedResponses() {
        String reply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}]}
                """;
        // Unknown function name.
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(reply), "alias", selection("other")))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Finish reason disagrees with the call.
        var wrongFinish = reply.replace("\"finish_reason\":\"function_call\"", "\"finish_reason\":\"stop\"");
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(wrongFinish), "alias", selection("lookup")))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Arguments are not text.
        var badArguments = reply.replace("\"arguments\":\"{}\"", "\"arguments\":{}");
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(badArguments), "alias", selection("lookup")))
                .isInstanceOf(OpenAiApi.Failure.class);
        // An undeclared legacy call on a normal tool request is refused.
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(reply), "alias", OpenAiTools.Selection.NONE))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMalformedLegacyStreamFragments() {
        // Arguments before a name.
        var argumentsFirst = delta();
        argumentsFirst.putObject("function_call").put("arguments", "{}");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, argumentsFirst))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Name not declared.
        var unknown = delta();
        unknown.putObject("function_call").put("name", "other");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, unknown))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Finish without any legacy call.
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, "function_call", delta()))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Mixed tool_calls and function_call in one choice.
        var mixed = delta();
        mixed.putObject("function_call").put("name", "lookup");
        mixed.putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", "{}");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, mixed))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Unbounded fragmented arguments.
        var huge = delta();
        huge.putObject("function_call").put("name", "lookup").put("arguments", "x".repeat(80 * 1024));
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, huge))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void usageEstimatorCountsLegacyCallOutput() {
        var message = JSON.createObjectNode()
                .put("role", "assistant")
                .putNull("content")
                .set(
                        "function_call",
                        JSON.createObjectNode().put("name", "lookup").put("arguments", "{\"q\":\"x\"}"));
        var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST));
        var estimator = LlmUsageEstimator.chat(body, "m", false);
        assertThat(estimator).isNotNull();
        estimator.observe(message);
        var counts = estimator.counts();
        assertThat(counts).isNotNull();
        assertThat(counts.output()).isPositive();
    }

    @Test
    void historicalAuthorizationUsesAllDeclaredNamesEvenWhenChoiceNoneOrNamed() {
        var none =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"function","name":"get_weather","content":"sunny"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"none"}
                """;
        var body = OpenAiChatJson.request(bytes(none));
        assertThat(OpenAiTools.selection(body).legacy()).isTrue();
        var named =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"function","name":"get_weather","content":"sunny"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}},
                              {"name":"other","parameters":{"type":"object"}}],
                 "function_call":{"name":"other"}}
                """;
        var namedBody = OpenAiChatJson.request(bytes(named));
        assertThat(namedBody.at("/function_call/name").textValue()).isEqualTo("other");
    }

    @Test
    void rejectsMixedLegacyAndModernHistory() {
        var mixedTools =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,
                   "tool_calls":[{"id":"call_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
                  {"role":"tool","tool_call_id":"call_1","content":"x"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(mixedTools))).isInstanceOf(OpenAiApi.Failure.class);
        // A legacy function_call without any declared functions is refused outright.
        var noFunctions =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(noFunctions))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsLegacyFunctionResultWithoutMatchingCall() {
        var orphan =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"function","name":"get_weather","content":"sunny"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(orphan))).isInstanceOf(OpenAiApi.Failure.class);
        var mismatched =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"function","name":"other","content":"sunny"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}},
                              {"name":"other","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(mismatched))).isInstanceOf(OpenAiApi.Failure.class);
        var missing =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"user","content":"again"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(missing))).isInstanceOf(OpenAiApi.Failure.class);
        var nonString =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"function","name":"get_weather","content":{"bad":1}}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(nonString))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsLegacyReplyToModernRequestAndModernReplyToLegacy() {
        var legacyReply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}]}
                """;
        var modern = new OpenAiTools.Selection(Set.of("lookup"), 1);
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(legacyReply), "alias", modern))
                .isInstanceOf(OpenAiApi.Failure.class);
        var modernReply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"tool_calls",
                   "message":{"role":"assistant","content":null,
                    "tool_calls":[{"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(modernReply), "alias", selection("lookup")))
                .isInstanceOf(OpenAiApi.Failure.class);
        var legacyDelta = delta();
        legacyDelta.putObject("function_call").put("name", "lookup").put("arguments", "{}");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, modern)
                        .transform(chunk("c1", choice(0, null, legacyDelta))))
                .isInstanceOf(OpenAiApi.Failure.class);
        var toolDelta = delta();
        toolDelta
                .putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", "{}");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, toolDelta))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void requiresStrictJsonObjectArguments() {
        String template =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":%s}}}]}
                """;
        var sel = selection("lookup");
        assertThat(OpenAiChatJson.response(bytes(template.formatted("\"{\\\"a\\\":1}\"")), "alias", sel))
                .isNotNull();
        for (String bad : List.of(
                "\"{\\\"a\\\":1,\\\"a\\\":2}\"", "\"{}{}\"", "\"{\\\"a\\\":\"", "\"5\"", "\"null\"", "\"[1,2]\"")) {
            assertThatThrownBy(() -> OpenAiChatJson.response(bytes(template.formatted(bad)), "alias", sel))
                    .as(bad)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var missingArguments =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup"}}}]}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(missingArguments), "alias", sel))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamingRequiresNameThenFragmentsAndValidObject() {
        // Name-only then finish is refused: no arguments were streamed.
        var nameOnly = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        nameOnly.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", null))));
        assertThatThrownBy(() -> nameOnly.transform(chunk("c1", choice(0, "function_call", delta()))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // A repeated name on a later fragment is refused.
        var repeated = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        repeated.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{"))));
        assertThatThrownBy(() -> repeated.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "}")))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // An empty {} function_call fragment carries neither name nor arguments and is refused.
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, functionCallDelta(null, null)))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Truncated arguments never validate at finish.
        var invalid = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        invalid.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{"))));
        assertThatThrownBy(() -> invalid.transform(chunk("c1", choice(0, "function_call", delta()))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // A finish without any legacy fragment is refused.
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, "function_call", delta()))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamingRejectsWrongFinishWhileLegacyBuffered() {
        for (String finish : List.of("length", "content_filter", "stop", "tool_calls")) {
            var chunks = new OpenAiStreamChunks("x", false, null, selection("lookup"));
            chunks.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{}"))));
            assertThatThrownBy(() -> chunks.transform(chunk("c1", choice(0, finish, delta()))))
                    .as(finish)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void streamingLegacyRejectsExplicitNullsAndMissingArguments() {
        // Explicit null name is refused.
        var nullName = delta();
        nullName.putObject("function_call").putNull("name").put("arguments", "{}");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, nullName))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Explicit null arguments is refused.
        var nullArguments = delta();
        nullArguments.putObject("function_call").put("name", "lookup").putNull("arguments");
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, nullArguments))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // A non-first fragment missing arguments is refused.
        var started = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        started.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{"))));
        assertThatThrownBy(() -> started.transform(chunk("c1", choice(0, null, functionCallDelta(null, null)))))
                .isInstanceOf(OpenAiApi.Failure.class);
        // Scalar arguments are refused.
        var scalar = delta();
        scalar.putObject("function_call").put("name", "lookup").put("arguments", 5);
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, scalar))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamingLegacyArgumentsBoundary() {
        String exact = "{\"a\":\"" + "x".repeat(65536 - 8) + "\"}";
        assertThat(exact.getBytes(StandardCharsets.UTF_8).length).isEqualTo(65536);
        var accepted = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        accepted.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", exact))));
        var finish = accepted.transform(chunk("c1", choice(0, "function_call", delta())));
        assertThat(finish.at("/choices/0/delta/function_call/arguments").textValue())
                .isEqualTo(exact);
        var over = "{\"a\":\"" + "x".repeat(65536 - 7) + "\"}";
        assertThatThrownBy(() -> new OpenAiStreamChunks("x", false, null, selection("lookup"))
                        .transform(chunk("c1", choice(0, null, functionCallDelta("lookup", over)))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamingLegacyPreservesRefusalAndContent() {
        var chunks = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        var first = functionCallDelta("lookup", "{}");
        first.put("content", "thinking");
        var start = chunks.transform(chunk("c1", choice(0, null, first)));
        // Ordinary content is forwarded on its own frame; the legacy call only appears on finish.
        assertThat(start.at("/choices/0/delta/content").textValue()).isEqualTo("thinking");
        var finish = chunks.transform(chunk("c1", choice(0, "function_call", delta())));
        assertThat(finish.at("/choices/0/delta/function_call/arguments").textValue())
                .isEqualTo("{}");
        // Refusal is forwarded on its own frame too.
        var refused = new OpenAiStreamChunks("x", false, null, selection("lookup"));
        var withRefusal = functionCallDelta("lookup", "{}");
        withRefusal.put("refusal", "no");
        var refusalStart = refused.transform(chunk("c1", choice(0, null, withRefusal)));
        assertThat(refusalStart.at("/choices/0/delta/refusal").textValue()).isEqualTo("no");
        refused.transform(chunk("c1", choice(0, "function_call", delta())));
    }

    @Test
    void bufferedLegacyPreservesRefusalAndRejectsMissingPayload() {
        var refusal =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,"refusal":"no",
                    "function_call":{"name":"lookup","arguments":"{}"}}}]}
                """;
        var projected = OpenAiChatJson.response(bytes(refusal), "alias", selection("lookup"));
        assertThat(projected.at("/choices/0/message/refusal").textValue()).isEqualTo("no");
        // function_call finish without a payload is refused.
        var emptyPayload =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null}}]}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(emptyPayload), "alias", selection("lookup")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void bufferedLegacyRejectsNonStringRefusal() {
        checkBufferedRefusal(
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}]}
                """,
                selection("lookup"));
    }

    @Test
    void bufferedLegacyCallsRequireWellFormedProjectedText() {
        var body = (ObjectNode)
                JSON.readTree(
                        """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}]}
                """);
        var message = (ObjectNode) body.at("/choices/0/message");
        var tools = selection("lookup");
        String text = "晴れ😃 literal \\uD800";
        for (String field : List.of("content", "refusal", "reasoning_content", "reasoning", "reasoning_text")) {
            for (String invalid : List.of("bad \uD83D text", "bad \uDE00 text")) {
                message.put(field, invalid);
                assertThatThrownBy(() -> OpenAiChatJson.response(body, "alias", tools))
                        .as("invalid Unicode in %s", field)
                        .isInstanceOf(OpenAiApi.Failure.class);
            }
            message.put(field, text);
            var projected = OpenAiChatJson.response(body, "alias", tools).at("/choices/0/message");
            assertThat(projected
                            .path(field.startsWith("reasoning") ? "reasoning_content" : field)
                            .textValue())
                    .isEqualTo(text);
            message.putNull(field);
            assertThat(OpenAiChatJson.response(body, "alias", tools)
                            .at("/choices/0/message/function_call/name")
                            .textValue())
                    .isEqualTo("lookup");
        }
    }

    @Test
    void bufferedTextReplyRejectsNonStringRefusal() {
        checkBufferedRefusal(
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":"hello"}}]}
                """,
                OpenAiTools.Selection.NONE);
    }

    private static void checkBufferedRefusal(String reply, OpenAiTools.Selection tools) {
        var body = (ObjectNode) JSON.readTree(reply);
        var message = (ObjectNode) body.at("/choices/0/message");
        var baseline = OpenAiChatJson.response(body, "alias", tools);
        message.putNull("refusal");
        assertThat(OpenAiChatJson.response(body, "alias", tools)).isEqualTo(baseline);
        message.put("refusal", "declined");
        assertThat(OpenAiChatJson.response(body, "alias", tools)
                        .at("/choices/0/message/refusal")
                        .textValue())
                .isEqualTo("declined");
        for (String invalid : List.of("{}", "[]", "false", "5")) {
            message.set("refusal", JSON.readTree(invalid));
            assertThatThrownBy(() -> OpenAiChatJson.response(body, "alias", tools))
                    .as("refusal %s", invalid)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void functionCallFinishWithoutPayloadIsRejectedForEverySelection() {
        // A plain message (no function_call, ordinary content) must never be accepted as a function_call finish.
        var noPayload =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":"text"}}]}
                """;
        for (OpenAiTools.Selection sel : List.of(OpenAiTools.Selection.NONE, selection("lookup"))) {
            assertThatThrownBy(() -> OpenAiChatJson.response(bytes(noPayload), "alias", sel))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        // A normal chat reply without functions still projects unchanged.
        var ordinary =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":"hello"}}]}
                """;
        var projected = OpenAiChatJson.response(bytes(ordinary), "alias", OpenAiTools.Selection.NONE);
        assertThat(projected.at("/choices/0/finish_reason").textValue()).isEqualTo("stop");
        assertThat(projected.at("/choices/0/message/content").textValue()).isEqualTo("hello");
    }

    @Test
    void rejectsParallelToolCallsWithLegacyDeclarations() {
        var parallel =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto","parallel_tool_calls":true}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(parallel))).isInstanceOf(OpenAiApi.Failure.class);
    }

    private static ObjectNode usage(long in, long out) {
        return JSON.createObjectNode()
                .put("prompt_tokens", in)
                .put("completion_tokens", out)
                .put("total_tokens", in + out);
    }

    private static ObjectNode azureAnnotation(String finish, boolean filtered) {
        var choice = JSON.createObjectNode().put("index", 0);
        if (finish == null) choice.putNull("finish_reason");
        else choice.put("finish_reason", finish);
        choice.putObject("content_filter_offsets").put("offset", 0);
        choice.putObject("content_filter_results").putObject("hate").put("filtered", filtered);
        return choice;
    }

    @Test
    void azureLegacyTextStreamSkipsAnnotationsAndSettlesUsageOnce() {
        var chunks = new OpenAiStreamChunks("alias", true, null, selection("lookup"), true);
        var first = chunks.transform(chunk("c1", choice(0, null, delta().put("content", "hello"))));
        assertThat(first.at("/choices/0/delta/content").textValue()).isEqualTo("hello");
        assertThat(first.at("/model").textValue()).isEqualTo("alias");
        assertThat(chunks.counts()).isNull();

        // A partial annotation carries neither a delta nor a finish, so nothing is emitted and nothing is settled.
        assertThat(chunks.transform(chunk("c1", azureAnnotation(null, false)))).isNull();
        assertThat(chunks.counts()).isNull();

        // The annotation carries only choices, so the emitted frame must inherit the first frame's identity.
        var annotation = JSON.createObjectNode();
        annotation.putArray("choices").add(azureAnnotation("content_filter", false));
        var filtered = chunks.transform(annotation);
        assertThat(filtered.at("/id").textValue()).isEqualTo("c1");
        assertThat(filtered.at("/model").textValue()).isEqualTo("alias");
        assertThat(filtered.at("/created").intValue()).isEqualTo(1);
        assertThat(filtered.at("/choices/0/index").intValue()).isZero();
        assertThat(filtered.at("/choices/0/finish_reason").textValue()).isEqualTo("content_filter");
        assertThat(filtered.at("/choices/0/delta").isObject()).isTrue();
        assertThat(filtered.at("/choices/0/delta").isEmpty()).isTrue();
        assertThat(filtered.at("/choices/0/delta/function_call").isMissingNode())
                .isTrue();
        assertThat(filtered.has("usage")).isFalse();
        assertThat(chunks.counts()).isNull();

        var settled = chunks.transform(chunk("c1").set("usage", usage(5, 7)));
        assertThat(settled.at("/usage/total_tokens").intValue()).isEqualTo(12);
        assertThat(chunks.counts().total()).isEqualTo(12);
        assertThat(chunks.counts().input()).isEqualTo(5);
        assertThat(chunks.counts().output()).isEqualTo(7);

        // A second aggregate after the completed call is ambiguous and must not replace the settled counts.
        assertThatThrownBy(() -> chunks.transform(chunk("c1").set("usage", usage(91, 2))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(chunks.counts().total()).isEqualTo(12);
    }

    @Test
    void azureLegacyTextStreamRejectsFilteredAnnotationWithoutFinish() {
        var chunks = new OpenAiStreamChunks("alias", true, null, selection("lookup"), true);
        chunks.transform(chunk("c1", choice(0, null, delta().put("content", "hello"))));
        assertThatThrownBy(() -> chunks.transform(chunk("c1", azureAnnotation(null, true))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(chunks.counts()).isNull();
    }

    @Test
    void functionResultArrayContentIsRejected() {
        var arrayContent =
                """
                {"model":"m","messages":[
                  {"role":"user","content":"hi"},
                  {"role":"assistant","content":null,"function_call":{"name":"get_weather","arguments":"{}"}},
                  {"role":"function","name":"get_weather","content":[{"type":"text","text":"sunny"}]}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}],
                 "function_call":"auto"}
                """;
        assertThatThrownBy(() -> OpenAiChatJson.request(bytes(arrayContent))).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void bufferedLegacyRejectsInconsistentReportedTotals() {
        String template =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}],
                 "usage":{"prompt_tokens":5,"completion_tokens":7,"total_tokens":%d%s}}
                """;
        var sel = selection("lookup");
        for (String details : List.of("", ",\"completion_tokens_details\":{\"reasoning_tokens\":2}")) {
            for (int total : List.of(11, 13)) {
                assertThatThrownBy(
                                () -> OpenAiChatJson.response(bytes(template.formatted(total, details)), "alias", sel))
                        .as("total " + total + details)
                        .isInstanceOf(OpenAiApi.Failure.class);
            }
        }
    }

    @Test
    void bufferedLegacyKeepsTotalsProvenBySeparateReasoning() {
        String reply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"function_call",
                   "message":{"role":"assistant","content":null,
                    "function_call":{"name":"lookup","arguments":"{}"}}}],
                 "usage":{"prompt_tokens":5,"completion_tokens":7,"total_tokens":15,
                    "completion_tokens_details":{"reasoning_tokens":3}}}
                """;
        var projected = OpenAiChatJson.response(bytes(reply), "alias", selection("lookup"));
        var counts = OpenAiChatJson.reported(projected.get("usage"));
        assertThat(counts.total()).isEqualTo(15);
        assertThat(counts.input()).isEqualTo(5);
        assertThat(counts.output()).isEqualTo(10);
        assertThat(projected.at("/usage/completion_tokens").intValue()).isEqualTo(7);
        assertThat(projected
                        .at("/usage/completion_tokens_details/reasoning_tokens")
                        .intValue())
                .isEqualTo(3);
    }

    @Test
    void bufferedNonLegacyTextReplyKeepsOriginalTotalForNullAndNoneSelection() {
        // A nonlegacy control: ordinary text with a total above prompt+completion is not re-validated or rewritten.
        String reply =
                """
                {"object":"chat.completion","id":"c1","created":1,"model":"m","choices":[
                  {"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"hello"}}],
                 "usage":{"prompt_tokens":5,"completion_tokens":7,"total_tokens":13}}
                """;
        for (OpenAiTools.Selection sel : new OpenAiTools.Selection[] {null, OpenAiTools.Selection.NONE}) {
            var projected = OpenAiChatJson.response(bytes(reply), "alias", sel);
            assertThat(projected.at("/choices/0/finish_reason").textValue()).isEqualTo("stop");
            assertThat(projected.at("/choices/0/message/content").textValue()).isEqualTo("hello");
            assertThat(projected.at("/usage/total_tokens").intValue())
                    .as("selection %s", sel)
                    .isEqualTo(13);
            assertThat(projected.at("/usage/prompt_tokens").intValue()).isEqualTo(5);
            assertThat(projected.at("/usage/completion_tokens").intValue()).isEqualTo(7);
        }
    }

    @Test
    void streamingLegacyRejectsInconsistentReportedTotalsWithoutSettling() {
        for (boolean include : List.of(true, false)) {
            for (boolean attached : List.of(true, false)) {
                for (int total : List.of(11, 13)) {
                    var chunks = new OpenAiStreamChunks("x", include, null, selection("lookup"));
                    chunks.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{}"))));
                    var finish = chunk("c1", choice(0, "function_call", delta()));
                    var usage = usage(5, 7).put("total_tokens", total);
                    if (attached) finish.set("usage", usage);
                    else finish.putNull("usage");
                    if (attached) {
                        assertThatThrownBy(() -> chunks.transform(finish))
                                .as("total " + total)
                                .isInstanceOf(OpenAiApi.Failure.class);
                    } else {
                        assertThat(chunks.transform(finish)).isNotNull();
                        var later = chunk("c1");
                        later.set("usage", usage);
                        assertThatThrownBy(() -> chunks.transform(later))
                                .as("total " + total)
                                .isInstanceOf(OpenAiApi.Failure.class);
                    }
                    assertThat(chunks.counts()).as("total " + total).isNull();
                }
            }
        }
    }

    @Test
    void streamingLegacyRejectsUsageOnUnfinishedFunctionCallWithoutSettling() {
        // #455: usage attached to a chunk whose function_call choice is not finished is premature.
        for (boolean include : List.of(true, false)) {
            var usage = usage(5, 7).put("total_tokens", 12);

            var rejected = new OpenAiStreamChunks("x", include, null, selection("lookup"));
            var unfinished = chunk("c1", choice(0, null, functionCallDelta("lookup", "{}")));
            unfinished.set("usage", usage);
            assertThatThrownBy(() -> rejected.transform(unfinished))
                    .as("include %s", include)
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(rejected.counts()).as("include %s", include).isNull();

            // Positive control: a null usage placeholder on an unfinished call is accepted.
            var chunks = new OpenAiStreamChunks("x", include, null, selection("lookup"));
            var placeholder = chunk("c1", choice(0, null, functionCallDelta("lookup", "{}")));
            placeholder.putNull("usage");
            assertThat(chunks.transform(placeholder)).isNotNull();
            assertThat(chunks.counts()).isNull();
            var finish = chunk("c1", choice(0, "function_call", delta()));
            finish.putNull("usage");
            assertThat(chunks.transform(finish)).isNotNull();
            var later = chunk("c1");
            later.set("usage", usage);
            var frame = chunks.transform(later);
            assertThat(frame != null && frame.hasNonNull("usage")).isEqualTo(include);
            assertThat(chunks.counts()).isNotNull();
            assertThat(chunks.counts().total()).isEqualTo(12);
        }
    }

    @Test
    void streamingLegacyKeepsTotalsProvenBySeparateReasoning() {
        for (boolean include : List.of(true, false)) {
            for (boolean attached : List.of(true, false)) {
                var chunks = new OpenAiStreamChunks("x", include, null, selection("lookup"));
                chunks.transform(chunk("c1", choice(0, null, functionCallDelta("lookup", "{}"))));
                var finish = chunk("c1", choice(0, "function_call", delta()));
                var usage = usage(5, 7).put("total_tokens", 15);
                usage.putObject("completion_tokens_details").put("reasoning_tokens", 3);
                if (attached) finish.set("usage", usage);
                else finish.putNull("usage");
                var frame = chunks.transform(finish);
                // A null usage placeholder never counts as a present usage, even when includeUsage is true.
                assertThat(frame != null && frame.hasNonNull("usage")).isEqualTo(include && attached);
                if (!attached) {
                    var usageOnly = chunks.transform(chunk("c1").set("usage", usage));
                    assertThat(usageOnly != null).isEqualTo(include);
                }
                var counts = chunks.counts();
                assertThat(counts).isNotNull();
                assertThat(counts.total()).isEqualTo(15);
                assertThat(counts.input()).isEqualTo(5);
                assertThat(counts.output()).isEqualTo(10);
            }
        }
    }

    @Test
    void rejectsIsolatedSurrogateEscapesInLegacyFunctionResultContent() {
        // #455: a lone outer JSON escape decodes to an unpaired surrogate; result content is text, never JSON.
        for (String invalid : List.of("\\uD800", "\\uDC00")) {
            String bad = LEGACY_REQUEST.replace("sunny", invalid);
            assertThatThrownBy(() -> OpenAiChatJson.request(bytes(bad)))
                    .as(invalid)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        for (var valid : List.of(
                Map.entry("\\uD83D\\uDE03", "\uD83D\uDE03"),
                Map.entry("晴れ 😀", "晴れ 😀"),
                Map.entry("", ""),
                Map.entry("\\\\uD800", "\\uD800"))) {
            var body = OpenAiChatJson.request(bytes(LEGACY_REQUEST.replace("sunny", valid.getKey())));
            assertThat(body.at("/messages/2/content").textValue())
                    .as(valid.getKey())
                    .isEqualTo(valid.getValue());
        }
    }

    @Test
    void usageEstimatorIncludesFunctionDeclarations() {
        var message = JSON.createObjectNode().put("role", "assistant").put("content", "hi");
        String small =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "functions":[{"name":"get_weather","parameters":{"type":"object"}}]}
                """;
        String large =
                """
                {"model":"m","messages":[{"role":"user","content":"hi"}],
                 "functions":[{"name":"get_weather","description":"%s","parameters":{"type":"object"}}]}
                """
                        .formatted("x".repeat(400));
        var smallEst = LlmUsageEstimator.chat(OpenAiChatJson.request(bytes(small)), "m", false);
        smallEst.observe(message);
        var largeEst = LlmUsageEstimator.chat(OpenAiChatJson.request(bytes(large)), "m", false);
        largeEst.observe(message);
        assertThat(largeEst.counts().input()).isGreaterThan(smallEst.counts().input());
    }
}
