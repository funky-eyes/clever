package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesToolChoiceTest {
    static final String CATALOG =
            """
           [{"type":"function","name":"get_weather"},
            {"type":"custom","name":"apply_patch"},
            {"type":"namespace","name":"docs","tools":[
              {"type":"function","name":"read"},{"type":"custom","name":"edit"}]}]
            """;
    private static final String WEATHER = """
            {"type":"function","name":"get_weather"}
            """;
    static final String CHOICE =
            """
            {"type":"allowed_tools","mode":"required","tools":[%s]}
            """.formatted(WEATHER);
    static final String REPLAY =
            """
            [{"role":"user","content":"Find 北京."},
             {"type":"function_call","call_id":"call_find","name":"find","arguments":"{}"},
             {"type":"function_call_output","call_id":"call_find","output":%s}]
            """;
    static final String RESULT =
            """
            {"city":"北京","days":[true,1,null,{"ratio":1.234567890123456789}],"exponent":2.54e-23}
            """;

    static String request(String declarations, String choice, String input) {
        return """
            {"model":"bridge","store":false,"tools":%s,"tool_choice":%s,"parallel_tool_calls":false,"input":%s}
            """
                .formatted(declarations, choice, input);
    }

    private static OpenAiResponses.Request parse(String value) {
        return OpenAiResponses.request(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void restrictsBothChatDeclarationsAndAcceptableOutputToAnExactActiveSubset() {
        var original = request(CATALOG, CHOICE, REPLAY.formatted(RESULT));
        var spec = parse(original);
        var chat = OpenAiResponsesChatBridge.request(spec);
        assertThat(spec.bridgeTools().canUseNative()).isFalse();
        assertThat(spec.tools().names()).containsExactly("get_weather");
        assertThat(spec.tools().required()).isTrue();
        assertThat(spec.tools().limit()).isOne();
        assertThat(chat.path("tools").size()).isOne();
        assertThat(chat.at("/tools/0/function/name").textValue()).isEqualTo("get_weather");
        assertThat(chat.path("tool_choice").textValue()).isEqualTo("required");
        assertThat(chat.path("parallel_tool_calls").booleanValue()).isFalse();
        assertThat(chat.at("/messages/2/tool_call_id").textValue()).isEqualTo("call_find");
        assertThat(chat.at("/messages/2/role").textValue()).isEqualTo("tool");
        var result = chat.at("/messages/2/content");
        assertThat(result.isTextual()).isTrue();
        assertThat(OpenAiChatJson.requestObject(result.textValue().getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(OpenAiChatJson.requestObject(RESULT.getBytes(StandardCharsets.UTF_8)));
        var response = OpenAiChatJson.JSON.createObjectNode();
        spec.bridgeTools().response(response);
        var incoming = OpenAiChatJson.requestObject(original.getBytes(StandardCharsets.UTF_8));
        assertThat(response.get("tools")).isEqualTo(incoming.get("tools"));
        assertThat(response.get("tool_choice")).isEqualTo(incoming.get("tool_choice"));
    }

    @Test
    void preservesDeclarationOrderAndNamespaceIdentityOnAuto() {
        var list =
                """
                {"type":"function","namespace":"docs","name":"read"},
                {"type":"custom","name":"apply_patch"}
                """;
        var spec = parse(request(CATALOG, CHOICE.replace(WEATHER, list).replace("required", "auto"), "\"find\""));
        assertThat(spec.tools().required()).isFalse();
        assertThat(spec.tools().names()).containsExactlyInAnyOrder("docs__read", "apply_patch");
        var chat = OpenAiResponsesChatBridge.request(spec);
        assertThat(chat.path("tools").size()).isEqualTo(2);
        assertThat(chat.at("/tools/0/function/name").textValue()).isEqualTo("apply_patch");
        assertThat(chat.at("/tools/1/function/name").textValue()).isEqualTo("docs__read");
        assertThat(chat.path("tool_choice").textValue()).isEqualTo("auto");
    }

    @Test
    void keepsExistingNumericRepresentationAndRejectsMalformedUtf8BeforeObjectReplay() {
        String ordinary =
                """
                {"model":"bridge","temperature":1.0,"top_p":8.125e-4,
                 "tools":[{"type":"function","name":"find","parameters":{"type":"number","minimum":0.1234567890123456789}}],
                 "input":"ok"}
                """;
        var plain = parse(ordinary);
        var expected = OpenAiChatJson.object(ordinary.getBytes(StandardCharsets.UTF_8));
        for (String key : List.of("temperature", "top_p", "tools")) {
            assertThat(plain.body().get(key).toString())
                    .isEqualTo(expected.get(key).toString());
        }
        String replay = ordinary.replace("\"input\":\"ok\"", "\"input\":" + REPLAY.formatted(RESULT));
        var spec = parse(replay);
        var chat = OpenAiResponsesChatBridge.request(spec);
        assertThat(chat.path("temperature").asDouble()).isEqualTo(1.0d);
        assertThat(chat.path("top_p").asDouble()).isEqualTo(8.125e-4d);
        byte[] damaged = replay.getBytes(StandardCharsets.UTF_8);
        damaged[replay.indexOf("北京")] = (byte) 0xFF;
        assertThatThrownBy(() -> OpenAiResponses.request(damaged)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void replaysParallelResultsInTheCallersOrderAndDropsOnlyValidatedClientHints() {
        var input =
                """
            [{"role":"user","content":"Cities"},
             {"type":"function_call","call_id":"a","name":"lookup","arguments":"{}"},
             {"type":"function_call","call_id":"b","name":"lookup","arguments":"{}"},
             {"type":"function_call_output","call_id":"b","output":{"city":"東京"}},
             {"type":"function_call_output","call_id":"a","output":{"score":1.000000000000000000000012}}]
            """;
        var request =
                """
            {"model":"bridge","max_output_tokens":64,
             "client_metadata":{"trace":"local-only"},"prompt_cache_key":"private",
             "include":["reasoning.encrypted_content"],"reasoning":{"effort":"none","summary":"auto"},
             "input":%s}
            """
                        .formatted(input);
        var chat = OpenAiResponsesChatBridge.request(parse(request));
        assertThat(chat.path("max_completion_tokens").intValue()).isEqualTo(64);
        assertThat(chat.toString())
                .doesNotContain("max_output_tokens", "local-only", "private", "reasoning", "include");
        assertThat(chat.at("/messages/2/tool_call_id").textValue()).isEqualTo("b");
        assertThat(chat.at("/messages/2/content").textValue()).isEqualTo("{\"city\":\"東京\"}");
        assertThat(chat.at("/messages/3/tool_call_id").textValue()).isEqualTo("a");
        assertThat(chat.at("/messages/3/content").textValue()).isEqualTo("{\"score\":1.000000000000000000000012}");
        assertInvalid(request.replace("\"max_output_tokens\":64", "\"max_output_tokens\":15"));
        assertInvalid(request.replace("\"summary\":\"auto\"", "\"summary\":\"unsupported\""));
        assertInvalid(request.replace("\"client_metadata\"", "\"unknown_field\""));
        assertInvalid(request.replace("\"client_metadata\"", "\"metadata\""));
        var history =
                request.replace("[{\"role\"", "[{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[]},{\"role\"");
        var nativeOnly = parse(history);
        assertThatThrownBy(() -> OpenAiResponsesChatBridge.request(nativeOnly)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void acceptsOnlyPairedTextOrCompleteObjectHistoryOnTheStatelessBridge() {
        String ordinary = """
                {"model":"bridge","input":%s}
                """;
        var object = parse(ordinary.formatted(REPLAY.formatted("{}")));
        assertThat(OpenAiResponsesChatBridge.request(object)
                        .at("/messages/2/content")
                        .textValue())
                .isEqualTo("{}");
        assertThat(object.bridgeTools().canUseNative()).isFalse();

        String extra =
                """
                {"type":"additional_tools","role":"developer","tools":[{"type":"function","name":"find"}]},
                """;
        String replayWithAdditional = REPLAY.replace("[{", "[" + extra + "{");
        var plain = parse(ordinary.formatted(replayWithAdditional.formatted("\"plain\"")));
        assertThat(plain.bridgeTools().canUseNative()).isTrue();
        var structured = parse(ordinary.formatted(replayWithAdditional.formatted(RESULT)));
        assertThat(structured.bridgeTools().canUseNative()).isFalse();
        assertThatThrownBy(() -> structured.bridgeTools().nativeRequest(structured))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(parse(ordinary.formatted(REPLAY.formatted("\"plain\""))).bridgeTools())
                .isNull();

        for (String output : List.of(
                "null",
                "true",
                "[]",
                "42",
                "{\"bad\":[{\"\\uD800\":1}]}",
                "{\"bad\":[\"\\uDFFF\"]}",
                "{\"bad\":1,\"bad\":2}",
                "{} ,\"execution\":\"client\"",
                "{} ,\"extra\":true")) {
            assertInvalid(ordinary.formatted(REPLAY.formatted(output)));
            assertInvalid(request(CATALOG, CHOICE, REPLAY.formatted(output)));
        }
        for (String replay : List.of(
                REPLAY.replace("\"call_find\",\"output\"", "\"call_bad\",\"output\""),
                REPLAY.replace("function_call_output", "custom_tool_call_output"),
                REPLAY.replace("\"name\":\"find\"", "\"name\":\"find\",\"unexpected\":1"),
                REPLAY.replace(
                        "}]", "},{\"type\":\"function_call_output\",\"call_id\":\"call_find\",\"output\":\"x\"}]"))) {
            assertInvalid(ordinary.formatted(replay.formatted("{}")));
        }
        assertInvalid(ordinary.formatted(REPLAY.formatted("{}"))
                .replace("\"model\":", "\"previous_response_id\":\"prev\",\"model\":"));
        assertInvalid(ordinary.formatted(REPLAY.formatted("{}")).replace("\"model\":", "\"store\":true,\"model\":"));
    }

    @Test
    void activatesOnlyPermittedSearchMatchesAndKeepsTheFirstLoadedDefinition() {
        String declarations =
                """
                [{"type":"tool_search","execution":"client"},
                 {"type":"function","name":"get_weather","defer_loading":true},
                 {"type":"function","name":"other"}]
                """;
        String history =
                """
                [{"role":"user","content":"Find weather."},
                 {"type":"tool_search_call","call_id":"lookup","execution":"client","arguments":{"query":"weather"}},
                 {"type":"tool_search_output","call_id":"lookup","execution":"client","tools":[
                    {"type":"function","name":"get_weather","description":"active"},
                    {"type":"function","name":"get_weather","description":"duplicate"},
                    {"type":"function","name":"unselected"}]}]
                """;
        var spec = parse(request(declarations, CHOICE, history));
        var sent = OpenAiResponsesChatBridge.request(spec);
        assertThat(spec.tools().names()).containsExactly("get_weather");
        assertThat(sent.at("/tools/0/function/description").textValue()).isEqualTo("active");
        assertThat(sent.at("/messages/2/content").textValue())
                .contains("get_weather")
                .doesNotContain("unselected");
        var noMatches = parse(request(declarations, CHOICE.replace("get_weather", "other"), history));
        assertThat(OpenAiResponsesChatBridge.request(noMatches)
                        .at("/messages/2/content")
                        .textValue())
                .isEqualTo("No tools matched the search.");
        assertInvalid(request(declarations, CHOICE, history.replace("get_weather", "unknown")));
        assertInvalid(request(declarations, CHOICE, history.replace("tool_search_call", "tool_search_output")));
        assertInvalid(
                request(declarations, CHOICE, history.replace("\"execution\":\"client\"", "\"execution\":\"server\"")));
        assertInvalid(request(
                declarations,
                CHOICE,
                history.replace(
                        "\"call_id\":\"lookup\",\"execution\":\"client\",\"tools\"",
                        "\"call_id\":\"unknown\",\"execution\":\"client\",\"tools\"")));
    }

    @Test
    void rejectsInvalidModesUnknownSelectorsAndInactiveTools() {
        for (String choice : List.of(
                CHOICE.replace("\"required\"", "\"none\""),
                CHOICE.replace("\"required\"", "true"),
                CHOICE.replace("\"mode\":\"required\",", ""),
                CHOICE.replace(",\"tools\"", " ,\"unexpected\":true,\"tools\""),
                CHOICE.replace("[" + WEATHER + "]", "{}"),
                CHOICE.replace(WEATHER, ""),
                CHOICE.replace(WEATHER, "null"),
                CHOICE.replace(WEATHER, WEATHER + "," + WEATHER),
                CHOICE.replace("get_weather", "hidden"),
                CHOICE.replace("function", "custom"),
                CHOICE.replace("function", "tool"),
                CHOICE.replace("function", "file_search"),
                CHOICE.replace("get_weather", "docs__read"),
                CHOICE.replace("get_weather", "docs__edit").replace("function", "custom"),
                CHOICE.replace("\"get_weather\"", "\"weather\",\"namespace\":\"get\""),
                CHOICE.replace("\"get_weather\"", "\"get_weather\",\"namespace\":null"),
                CHOICE.replace("\"get_weather\"", "\"get_weather\",\"namespace\":5"),
                CHOICE.replace("\"get_weather\"", "\"get_weather\",\"unexpected\":true"),
                CHOICE.replace("\"get_weather\"", "null"),
                CHOICE.replace(WEATHER, String.join(",", java.util.Collections.nCopies(129, WEATHER))))) {
            assertInvalid(request(CATALOG, choice, "\"find\""));
        }
        assertInvalid(request("[]", CHOICE, "\"find\""));
        assertInvalid(request(
                """
                [{"type":"tool_search","execution":"client"},
                 {"type":"function","name":"get_weather","defer_loading":true}]
                """,
                CHOICE,
                "\"find\""));
        assertInvalid(request(
                """
                [{"type":"tool_search","execution":"client"}]
                """,
                CHOICE.replace("get_weather", "tool_search"),
                "\"find\""));
    }

    @Test
    void supportsExactlyOneHundredAndTwentyEightActiveTools() {
        var names = IntStream.range(0, 128)
                .mapToObj(i -> WEATHER.replace("get_weather", "lookup_" + i))
                .collect(Collectors.joining(","));
        var body = request("[" + names + "]", CHOICE.replace(WEATHER, names), "\"find\"");
        assertThat(parse(body).tools().names()).hasSize(128);
    }

    private static void assertInvalid(String body) {
        assertThatThrownBy(() -> parse(body)).as(body).isInstanceOf(OpenAiApi.Failure.class);
    }
}
