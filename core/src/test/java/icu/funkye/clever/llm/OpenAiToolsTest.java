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
