package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmEffortMappingTest {
    @Test
    void keepsTheLocalNoneHintWithoutAMappingAndMapsItOnlyWhenConfigured() {
        var input = OpenAiResponses.request(
                """
                {"model":"test","input":"Hello","reasoning":{"effort":"none"}}
                """
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(input.body().has("reasoning")).isFalse();
        assertThat(LlmEffortMapping.DEFAULT.responses(input)).isSameAs(input);
        var mapping = new LlmEffortMapping(Map.of("none", "low"));
        assertThat(mapping.responses(input).body().at("/reasoning/effort").textValue())
                .isEqualTo("low");
        assertThat(mapping.allowsResponsesBridge("openai", input)).isTrue();
        assertThat(mapping.allowsResponsesBridge("anthropic", input)).isFalse();
    }

    @Test
    void rewritesEachCarrierOnceAndPreservesTheSourceRequest() {
        var mapping = new LlmEffortMapping(Map.of("medium", "high", "high", "max"));
        var source = JSON.createObjectNode().put("reasoning_effort", "medium");
        assertThat(mapping.chat(source).path("reasoning_effort").textValue()).isEqualTo("high");
        assertThat(source.path("reasoning_effort").textValue()).isEqualTo("medium");
        var absent = JSON.createObjectNode();
        assertThat(mapping.chat(absent)).isSameAs(absent);
        var body = JSON.createObjectNode();
        body.putObject("output_config").put("effort", "high");
        var message = new AnthropicMessages.Request(body, false, Set.of(), AnthropicRequestOptions.STABLE);
        assertThat(mapping.messages(message, "claude-sonnet-4-6")
                        .body()
                        .at("/output_config/effort")
                        .textValue())
                .isEqualTo("max");
        assertThat(message.body().at("/output_config/effort").textValue()).isEqualTo("high");
        body.putObject("thinking").put("type", "disabled");
        assertThat(mapping.messages(message, "claude-sonnet-4-6")).isSameAs(message);
        assertThatThrownBy(() -> LlmEffortMapping.read(JSON.readTree("{\"medium\":\" * \"}"), mapping))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesPresentWildcardAndUnsetDefaultSeparatelyAndPreservesRemovalInStorage() {
        var mapping = LlmEffortMapping.read(
                JSON.readTree("{\"\":\"medium\",\"*\":null,\"medium\":\"high\"}"), LlmEffortMapping.DEFAULT);
        var policy = new LlmEffortMapping.Policy(mapping, Map.of("alternate", mapping));
        assertThat(LlmEffortMapping.Policy.fromStorage(policy.toStorage())).isEqualTo(policy);
        var chat = JSON.createObjectNode();
        assertThat(mapping.chat(chat).path("reasoning_effort").textValue()).isEqualTo("medium");
        chat.put("reasoning_effort", "medium");
        assertThat(mapping.chat(chat).path("reasoning_effort").textValue()).isEqualTo("high");
        chat.put("reasoning_effort", "high");
        assertThat(mapping.chat(chat).has("reasoning_effort")).isFalse();
        assertThat(chat.path("reasoning_effort").textValue()).isEqualTo("high");
        assertThat(LlmEffortMapping.read(JSON.readTree("{\"*\":\"low\"}"), mapping)
                        .chat(JSON.createObjectNode())
                        .isEmpty())
                .isTrue();
        assertThatThrownBy(() -> LlmEffortMapping.read(JSON.readTree("{\"\":null}"), mapping))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void appliesUnsetDefaultsAndRemovalsOnNativeBodies() {
        var mapping = LlmEffortMapping.read(JSON.readTree("{\"\":\"high\",\"*\":null}"), LlmEffortMapping.DEFAULT);
        for (String option : Set.of("{}", "{\"effort\":null}", "{\"effort\":\"\"}", "null")) {
            var input =
                    OpenAiResponses.request(("{\"model\":\"test\",\"input\":\"Hello\",\"reasoning\":" + option + "}")
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(mapping.responses(input).body().at("/reasoning/effort").textValue())
                    .isEqualTo("high");
        }
        var input =
                OpenAiResponses.request("{\"model\":\"test\",\"input\":\"Hello\",\"reasoning\":{\"effort\":\"high\"}}"
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(mapping.responses(input).body().has("reasoning")).isFalse();
        assertThat(input.body().has("reasoning")).isTrue();
        assertThat(mapping.allowsResponsesBridge("anthropic", input)).isTrue();

        var body = JSON.createObjectNode().put("max_tokens", 2048);
        var message = new AnthropicMessages.Request(body, false, Set.of(), AnthropicRequestOptions.STABLE);
        assertThat(mapping.messages(message, "claude-sonnet-4-6")
                        .body()
                        .at("/output_config/effort")
                        .textValue())
                .isEqualTo("high");
        assertThat(mapping.messages(message, "us.anthropic.claude-haiku-4-5-20251001-v1:0")
                        .body()
                        .at("/thinking/budget_tokens")
                        .intValue())
                .isEqualTo(2047);
        body.put("max_tokens", 1024);
        assertThat(mapping.messages(message, "claude-haiku-4-5")).isSameAs(message);
        body.putObject("thinking").put("type", "disabled");
        assertThat(mapping.messages(message, "claude-sonnet-4-6")).isSameAs(message);
        body.putObject("output_config").put("effort", "low");
        assertThat(mapping.messages(message, "claude-sonnet-4-6").body().has("output_config"))
                .isFalse();
    }
}
