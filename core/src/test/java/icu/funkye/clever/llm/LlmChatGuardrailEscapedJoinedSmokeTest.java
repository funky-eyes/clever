package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.assertBlocked;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.wire;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Review of #458: as soon as one input rule joins messages, every rule is checked through the joined path. That
 * path must also see a word hidden behind JSON string escapes inside tool arguments, for the joined rule and
 * for the rules that do not join alike.
 */
class LlmChatGuardrailEscapedJoinedSmokeTest {

    private static final String ACROSS = "FORBID\nlookup\n{\"q\":\"DENWORD";

    private static LlmChatGuardrails.Policy monitorJoined(String literal) {
        var joined = new LlmChatGuardrails.Rule(INPUT, BLOCK, literal, null, true, null, true);
        return new LlmChatGuardrails.Policy(MONITOR, List.of(joined));
    }

    @Test
    void aMonitorJoinedRuleRecordsAWordFormedAcrossFieldsThroughResolvedArguments() {
        var events = new java.util.concurrent.CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        // The second half of the rule's literal is behind escapes inside the arguments, so the match exists
        // only in the resolved text. One event is recorded and the request is not refused.
        assertThat(new LlmChatGuardrails(events::add)
                        .inspectInput(monitorJoined(ACROSS), across(wire(escaped("DENWORD")))))
                .isTrue();
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(INPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void aJoinedRedactRuleRefusesAWordFormedAcrossFieldsThroughResolvedArguments() {
        // A redact rule cannot rewrite tool arguments. When its match exists only in the resolved arguments,
        // spanning the fields before them, the request is refused instead of being redacted or passed on.
        var joined = new LlmChatGuardrails.Rule(INPUT, LlmChatGuardrails.Action.REDACT, ACROSS, null, true, null, true);
        var policy = new LlmChatGuardrails.Policy(ENFORCE, List.of(joined));
        assertBlocked(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, across(wire(escaped("DENWORD")))));
        // The same rule with the second half plain in the arguments is refused by the text as it stands.
        assertBlocked(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, across("DENWORD")));
    }

    @Test
    void aMonitorJoinedRuleRecordsAMatchOnOrdinaryFieldsOnce() {
        // The same rule, with the second half plain in the arguments: the fields as they stand already match,
        // and the resolved text must not record a second event.
        var events = new java.util.concurrent.CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        assertThat(new LlmChatGuardrails(events::add).inspectInput(monitorJoined(ACROSS), across("DENWORD")))
                .isTrue();
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(INPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void aLatestTurnJoinedRuleSeesAHalfOfItsLiteralBehindEscapesInTheTurn() {
        // The rule only joins the latest turn, and the tool call with the escaped half is the last message.
        var joined = new LlmChatGuardrails.Rule(
                INPUT,
                BLOCK,
                "go\nlookup\n{\"q\":\"DENWORD",
                LlmChatGuardrails.InputMessages.LATEST_TURN,
                true,
                null,
                true);
        var policy =
                new LlmChatGuardrails.Policy(ENFORCE, List.of(joined), LlmChatGuardrails.InputMessages.LATEST_TURN);
        var body = EscapedArguments.parse(
                "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"note FORBID\"},"
                        + "{\"role\":\"assistant\",\"content\":\"previous\"},"
                        + "{\"role\":\"user\",\"content\":\"go\"},"
                        + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\""
                        + wire(escaped("DENWORD"))
                        + "\\\"}\"}}]}]}");
        assertBlocked(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, body));
    }

    private static tools.jackson.databind.node.ObjectNode history(String arguments) {
        return OpenAiChatJson.request(
                ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"look it up please\"},"
                                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\""
                                + wire(escaped(arguments))
                                + "\\\"}\"}}]},"
                                + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"sunny\"}]}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aPlainRuleSeesTheHiddenWordWhenAnotherRuleJoinsMessages() {
        var joined = new LlmChatGuardrails.Rule(INPUT, BLOCK, "joined-secret", null, true, null, true);
        var plain = new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDENWORD");
        var policy = new LlmChatGuardrails.Policy(ENFORCE, List.of(plain, joined), LlmChatGuardrails.InputMessages.ALL);
        assertBlocked(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, history("FORBIDDENWORD")));
    }

    /** A request whose user message ends with {@code FORBID}, then an assistant tool call with {@code arguments}. */
    private static tools.jackson.databind.node.ObjectNode across(String arguments) {
        return OpenAiChatJson.request(
                ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"note FORBID\"},"
                                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\""
                                + arguments
                                + "\\\"}\"}}]}]}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static LlmChatGuardrails.Policy joined(String literal) {
        return new LlmChatGuardrails.Policy(
                ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, literal, null, true, null, true)));
    }

    @Test
    void fieldsAreNotJoinedIntoAWordWithoutTheLineBreak() {
        // Fields are joined with a line break, so a word split over two fields is found only when the rule
        // itself contains that break. The same holds when the second half is behind escapes.
        var rule = new LlmChatGuardrails.Policy(
                ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDENWORD", null, true, null, true)));
        assertThatCode(() -> new LlmChatGuardrails(event -> {}).inspectInput(rule, across("DENWORD")))
                .doesNotThrowAnyException();
        assertThatCode(() -> new LlmChatGuardrails(event -> {}).inspectInput(rule, across(wire(escaped("DENWORD")))))
                .doesNotThrowAnyException();
    }

    @Test
    void aJoinedRuleSeesTheSecondHalfOfItsLiteralBehindEscapes() {
        // The rule spans the line breaks and the function name that stand between the two halves. The second
        // half is behind escapes inside the arguments, so it is found only in the resolved text.
        assertBlocked(() -> new LlmChatGuardrails(event -> {})
                .inspectInput(joined("FORBID\nlookup\n{\"q\":\"DENWORD"), across("DENWORD")));
        assertBlocked(() -> new LlmChatGuardrails(event -> {})
                .inspectInput(joined("FORBID\nlookup\n{\"q\":\"DENWORD"), across(wire(escaped("DENWORD")))));
    }

    @Test
    void aJoinedRuleDoesNotJoinTwoToolCallsThroughTheirResolvedArguments() {
        // Each tool call holds half of the word behind escapes. They stay separate fields and never form a match.
        var joined = new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDENWORD", null, true, null, true);
        var policy = new LlmChatGuardrails.Policy(ENFORCE, List.of(joined), LlmChatGuardrails.InputMessages.ALL);
        var body =
                OpenAiChatJson.request(("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},"
                                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
                                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\""
                                + wire(escaped("FORBID"))
                                + "\\\"}\"}},{\"id\":\"c2\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\""
                                + wire(escaped("DENWORD"))
                                + "\\\"}\"}}]}]}")
                        .getBytes(StandardCharsets.UTF_8));
        assertThatCode(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, body))
                .doesNotThrowAnyException();
    }

    @Test
    void aJoinedRuleSeesTheHiddenWordInToolArguments() {
        var joined = new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDENWORD", null, true, null, true);
        var policy = new LlmChatGuardrails.Policy(ENFORCE, List.of(joined), LlmChatGuardrails.InputMessages.ALL);
        assertBlocked(() -> new LlmChatGuardrails(event -> {}).inspectInput(policy, history("FORBIDDENWORD")));
    }
}
