package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiDecisionsTest {
    @Test
    void limitsSystemOneDispatchToRegisteredDecisionTargets() {
        for (String adapter : new String[] {"openai", "typesafe", "azure-openai", "openrouter"}) {
            assertThat(LlmRegistry.supports(adapter, LlmRegistry.Capability.DECISIONS))
                    .as(adapter)
                    .isTrue();
        }
        for (String adapter : new String[] {"google", "vertex", "bedrock", "azure-cohere", "anthropic"}) {
            assertThat(LlmRegistry.supports(adapter, LlmRegistry.Capability.DECISIONS))
                    .as(adapter)
                    .isFalse();
        }
        for (var capability : LlmRegistry.Capability.values()) {
            assertThat(LlmRegistry.supports("openrouter", capability))
                    .isEqualTo(capability == LlmRegistry.Capability.DECISIONS);
            assertThat(LlmRegistry.supports("typesafe", capability))
                    .isEqualTo(capability == LlmRegistry.Capability.DECISIONS
                            || capability == LlmRegistry.Capability.SEMANTIC_CLASSIFIER);
        }
    }

    private static final String SYSTEM =
            """
            {"model":"judge","state":"缺陷","questions":{
               "active":{"type":"noul","criteria":{"true":"ready","false":"waiting"}},
               "team":{"type":"choice","criteria":{"support":null,"eng":"Engineering"}},
               "severity":{"type":"score","criteria":["minor","major"]}}}
            """;
    private static final String ANSWERS =
            """
            [{"type":"predicate","name":"active","probability":0.99,"private":"provider-only"},
             {"type":"choice","name":"team","choice":"eng","confidence":0.9,"probabilities":[
               {"value":"eng","probability":0.8},{"value":"support","probability":0.2}]},
             {"type":"score","name":"severity","score":0.8,"confidence":0.98,"probabilities":[
               {"value":1,"label":"major","probability":0.8},{"value":0,"label":"minor","probability":0.2}]}]
            """;
    private static final String USAGE =
            """
            {"input_tokens":20,"output_tokens":5,"total_tokens":25,
             "input_tokens_details":{"cached_tokens":5,"cache_write_tokens":2},"output_tokens_details":{"reasoning_tokens":2}}
            """;

    @Test
    void translatesAllThreeKindsAndMapsAnswersByKeyIncludingReorderedDistributionEntries() {
        var spec = request(SYSTEM, true);
        var canonical = spec.body();
        assertThat(canonical.path("input").textValue()).isEqualTo("缺陷");
        var questions = canonical.path("questions");
        assertThat(questions.get(0).path("type").textValue()).isEqualTo("predicate");
        assertThat(questions.get(0).path("instructions").textValue())
                .contains("true when: ready", "false when: waiting");
        assertThat(questions.get(1).path("choices").get(0).has("description")).isFalse();
        assertThat(questions.get(1).path("choices").get(1).get("description").textValue())
                .isEqualTo("Engineering");
        assertThat(questions.get(2).path("levels").get(1).get("label").textValue())
                .isEqualTo("major");

        var value = result(spec, ANSWERS, USAGE);
        assertThat(value.counts()).isEqualTo(new LlmUsageStore.Counts(20, 5, 5L, 25, 2L));
        assertThat(value.body().get("model").textValue()).isEqualTo("judge");
        assertThat(value.body().get("usage").size()).isEqualTo(2);
        var answers = value.body().path("answers");
        assertThat(answers.get("active").get("noul").doubleValue()).isEqualTo(0.99);
        assertThat(answers.get("team").get("choice").textValue()).isEqualTo("eng");
        assertThat(answers.get("team").get("probabilities").get("eng").doubleValue())
                .isEqualTo(0.8);
        assertThat(answers.get("severity").get("legend").get("1").textValue()).isEqualTo("major");
        assertThat(answers.get("severity").get("probabilities").get("0").doubleValue())
                .isEqualTo(0.2);
        assertThat(value.body().toString()).doesNotContain("provider-only");
    }

    @Test
    void preservesDistinctBooleanAndStringChoicesAndOrderedUnnamedQuestions() {
        var spec = request(
                """
                {"model":"judge","input":[{"role":"user","content":[{"type":"input_text","text":"hello"}]}],
                 "questions":[{"type":"choice","choices":[{"value":true},{"value":"true"}],"instructions":"Choose"},
                  {"type":"predicate","instructions":"Ready?"}],"safety_identifier":"caller"}
                """,
                false);
        var value = result(
                        spec,
                        """
                [{"type":"choice","name":null,"choice":true,"confidence":1,"probabilities":[
                  {"value":"true","probability":0.2},{"value":true,"probability":0.8}]},
                 {"type":"refusal","name":null}]
                """,
                        USAGE)
                .body();
        assertThat(value.get("answers").get(0).get("choice").isBoolean()).isTrue();
        assertThat(value.get("answers").get(1).get("type").textValue()).isEqualTo("refusal");
        assertThat(value.get("usage")
                        .get("input_tokens_details")
                        .get("cache_write_tokens")
                        .longValue())
                .isEqualTo(2);
        assertThat(value.get("usage")
                        .get("output_tokens_details")
                        .get("reasoning_tokens")
                        .longValue())
                .isEqualTo(2);
    }

    @Test
    void onlyAnExplicitRefusalCanOmitASystemOneKey() {
        var spec = request(SYSTEM, true);
        String refusal = ANSWERS.replace(
                "\"predicate\",\"name\":\"active\",\"probability\":0.99", "\"refusal\",\"name\":\"active\"");
        var body = result(spec, refusal, USAGE).body();
        assertThat(body.get("answers").propertyNames()).containsExactlyInAnyOrder("team", "severity");
        for (var invalid : List.of(
                "[]",
                "[null,null,null]",
                "[true,7,3]",
                ANSWERS.replace("\"active\"", "\"severity\""),
                ANSWERS.replace("\"type\":\"predicate\"", "\"type\":\"score\""),
                ANSWERS.replace("\"name\":\"severity\"", "\"name\":null"))) rejectedAnswer(spec, invalid, USAGE);
    }

    @Test
    void rejectsInconsistentProbabilityDistributionsAndAnswerValues() {
        var spec = request(SYSTEM, true);
        for (var invalid : List.of(
                ANSWERS.replace("0.99", "1.000000000000000000000000000001"),
                ANSWERS.replace("0.99", "-0.000000000000001"),
                ANSWERS.replace("0.99", "1e9999"),
                ANSWERS.replace("0.99", "1e99999999999999999"),
                ANSWERS.replace("0.99", "\"0.99\""),
                ANSWERS.replace("\"choice\":\"eng\"", "\"choice\":\"support\""),
                ANSWERS.replace("\"value\":\"support\"", "\"value\":\"eng\""),
                ANSWERS.replace("\"score\":0.8", "\"score\":0.1"),
                ANSWERS.replace("\"label\":\"major\"", "\"label\":\"minor\""),
                ANSWERS.replace("\"value\":1", "\"value\":2"),
                ANSWERS.replace("\"confidence\":0.98", "\"confidence\":3"),
                ANSWERS.replace("\"probability\":0.2", "\"probability\":0.4"))) rejectedAnswer(spec, invalid, USAGE);
    }

    @Test
    void rejectsInvalidUsageAndProjectsOnlySupportedCounts() {
        var spec = request(SYSTEM, true);
        for (var invalid : List.of(
                "null",
                "{}",
                USAGE.replace("25", "26"),
                USAGE.replace("20", "20.1"),
                USAGE.replace("\"reasoning_tokens\":2", "\"reasoning_tokens\":6"),
                USAGE.replace("\"cache_write_tokens\":2", "\"cache_write_tokens\":16"),
                USAGE.replace("\"cached_tokens\":5", "\"cached_tokens\":-1"))) rejectedAnswer(spec, ANSWERS, invalid);
    }

    @Test
    void rejectsInvalidWireShapesAndUnsupportedQuestionInputsBeforeDispatch() {
        for (var invalid : List.of(
                SYSTEM.replace("\"state\":\"缺陷\"", "\"state\":{}"),
                SYSTEM.replace("\"state\":\"缺陷\"", "\"state\":1e99999999999999999"),
                SYSTEM.replace("\"noul\"", "\"box\""),
                SYSTEM.replace("\"eng\":\"Engineering\"", "\"eng\":7"),
                SYSTEM.replace("\"false\":\"waiting\"", "\"oops\":\"waiting\""),
                SYSTEM.replace("[\"minor\",\"major\"]", "[\"minor\"]"),
                SYSTEM + "{}",
                SYSTEM.replace("\"state\":", "\"state\":\"a\",\"state\":")))
            assertThatThrownBy(() -> request(invalid, true))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(400));
        for (var question : List.of(
                """
                {"type":"choice","instructions":"Choose","choices":[{"value":"x"},{"value":"x"}]}
                """,
                """
                {"type":"score","instructions":"Rate","levels":[{"label":"x"},{"label":3}]}
                """,
                """
                {"type":"predicate","instructions":"x","url":"http://other"}
                """)) {
            String raw = "{\"model\":\"judge\",\"input\":\"x\",\"questions\":[" + question + "]}";
            assertThatThrownBy(() -> request(raw, false)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsMoreThanFourHundredQuestionsAndOversizedRubrics() {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "alias").put("input", "x");
        var questions = body.putArray("questions");
        for (int i = 0; i < 400; i++)
            questions.addObject().put("type", "predicate").put("instructions", "Ready?");
        assertThat(request(body.toString(), false).body().get("questions").size())
                .isEqualTo(400);
        questions.add(questions.get(0));
        assertThatThrownBy(() -> request(body.toString(), false)).isInstanceOf(OpenAiApi.Failure.class);
        questions.removeAll();
        var levels = questions
                .addObject()
                .put("type", "score")
                .put("instructions", "Rate")
                .putArray("levels");
        for (int i = 0; i < 11; i++) levels.addObject().put("label", "level-" + i);
        assertThatThrownBy(() -> request(body.toString(), false)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsATopLevelErrorMixedIntoOtherwiseValidAnswers() {
        for (boolean systemOne : List.of(false, true)) {
            var canonical = request(SYSTEM, true);
            var spec = systemOne ? canonical : request(canonical.body().toString(), false);
            // An absent or null error leaves a valid answer document unchanged.
            var clean = result(spec, ANSWERS, USAGE);
            assertThat(clean.counts()).isEqualTo(new LlmUsageStore.Counts(20, 5, 5L, 25, 2L));
            var nullError = resultWithError(spec, ANSWERS, USAGE, "null");
            assertThat(nullError.counts()).isEqualTo(new LlmUsageStore.Counts(20, 5, 5L, 25, 2L));
            assertThat(nullError.body()).isEqualTo(clean.body());
            // A non-null error next to valid answers, usage and model is not a successful decision.
            assertThatThrownBy(() -> resultWithError(
                            spec,
                            ANSWERS,
                            USAGE,
                            "{\"code\":\"server_error\",\"message\":\"private-decision-detail\"}"))
                    .as("systemOne %s", systemOne)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.getMessage()).doesNotContain("private-decision-detail", "provider-only");
                    });
        }
    }

    private static OpenAiDecisions.Request request(String raw, boolean systemOne) {
        return OpenAiDecisions.request(raw.getBytes(StandardCharsets.UTF_8), systemOne);
    }

    private static OpenAiDecisions.Result result(OpenAiDecisions.Request request, String answers, String usage) {
        String json = "{\"model\":\"provider-native\",\"answers\":" + answers + ",\"usage\":" + usage + "}";
        return OpenAiDecisions.response(json.getBytes(StandardCharsets.UTF_8), "judge", request);
    }

    /** The same wire document with a top-level {@code error} member appended verbatim. */
    private static OpenAiDecisions.Result resultWithError(
            OpenAiDecisions.Request request, String answers, String usage, String error) {
        String json = "{\"model\":\"provider-native\",\"answers\":" + answers + ",\"usage\":" + usage + ",\"error\":"
                + error + "}";
        return OpenAiDecisions.response(json.getBytes(StandardCharsets.UTF_8), "judge", request);
    }

    private static void rejectedAnswer(OpenAiDecisions.Request spec, String answers, String usage) {
        assertThatThrownBy(() -> result(spec, answers, usage))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(502));
    }
}
