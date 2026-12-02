package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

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
        assertThat(mapping.messages(message).body().at("/output_config/effort").textValue())
                .isEqualTo("max");
        assertThat(message.body().at("/output_config/effort").textValue()).isEqualTo("high");
        body.putObject("thinking").put("type", "disabled");
        assertThat(mapping.messages(message)).isSameAs(message);
        assertThatThrownBy(() -> LlmEffortMapping.read(JSON.readTree("{\"medium\":\" * \"}"), mapping))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
