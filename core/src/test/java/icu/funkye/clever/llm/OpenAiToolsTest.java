package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiToolsTest {
    private static final String TOOL =
            """
            {"type":"function","function":{"name":"lookup","parameters":{"type":"object"},"strict":true}}
            """;
    private static final String CALL =
            """
            {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}
            """;
    private static final String START =
            """
            {"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{"}}
            """;
    private static final String TAIL = """
            {"index":0,"function":{"arguments":"}"}}
            """;
    private static final OpenAiTools.Selection ONE = new OpenAiTools.Selection(Set.of("lookup"), 1);

    @Test
    void validatesToolDefinitionsAndHistoryIndependently() {
        var json = request(
                TOOL,
                """
                "tool_choice":{"type":"function","function":{"name":"lookup"}},"parallel_tool_calls":false
                """);
        assertThat(OpenAiTools.selection(OpenAiChatJson.request(bytes(json)))).isEqualTo(ONE);
        for (String invalid : List.of(
                request(TOOL + "," + TOOL, "\"tool_choice\":\"auto\""),
                request(TOOL.replace("\"type\":\"function\"", "\"type\":{}"), "\"tool_choice\":\"auto\""),
                request(TOOL.replace("lookup", "look.up"), "\"tool_choice\":\"auto\""),
                request(TOOL.replace("true", "2"), "\"tool_choice\":\"auto\""),
                request(TOOL, "\"parallel_tool_calls\":null"),
                request(TOOL, "\"tool_choice\":{\"type\":\"function\",\"function\":{\"name\":\"other\"}}"),
                json.replace("\"tool_call_id\":\"call_1\"", "\"tool_call_id\":10"),
                json.replace("\"arguments\":\"{}\"", "\"arguments\":{}"),
                json.replace("\"role\":\"assistant\"", "\"role\":false"),
                json.replace("\"role\":\"assistant\"", "\"role\":\"user\""))) {
            assertThatThrownBy(() -> OpenAiChatJson.request(bytes(invalid))).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void validatesBufferedToolCallsAgainstTheCurrentSelection() {
        String reply =
                """
                {"object":"chat.completion","model":"vendor","created":1,"id":"c",
                 "choices":[{"index":0,"message":{"role":"assistant","tool_calls":[%s]},"finish_reason":"tool_calls"}]}
                """
                        .formatted(CALL);
        var output = OpenAiChatJson.response(bytes(reply), "public", ONE);
        assertThat(output.path("model").textValue()).isEqualTo("public");
        assertThat(output.at("/choices/0/message/content").isNull()).isTrue();
        assertThat(output.at("/choices/0/message/tool_calls/0/function/arguments")
                        .textValue())
                .isEqualTo("{}");
        assertThatThrownBy(() -> OpenAiChatJson.response(bytes(reply), "public", OpenAiTools.Selection.NONE))
                .isInstanceOf(OpenAiApi.Failure.class);
        for (String invalid : List.of(
                reply.replace("lookup", "other"),
                reply.replace("\"finish_reason\":\"tool_calls\"", "\"finish_reason\":\"stop\""),
                reply.replace(CALL, CALL + "," + CALL))) {
            assertThatThrownBy(() -> OpenAiChatJson.response(bytes(invalid), "public", ONE))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void relaysBoundedStreamFragmentsAndRejectsMalformedSequences() {
        var chunks = new OpenAiStreamChunks("public", false, null, ONE);
        assertThat(new String(chunks.project(chunk(START, "null")), StandardCharsets.UTF_8))
                .contains("call_1", "lookup", "public")
                .doesNotContain("vendor");
        assertThat(new String(chunks.project(chunk(TAIL, "null")), StandardCharsets.UTF_8))
                .contains("\"arguments\":\"}\"")
                .doesNotContain("call_1");
        assertThat(new String(chunks.project(chunk("", "\"tool_calls\"")), StandardCharsets.UTF_8))
                .contains("\"finish_reason\":\"tool_calls\"");
        assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);

        for (String invalid : List.of(
                TAIL,
                START.replace("\"index\":0", "\"index\":128"),
                START.replace("\"name\":\"lookup\"", "\"name\":\"other\""),
                START + "," + START,
                START.replace("\"arguments\":\"{\"", "\"arguments\":{}"))) {
            var stream = new OpenAiStreamChunks("public", false, null, ONE);
            assertThatThrownBy(() -> stream.project(chunk(invalid, "null"))).isInstanceOf(OpenAiApi.Failure.class);
        }
        var incomplete = new OpenAiStreamChunks("public", false, null, ONE);
        incomplete.project(chunk(START.replace(",\"arguments\":\"{\"", ""), "null"));
        assertThatThrownBy(() -> incomplete.project(chunk("", "\"tool_calls\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void acceptsOnlyCompleteDistinctIndexlessCallsWithinTheSelectedChoice() {
        var allowed = new OpenAiTools.Selection(Set.of("lookup"), 2).withCompleteDeltas();
        String second = CALL.replace("call_1", "call_2");
        String calls = CALL + "," + second;
        var stream = new OpenAiStreamChunks("public", false, null, allowed);
        var result = stream.transform(OpenAiChatJson.object(chunk(calls, "\"stop\"")));
        var choice = result.at("/choices/0");
        assertThat(choice.at("/delta/tool_calls/0/index").asInt(-1)).isZero();
        assertThat(choice.at("/delta/tool_calls/1/index").asInt(-1)).isOne();
        assertThat(choice.path("finish_reason").stringValue(null)).isEqualTo("tool_calls");
        assertThat(stream.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
        for (String invalid : List.of(
                CALL.replace("{}", "{"),
                CALL.replace("{}", "[]"),
                CALL.replace("{}", "null"),
                CALL.replace("{}", "{}{}"),
                CALL.replace("{}", "{\\\"a\\\":1,\\\"a\\\":2}"),
                CALL.replace("{}", " ".repeat(65535) + "{}"),
                CALL.replace("{}", "{\\\"a\\\":\\\"\\\\uD800\\\"}"),
                CALL.replace("\"{}\"", "null"),
                CALL.replace(",\"arguments\":\"{}\"", ""),
                CALL.replace("\"id\":\"call_1\",", ""),
                CALL.replace("call_1", "\\uD800"),
                CALL.replace("\"type\":\"function\",", ""),
                CALL.replace("lookup", "wrong"),
                CALL.replace("\"id\":", "\"index\":null,\"id\":"),
                CALL + "," + CALL,
                START + "," + second,
                second + "," + START)) {
            var candidate = new OpenAiStreamChunks("public", false, null, allowed);
            assertThatThrownBy(() -> candidate.project(chunk(invalid, "\"tool_calls\"")))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        for (var limited : List.of(
                ONE,
                new OpenAiTools.Selection(Set.of("lookup"), 2),
                new OpenAiTools.Selection(Set.of(), 0).withCompleteDeltas(),
                new OpenAiTools.Selection(Set.of("lookup"), 1, true).withCompleteDeltas())) {
            var candidate = new OpenAiStreamChunks("public", false, null, limited);
            assertThatThrownBy(() -> candidate.project(chunk(CALL, "\"stop\""))).isInstanceOf(OpenAiApi.Failure.class);
        }
        for (var pair :
                List.of(List.of(START, second), List.of(CALL, TAIL), List.of(CALL, START), List.of(CALL, CALL))) {
            var candidate = new OpenAiStreamChunks("public", false, null, allowed);
            candidate.project(chunk(pair.getFirst(), "null"));
            assertThatThrownBy(() -> candidate.project(chunk(pair.getLast(), "\"tool_calls\"")))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        var limited = new OpenAiStreamChunks("public", false, null, ONE.withCompleteDeltas());
        limited.project(chunk(CALL, "null"));
        assertThatThrownBy(() -> limited.project(chunk(second, "\"tool_calls\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
        var indexed = new OpenAiStreamChunks("public", false, null, allowed);
        indexed.project(chunk(START, "null"));
        assertThatThrownBy(() -> indexed.project(chunk(TAIL, "\"stop\""))).isInstanceOf(OpenAiApi.Failure.class);

        var boundary = new OpenAiStreamChunks("public", false, null, allowed);
        var exact = CALL.replace("{}", " ".repeat(65534) + "{}");
        var last = boundary.transform(OpenAiChatJson.object(chunk(exact, "\"length\"")));
        assertThat(last.at("/choices/0/finish_reason").stringValue(null)).isEqualTo("length");
        assertThat(last.at("/choices/0/delta/tool_calls/0/function/arguments")
                        .stringValue()
                        .length())
                .isEqualTo(65536);
    }

    private static String request(String definitions, String options) {
        return """
                {"model":"public","tools":[%s],%s,
                 "messages":[{"role":"user","content":"help"},{"role":"assistant","content":null,"tool_calls":[%s]},
                             {"role":"tool","tool_call_id":"call_1","content":"名古屋"}]}
                """
                .formatted(definitions, options, CALL);
    }

    private static byte[] chunk(String calls, String finish) {
        String delta = calls.isEmpty() ? "{}" : "{\"tool_calls\":[" + calls + "]}";
        return bytes(
                """
                {"object":"chat.completion.chunk","model":"vendor","created":1,"id":"c",
                 "choices":[{"index":0,"delta":%s,"finish_reason":%s}]}
                """
                        .formatted(delta, finish));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
