package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.WORD;
import static icu.funkye.clever.llm.EscapedArguments.arguments;
import static icu.funkye.clever.llm.EscapedArguments.assertBlocked;
import static icu.funkye.clever.llm.EscapedArguments.enforce;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.InputMessages.ALL;
import static icu.funkye.clever.llm.LlmChatGuardrails.InputMessages.LATEST_TURN;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue #458 finding 1: as soon as any input rule has join_messages enabled, every input rule is routed through
 * the joined inspection path. That path hands the raw tool-arguments text to the rule evaluator, so the JSON
 * string escape layer that the non-joined path resolves is skipped and a forbidden word hidden behind
 * JSON unicode escapes in historical tool arguments escape detection by joined and non-joined rules alike.
 *
 * <p>No test input relies on Java's own escape processing: every backslash is built from character code 92 so the
 * test data is exactly the wire/JSON text we intend to exercise.
 */
class LlmChatGuardrailEscapedJoinedInputTest {
    private final ArrayList<LlmChatGuardrails.Event> events = new ArrayList<>();
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(events::add);

    // --- 1. Mixed joined + non-joined rules, ALL window, enforce ---------------------------------------

    @Test
    void mixedRulesAllWindowBlockEscapedToolWord() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));
        var mixed = enforce(rule(BLOCK, "joined-secret", ALL, true), rule(BLOCK, WORD, ALL, false));

        assertBlocked(() -> guardrails.inspectInput(mixed, body));
        assertThat(events).contains(event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    // --- 2. Same, with the rules reversed in the policy ------------------------------------------------

    @Test
    void mixedRulesReverseOrderBlockEscapedToolWord() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));
        var reversed = enforce(rule(BLOCK, WORD, ALL, false), rule(BLOCK, "joined-secret", ALL, true));

        assertBlocked(() -> guardrails.inspectInput(reversed, body));
    }

    // --- 3. A joined rule must itself see the escaped word but must not bridge two tool calls ----------

    @Test
    void joinedRuleSeesEscapedToolWord() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));
        assertBlocked(() -> guardrails.inspectInput(enforce(rule(BLOCK, WORD, ALL, true)), body));
    }

    @Test
    void joinedTextDoesNotBridgeTwoToolCalls() {
        var body = twoToolCalls(escaped("FORBID"), escaped("DENWORD"));

        assertThat(guardrails.inspectInput(enforce(rule(BLOCK, "FORBIDDENWORD", ALL, true)), body))
                .isFalse();
    }

    // --- 4. Joined text stays isolated across messages even for the decoded case -----------------------

    @Test
    void joinedDecodedTextDoesNotBridgeMessages() {
        // JoinedInput.add separates every field with a newline, so neither the ordinary content of two messages
        // nor a decoded tool word followed by the next message's content can form one contiguous match.
        assertThat(guardrails.inspectInput(
                        enforce(rule(BLOCK, "FORBIDDENWORD", ALL, true)), twoUserMessages("xxFORBID", "DENWORDyy")))
                .isFalse();

        var toolThenUser = toolCallThenUser(escaped("FORBID"), "DENWORDyy");
        assertThat(guardrails.inspectInput(enforce(rule(BLOCK, "FORBIDDENWORD", ALL, true)), toolThenUser))
                .isFalse();
    }

    // --- 5. Ordinary content redaction positions are unchanged (regression guard) ----------------------

    @Test
    void ordinaryContentRedactionPositionsAreUnchanged() {
        var escapedArguments = arguments(escaped("SAFEWORD"));
        var withEscape = toolHistory("alpha " + WORD + " omega", "lookup", escapedArguments);
        var plain = toolHistory("alpha " + WORD + " omega", "lookup", "{}");
        var joinedRedact = enforce(rule(REDACT, WORD, ALL, true));

        assertThat(guardrails.inspectInput(joinedRedact, withEscape)).isTrue();
        assertThat(guardrails.inspectInput(joinedRedact, plain)).isTrue();

        assertThat(withEscape.at("/messages/0/content").asText()).isEqualTo("alpha [REDACTED] omega");
        assertThat(plain.at("/messages/0/content").asText()).isEqualTo("alpha [REDACTED] omega");
        assertThat(callZero(withEscape).path("id").asText()).isEqualTo("call_1");
        assertThat(callZero(withEscape).at("/function/name").asText()).isEqualTo("lookup");
        assertThat(callZero(withEscape).at("/function/arguments").asText()).isEqualTo(escapedArguments);
    }

    // --- 6. A joined REDACT rule refuses structured escape matches instead of rewriting them ----------

    @Test
    void joinedRedactRuleRefusesEscapedStructuredField() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));
        var original = body.deepCopy();

        assertThatThrownBy(() -> guardrails.inspectInput(enforce(rule(REDACT, WORD, ALL, true)), body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(422);
                    assertThat(failure.code).isEqualTo("guardrail_blocked");
                    assertThat(failure).hasMessageNotContaining(WORD);
                    assertThat(failure).hasMessageNotContaining(escaped(WORD));
                });
        assertThat(body).isEqualTo(original);
    }

    // --- 7. Rule windows: latest_turn joined vs all non-joined ---------------------------------------

    @Test
    void mixedWindowsCoverEscapedToolWords() {
        // An escaped word in an earlier tool call is blocked by the all-messages rule while the joined
        // latest-turn rule ignores that earlier message.
        assertBlocked(() -> guardrails.inspectInput(
                enforce(rule(BLOCK, WORD, ALL, false), rule(BLOCK, WORD, LATEST_TURN, true)),
                earlierToolCall(arguments(escaped(WORD)))));

        // An escaped word in a latest-turn tool call is blocked too.
        assertBlocked(() -> guardrails.inspectInput(
                enforce(rule(BLOCK, WORD, ALL, false), rule(BLOCK, WORD, LATEST_TURN, true)),
                latestToolCall(arguments(escaped(WORD)))));

        // The joined latest-turn rule on its own leaves an escaped word in an earlier tool call alone.
        assertThat(guardrails.inspectInput(
                        enforce(rule(BLOCK, WORD, LATEST_TURN, true)), earlierToolCall(arguments(escaped(WORD)))))
                .isFalse();

        // The joined latest-turn rule on its own blocks an escaped word in the latest-turn tool call.
        assertBlocked(() -> guardrails.inspectInput(
                enforce(rule(BLOCK, WORD, LATEST_TURN, true)), latestToolCall(arguments(escaped(WORD)))));
    }

    // --- 8. Monitor mode with a joined rule records a single BLOCK -----------------------------------

    @Test
    void monitorJoinedRuleRecordsOneBlock() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));
        var policy = new LlmChatGuardrails.Policy(MONITOR, List.of(rule(BLOCK, WORD, ALL, true)));

        assertThat(guardrails.inspectInput(policy, body)).isTrue();
        assertThat(events).containsExactly(event(INPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    // --- 9. Redaction of ordinary content is untouched by non-matching escaped arguments --------------

    @Test
    void redactsOrdinaryContentWhileEscapedArgumentsStayUnchanged() {
        var escapedArguments = arguments(escaped("UNRELATED"));
        var body = toolHistory("keep " + WORD + " here", "lookup", escapedArguments);

        assertThat(guardrails.inspectInput(enforce(rule(REDACT, WORD, ALL, true)), body))
                .isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("keep [REDACTED] here");
        assertThat(callZero(body).at("/function/arguments").asText()).isEqualTo(escapedArguments);
    }

    // --- 10. A regex rule keeps working alongside a joined literal rule ------------------------------

    @Test
    void regexRuleBlocksEscapedWordWithJoinedLiteralRule() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));

        // Control: the regex rule alone already decodes structured arguments and blocks.
        assertBlocked(() -> guardrails.inspectInput(regexOnly("FORBIDDEN[A-Z]+"), body));
        // With a joined literal rule in the same policy the regex rule must still block.
        assertBlocked(() -> guardrails.inspectInput(regexWithJoinedLiteral("FORBIDDEN[A-Z]+"), body));
    }

    // ---------------------------------------------------------------------------------------------------

    private static LlmChatGuardrails.Rule rule(
            LlmChatGuardrails.Action action, String literal, LlmChatGuardrails.InputMessages window, boolean join) {
        return new LlmChatGuardrails.Rule(INPUT, action, literal, window, true, null, join);
    }

    private static LlmChatGuardrails.Policy regexOnly(String expression) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                "{\"mode\":\"enforce\",\"rules\":[{\"direction\":\"input\",\"action\":\"block\",\"regex\":\""
                        + expression + "\"}]}"));
    }

    private static LlmChatGuardrails.Policy regexWithJoinedLiteral(String expression) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                "{\"mode\":\"enforce\",\"rules\":[{\"direction\":\"input\",\"action\":\"block\",\"regex\":\""
                        + expression + "\"},{\"direction\":\"input\",\"action\":\"block\","
                        + "\"literal\":\"joined-secret\",\"join_messages\":true}]}"));
    }

    private static ObjectNode toolHistory(String content, String name, String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", content);
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", name)
                .put("arguments", arguments);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return request(body);
    }

    private static ObjectNode toolHistory(String name, String arguments) {
        return toolHistory("hello", name, arguments);
    }

    private static ObjectNode twoToolCalls(String first, String second) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        var calls =
                messages.addObject().put("role", "assistant").putNull("content").putArray("tool_calls");
        calls.addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", first);
        calls.addObject()
                .put("id", "call_2")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", second);
        return request(body);
    }

    /** A tool call before the latest turn: user, tool call, tool result, user, assistant answer. */
    private static ObjectNode earlierToolCall(String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        messages.addObject().put("role", "user").put("content", "again");
        messages.addObject().put("role", "assistant").put("content", "answer");
        return request(body);
    }

    /** A tool call inside the latest turn: user, assistant answer, user, tool call. */
    private static ObjectNode latestToolCall(String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject().put("role", "assistant").put("content", "previous");
        messages.addObject().put("role", "user").put("content", "again");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        return request(body);
    }

    /** Assistant tool call followed directly by a user message. */
    private static ObjectNode toolCallThenUser(String arguments, String userContent) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject()
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        messages.addObject().put("role", "user").put("content", userContent);
        return request(body);
    }

    private static ObjectNode twoUserMessages(String first, String second) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", first);
        messages.addObject().put("role", "user").put("content", second);
        return request(body);
    }

    private static ObjectNode request(ObjectNode body) {
        return OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
    }

    private static ObjectNode callZero(ObjectNode body) {
        return (ObjectNode) body.at("/messages/1/tool_calls/0");
    }

    private static LlmChatGuardrails.Event event(
            LlmChatGuardrails.Direction direction, LlmChatGuardrails.Mode mode, LlmChatGuardrails.Outcome outcome) {
        return new LlmChatGuardrails.Event(direction, mode, outcome);
    }
}
