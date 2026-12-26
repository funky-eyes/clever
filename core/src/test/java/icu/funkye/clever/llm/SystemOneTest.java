package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SystemOneTest {
    private static final String QUESTIONS =
            """
            {"model":"judge","input":[{"role":"developer","content":"first"},
              {"role":"user","content":[{"type":"input_text","text":"second"},{"type":"input_text","text":"third"}]}],
              "questions":[{"type":"choice","name":"duplicate","instructions":"Pick","choices":[
                  {"value":true,"description":"yes"},{"value":"other"}]},
                {"type":"score","name":"duplicate","instructions":"Rate","levels":[
                  {"label":"bad","description":"discard"},{"label":"good"}]},
                {"type":"predicate","name":"eligible","instructions":"Eligible?"}]}
            """;
    private static final String ANSWERS =
            """
            {"model":"hidden","answers":{
              "2":{"type":"noul","noul":0.9},
              "1":{"type":"score","confidence":0.6,"score":0.75,
                   "legend":{"0":"bad: discard","1":"good"},"probabilities":{"1":0.75,"0":0.25}},
              "0":{"type":"choice","choice":"true","confidence":0.8,"probabilities":{"other":0.2,"true":0.8}}},
             "usage":{"input_tokens":5,"output_tokens":2}}
            """;

    @Test
    void restoresPositionsAndBooleanValuesWithoutTrustingTheProviderOrder() {
        for (String source : List.of(QUESTIONS, QUESTIONS.replace("\"name\":\"duplicate\",", ""))) {
            var request = OpenAiDecisions.request(bytes(source), false);
            var wire = SystemOne.request(request, "deployment");
            assertThat(wire.path("model").asText()).isEqualTo("deployment");
            assertThat(wire.path("state").asText()).isEqualTo("first\n\nsecond\n\nthird");
            assertThat(wire.path("questions").propertyNames()).containsExactly("0", "1", "2");
            assertThat(wire.at("/questions/0/criteria/true").asText()).isEqualTo("yes");
            assertThat(wire.at("/questions/0/criteria/other").isNull()).isTrue();
            assertThat(wire.at("/questions/1/criteria/0").asText()).isEqualTo("bad: discard");
            var result = SystemOne.response(bytes(ANSWERS), "judge", request);
            assertThat(result.counts()).isEqualTo(new LlmUsageStore.Counts(5, 2, null, 7));
            var projected = result.body();
            assertThat(projected.at("/answers/0/choice").isBoolean()).isTrue();
            assertThat(projected.at("/answers/0/choice").booleanValue()).isTrue();
            assertThat(projected.at("/answers/0/probabilities/0/value").isBoolean())
                    .isTrue();
            assertThat(projected.at("/answers/1/probabilities/0/label").asText())
                    .isEqualTo("bad");
            assertThat(projected.at("/answers/2/name").asText()).isEqualTo("eligible");
            if (source.equals(QUESTIONS))
                assertThat(projected.at("/answers/0/name").asText()).isEqualTo("duplicate");
            else assertThat(projected.at("/answers/0/name").isNull()).isTrue();
        }
    }

    @Test
    void appliesTheDecisionsValidationAndExplicitRefusalContract() {
        var request = OpenAiDecisions.request(bytes(QUESTIONS), false);
        var explicit = ANSWERS.replace("\"type\":\"noul\",\"noul\":0.9", "\"type\":\"refusal\"")
                .replace("\"output_tokens\":2", "\"output_tokens\":2,\"total_tokens\":7");
        assertThat(SystemOne.response(bytes(explicit), "judge", request)
                        .body()
                        .at("/answers/2/type")
                        .asText())
                .isEqualTo("refusal");
        for (String invalid : List.of(
                "broken",
                "{}",
                "{\"answers\":[]}",
                ANSWERS + "{}",
                ANSWERS.replace("\"2\":", "\"3\":"),
                ANSWERS.replace("\"2\":", "\"3\":{},\"2\":"),
                ANSWERS.replace("\"type\":\"choice\"", "\"type\":\"noul\""),
                ANSWERS.replace("\"type\":\"choice\"", "\"type\":\"score\""),
                ANSWERS.replace("\"choice\":\"true\"", "\"choice\":true"),
                ANSWERS.replace("\"choice\":\"true\"", "\"choice\":\"secret\""),
                ANSWERS.replace("\"other\":0.2,", ""),
                ANSWERS.replace("\"probabilities\":{\"other\":0.2,\"true\":0.8}", "\"probabilities\":[]"),
                ANSWERS.replace("\"bad: discard\"", "\"secret\""),
                ANSWERS.replace("\"legend\"", "\"missing\""),
                ANSWERS.replace(",\"1\":\"good\"", ""),
                ANSWERS.replace("0.9", "2"),
                ANSWERS.replace("\"noul\":0.9", "\"noul\":null"),
                ANSWERS.replace("\"output_tokens\":2", "\"output_tokens\":2,\"total_tokens\":8"),
                ANSWERS.replace("\"output_tokens\":2", "\"output_tokens\":null"),
                ANSWERS.replace("\"input_tokens\":5", "\"input_tokens\":9223372036854775807"),
                ANSWERS.replace("\"input_tokens\":5", "\"input_tokens\":-1"),
                ANSWERS.replace("\"answers\"", "\"error\":false,\"answers\""))) {
            assertThatThrownBy(() -> SystemOne.response(bytes(invalid), "judge", request))
                    .as(invalid)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(502));
        }
        for (String invalid : List.of(
                QUESTIONS.replace("\"other\"", "\"true\""),
                QUESTIONS.replace("\"input\"", "\"safety_identifier\":\"secret\",\"input\""))) {
            var incompatible = OpenAiDecisions.request(bytes(invalid), false);
            assertThatThrownBy(() -> SystemOne.request(incompatible, "deployment"))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(400));
        }
    }

    @Test
    void pinsTheOpenRouterOriginAndPreservesTheExistingTypeSafeAndAzureBoundaries() {
        for (String base : List.of(
                "https://openrouter.ai/api/v1", "https://openrouter.ai:443/api/v1/", "http://127.0.0.1:4000/api/v1"))
            assertThat(SystemOne.endpoint("openrouter", URI.create(base)).getRawPath())
                    .isEqualTo("/api/v1/systemone");
        for (String base : List.of(
                "http://openrouter.ai/api/v1",
                "https://openrouter.ai.example/api/v1",
                "https://example@openrouter.ai/api/v1",
                "https://openrouter.ai:444/api/v1",
                "https://openrouter.ai/api/v1?foo",
                "https://openrouter.ai/api/v1#foo",
                "https://openrouter.ai/api/%761",
                "http://127.0.0.1/api/v1",
                "http://127.0.0.1:65536/api/v1",
                "file:///api/v1"))
            assertThatThrownBy(() -> SystemOne.endpoint("openrouter", URI.create(base)))
                    .as(base)
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SystemOne.endpoint("custom", URI.create("https://example.com")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SystemOne.endpoint("typesafe", URI.create("https://api.typesafe.ai.example")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(SystemOne.endpoint("typesafe", URI.create("https://api.typesafe.ai/v1/systemone")))
                .isEqualTo(URI.create("https://api.typesafe.ai/v1/systemone"));
        assertThat(SystemOne.endpoint("azure-openai", URI.create("https://example.test/?api-version=v1")))
                .isEqualTo(URI.create("https://example.test/providers/microsoft/v1/systemone"));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
