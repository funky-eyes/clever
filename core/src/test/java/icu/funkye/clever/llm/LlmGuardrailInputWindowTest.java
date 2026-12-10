package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Compatibility and security boundaries for an opt-in input inspection window. */
class LlmGuardrailInputWindowTest {
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static LlmChatGuardrails.Policy policy(String window, String action) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                """
                {"mode":"enforce","input_messages":"%s","rules":[
                    {"direction":"input","action":"%s","literal":"secret"}]}
                """
                        .formatted(window, action)));
    }

    private static ObjectNode chat(String messages) {
        return OpenAiChatJson.request(
                ("{\"model\":\"chat\",\"messages\":" + messages + "}").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void legacyDefaultsToAllAndRejectsUnknownWindows() {
        var legacy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[{"direction":"input","action":"block","literal":"secret"}]}
                """));
        var body = chat(
                """
                [{"role":"system","content":"secret"},{"role":"user","content":"clean"}]
                """);
        assertThatThrownBy(() -> guardrails.inspectInput(legacy, body)).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> policy("invalid", "block")).isInstanceOf(IllegalArgumentException.class);
        assertThat(LlmChatGuardrails.Policy.parse(policy("latest_turn", "block").toJson()))
                .isEqualTo(policy("latest_turn", "block"));
    }

    @Test
    void latestTurnExcludesAnsweredHistoryButChecksTrailingPrefillAndToolResults() {
        var selected = policy("latest_turn", "block");
        var history = chat(
                """
                [{"role":"system","content":"secret"},{"role":"user","content":"secret"},
                 {"role":"assistant","content":"answered"},{"role":"user","content":"clean"}]
                """);
        assertThat(guardrails.inspectInput(selected, history)).isFalse();
        var prefill = chat(
                """
                [{"role":"user","content":"secret"},{"role":"assistant","content":"prefill"},
                 {"role":"developer","content":"trailing instruction"}]
                """);
        assertThatThrownBy(() -> guardrails.inspectInput(selected, prefill)).isInstanceOf(OpenAiApi.Failure.class);
        var tool = chat(
                """
                [{"role":"user","content":"question"},{"role":"assistant","tool_calls":[
                   {"id":"call_a","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                 {"role":"tool","tool_call_id":"call_a","content":"secret"}]
                """);
        assertThatThrownBy(() -> guardrails.inspectInput(selected, tool)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsMalformedPoliciesAndUnscannableLatestTurn() {
        for (String invalid : new String[] {
            "{}",
            "{\"mode\":\"enforce\"}",
            "{\"mode\":\"enforce\",\"rules\":[],\"input_messages\":null}",
            "{\"mode\":\"enforce\",\"rules\":[],\"input_messages\":3}"
        }) {
            assertThatThrownBy(() -> LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var malformed = (ObjectNode) OpenAiChatJson.JSON.readTree("{\"messages\":[null]}");
        assertThatThrownBy(() -> guardrails.inspectInput(policy("latest_turn", "block"), malformed))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void redactionOnlyChangesSelectedMessages() {
        var body = chat(
                """
                [{"role":"system","content":"secret"},{"role":"user","content":"secret"},
                 {"role":"assistant","content":"answer"},{"role":"user","content":"secret"}]
                """);
        assertThat(guardrails.inspectInput(policy("latest_turn", "redact"), body))
                .isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("secret");
        assertThat(body.at("/messages/1/content").asText()).isEqualTo("secret");
        assertThat(body.at("/messages/3/content").asText()).isEqualTo("[REDACTED]");
    }
}
