package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmGuardrailRuleWindowTest {
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static LlmChatGuardrails.Policy parse(String rules) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                "{\"mode\":\"enforce\",\"input_messages\":\"latest_turn\",\"rules\":" + rules + "}"));
    }

    private static ObjectNode chat(String old, String current) {
        var body = OpenAiChatJson.JSON.createObjectNode();
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", old);
        messages.addObject().put("role", "assistant").put("content", "answered");
        messages.addObject().put("role", "user").put("content", current);
        return body;
    }

    @Test
    void rulesChooseIndependentWindowsAndRoundTrip() {
        var policy = parse(
                """
                [{"direction":"input","action":"redact","literal":"private","input_messages":"all"},
                 {"direction":"input","action":"block","literal":"blocked","input_messages":"latest_turn"}]
                """);
        assertThat(LlmChatGuardrails.Policy.parse(policy.toJson())).isEqualTo(policy);
        var old = chat("private blocked", "clean");
        assertThat(guardrails.inspectInput(policy, old)).isTrue();
        assertThat(old.at("/messages/0/content").asText()).isEqualTo("[REDACTED] blocked");
        var instructions = chat("clean", "clean");
        instructions.withArray("messages").insertObject(0).put("role", "system").put("content", "private");
        assertThat(guardrails.inspectInput(policy, instructions)).isTrue();
        assertThat(instructions.at("/messages/0/content").asText()).isEqualTo("[REDACTED]");
        assertThatThrownBy(() -> guardrails.inspectInput(policy, chat("clean", "blocked")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void blockStillTakesPrecedenceOverRedactionAcrossRuleWindows() {
        var policy = parse(
                """
                [{"direction":"input","action":"redact","literal":"secret","input_messages":"latest_turn"},
                 {"direction":"input","action":"block","literal":"secret","input_messages":"all"}]
                """);
        assertThatThrownBy(() -> guardrails.inspectInput(policy, chat("clean", "secret")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void omittedRuleWindowInheritsAndInvalidValuesAreRejected() {
        var policy = parse(
                """
                [{"direction":"input","action":"block","literal":"blocked"}]
                """);
        assertThat(guardrails.inspectInput(policy, chat("blocked", "clean"))).isFalse();
        for (String invalid : new String[] {"null", "3", "\"unknown\""}) {
            assertThatThrownBy(() -> parse("[{\"direction\":\"input\",\"action\":\"block\","
                            + "\"literal\":\"x\",\"input_messages\":" + invalid + "}]"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void explicitLatestCanNarrowOneRuleWhileOthersInspectAllMessages() {
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"old-denial","input_messages":"latest_turn"},
                  {"direction":"input","action":"redact","literal":"private"}]}
                """));
        var body = chat("old-denial private", "clean");
        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("old-denial [REDACTED]");
        assertThatThrownBy(() -> guardrails.inspectInput(policy, chat("clean", "old-denial")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(policy.toJson().at("/rules/1").has("input_messages")).isFalse();
    }

    @Test
    void monitorDetectsMixedWindowsWithoutMutatingMessages() {
        var policy = LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree(
                        """
                {"mode":"monitor","input_messages":"latest_turn","rules":[
                  {"direction":"input","action":"redact","literal":"private","input_messages":"all"},
                  {"direction":"input","action":"block","literal":"blocked"}]}
                """));
        var body = chat("private", "blocked");
        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("private");
        assertThat(body.at("/messages/2/content").asText()).isEqualTo("blocked");
    }
}
