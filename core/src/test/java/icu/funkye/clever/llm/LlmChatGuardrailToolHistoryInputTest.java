package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.BS;
import static icu.funkye.clever.llm.EscapedArguments.WORD;
import static icu.funkye.clever.llm.EscapedArguments.arguments;
import static icu.funkye.clever.llm.EscapedArguments.assertBlocked;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue 458: Chat tool-call history in INPUT guardrails, including the second JSON-escape layer where a
 * forbidden word is written inside the tool arguments string as a JSON unicode escape.
 *
 * <p>Production contract these tests pin: local inspection of a structured tool field also inspects
 * {@code LlmChatGuardrails.decodedJsonString(...)} of that field (resolving the quote, backslash, slash,
 * backspace, form-feed, newline, carriage-return and tab escapes plus four-hex-digit unicode escapes,
 * including surrogate pairs), and a structured field that matches is refused, never rewritten. External
 * and semantic inspection still receive the raw (escaped) argument text. An escape that is invalid or
 * incomplete is kept as written, so malformed arguments are still scanned as their raw text.
 *
 * <p>No input here relies on Java's own escape processing: every backslash is built from character code
 * 92 so the test data is exactly the wire/JSON text we intend to exercise.
 */
class LlmChatGuardrailToolHistoryInputTest {
    private final ArrayList<LlmChatGuardrails.Event> events = new ArrayList<>();
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(events::add);

    // --- 1. The escape gap (main fix) and its controls -------------------------------------------------

    @Test
    void blocksForbiddenWordHiddenBehindUnicodeEscapesInToolArguments() {
        // Every character of the word is written as an uppercase-hex unicode escape in the inner JSON.
        // The arguments value is a JSON string inside the request, so the wire carries a doubled backslash
        // and the request parser leaves a single backslash in the arguments text the guardrail inspects.
        var body = toolHistory("lookup", arguments(escaped(WORD)));

        assertThat(callZero(body).at("/function/arguments").asText()).isEqualTo(arguments(escaped(WORD)));
        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
        assertThat(events).contains(event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void blocksForbiddenWordHiddenBehindSurrogatePairEscapeInToolArguments() {
        var emoji = new String(Character.toChars(0x1F600)); // non-BMP supplementary character
        var literal = emoji + "secret";
        var args = arguments(escaped(emoji) + "secret");
        var body = toolHistory("lookup", args);

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, literal), body));
    }

    @Test
    void blocksForbiddenWordBehindEscapedQuoteAndBackslashInToolArguments() {
        // Escaped quotes and backslashes resolve without breaking the surrounding unicode decode.
        var args = "{" + quote("note") + ":" + quote("a" + BS + "\"b" + BS + BS + "c") + "," + quote("q") + ":"
                + quote(escaped(WORD)) + "}";
        var body = toolHistory("lookup", args);

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
    }

    @Test
    void blocksForbiddenWordWhenEscapeSitsInTheOuterJsonLayer() {
        // Control: the wire carries a single-backslash escape inside the arguments string value, so the
        // request parser resolves it before guardrails run. Both baseline and fixed code block this.
        var body = outerEscapedHistory();

        assertThat(callZero(body).at("/function/arguments").asText())
                .isEqualTo("{" + quote("q") + ":" + quote(WORD) + "}");
        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
    }

    @Test
    void blocksPlainForbiddenWordInToolArguments() {
        // Control: the plain single-layer form must keep blocking.
        var body = toolHistory("lookup", arguments(WORD));

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
    }

    @Test
    void doesNotBlockForbiddenWordThatAppearsOnlyInToolCallId() {
        // Tool call ids are correlation tokens, not text, and must not be inspected.
        var body = toolHistory("lookup", "{}");
        callZero(body).put("id", WORD);
        ((ObjectNode) body.at("/messages/2")).put("tool_call_id", WORD);

        assertThat(guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body)).isFalse();
    }

    @Test
    void doesNotBlockHarmlessHiddenWordInToolArguments() {
        // Same shape but the hidden word is harmless: must pass.
        var body = toolHistory("lookup", arguments(escaped("SAFEWORD")));

        assertThat(guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body)).isFalse();
    }

    // --- 2. Windows ------------------------------------------------------------------------------------

    @Test
    void earlierAssistantToolCallIsInspectedByAllWindowButNotByLatestTurn() {
        var body = toolHistory("lookup", arguments(WORD));

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
        // The tool call sits before the last non-instruction message, so latest_turn excludes it.
        assertThat(guardrails.inspectInput(latestTurn(WORD), body)).isFalse();
    }

    @Test
    void toolCallInTheLatestTurnIsInspectedByLatestTurnWindow() {
        // Messages: user, assistant(answer), user, assistant(tool call). latestTurn() starts at index 2,
        // which includes the assistant tool call at index 3.
        var body = toolCallInLatestTurn(arguments(WORD));

        assertBlocked(() -> guardrails.inspectInput(latestTurn(WORD), body));
    }

    // --- 3. Local / semantic text projection ----------------------------------------------------------

    @Test
    void localInspectionAndSemanticTextsBothSeeTheDecodedArguments() {
        var rawArguments = arguments(escaped(WORD));
        var body = toolHistory("lookup", rawArguments);

        // Local inspection sees the decoded word and blocks.
        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
        // The texts handed to semantic and external inspection carry the arguments with their escapes resolved
        // in place of the value as it stands, so those inspectors also see the decoded word.
        assertThat(LlmChatGuardrails.inputTexts(body, LlmChatGuardrails.InputMessages.ALL))
                .containsExactly("hello", "lookup", arguments(WORD), "done");
    }

    // --- 4. Monitor vs enforce -------------------------------------------------------------------------

    @Test
    void monitorRecordsHitWithoutBlockingWhileEnforceBlocks() {
        var body = toolHistory("lookup", arguments(escaped(WORD)));

        assertThat(guardrails.inspectInput(policy(MONITOR, BLOCK, WORD), body)).isTrue();
        assertThat(events).containsExactly(event(INPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));

        events.clear();
        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
        assertThat(events).containsExactly(event(INPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    // --- 5. Bounds and malformed input -----------------------------------------------------------------

    @Test
    void nonJsonArgumentsAreStillScannedAsRawText() {
        // Arguments are provider data, not parsed as JSON here; a non-JSON string must still be scanned and
        // the request must not be rejected just because the arguments are not valid JSON.
        var body = toolHistory("lookup", "not json " + WORD);

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
    }

    @Test
    void oversizedEscapedArgumentsAreBoundedAndStillDetected() {
        var args = (BS + "n").repeat(20_000) + escaped(WORD);
        var body = toolHistory("lookup", args);

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, WORD), body));
    }

    @Test
    void rejectsExcessiveOrMalformedToolCallsInEnforcingInput() {
        var manyCalls = OpenAiChatJson.JSON.createArrayNode();
        for (int i = 0; i < 129; i++) {
            manyCalls
                    .addObject()
                    .put("id", "c" + i)
                    .put("type", "function")
                    .putObject("function")
                    .put("name", "lookup")
                    .put("arguments", "{}");
        }
        for (JsonNode calls : List.of(
                manyCalls, // more than MAX_TOOL_CALLS
                json("[1]"), // a call is not an object
                json("[{}]"), // function is missing
                json("[{" + quote("function") + ":true}]"), // function is not an object
                json("[{" + quote("function") + ":{" + quote("name") + ":" + quote("lookup") + "," + quote("arguments")
                        + ":5}}]"))) { // arguments is not a string
            var body = rawHistory(calls);
            assertThatThrownBy(() -> guardrails.inspectInput(policy(ENFORCE, BLOCK, "secret"), body))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(503);
                        assertThat(failure.code).isEqualTo("guardrail_unavailable");
                    });
        }
    }

    // --- 6. Isolation and joining ----------------------------------------------------------------------

    @Test
    void forbiddenWordSplitAcrossTwoToolCallsIsNotMatched() {
        var body = twoToolCalls("forbid", "den");
        // Neither call individually contains "forbidden"; inspection must not join adjacent tool fields.
        assertThat(guardrails.inspectInput(policy(ENFORCE, BLOCK, "forbidden"), body))
                .isFalse();
    }

    @Test
    void joinedMessagesDoesNotBridgeToolCallsButMatchesWithinOneArgument() {
        // A word split across two calls is joined with a newline delimiter, so it is not a match.
        assertThat(guardrails.inspectInput(joined("forbidden"), twoToolCalls("forbid", "den")))
                .isFalse();
        // A complete word inside a single call's arguments is matched and (structured) refused.
        assertBlocked(() -> guardrails.inspectInput(joined("forbidden"), twoToolCalls("forbidden", "{}")));
    }

    // --- 7. Redaction must fail closed on structured tool fields ---------------------------------------

    @Test
    void redactOnStructuredToolArgumentsRefusesInsteadOfRewriting() {
        var rawArguments = arguments(escaped(WORD));
        var body = toolHistory("lookup", rawArguments);
        var original = body.deepCopy();

        assertBlocked(() -> guardrails.inspectInput(policy(ENFORCE, REDACT, WORD), body));
        // The request is refused; nothing is rewritten: id, name and arguments stay byte-identical.
        assertThat(body).isEqualTo(original);
        var call = callZero(body);
        assertThat(call.path("id").asText()).isEqualTo("call_1");
        assertThat(call.at("/function/name").asText()).isEqualTo("lookup");
        assertThat(call.at("/function/arguments").asText()).isEqualTo(rawArguments);
    }

    // ---------------------------------------------------------------------------------------------------

    private static String quote(String inner) {
        return "\"" + inner + "\"";
    }

    /** One real backslash, then 'u' and four uppercase hex digits, per code point (surrogate pairs split). */
    private static String escaped(String text) {
        var out = new StringBuilder();
        text.codePoints().forEach(codePoint -> {
            if (Character.isBmpCodePoint(codePoint)) {
                out.append(BS).append('u').append(String.format("%04X", codePoint));
            } else {
                out.append(BS).append('u').append(String.format("%04X", (int) Character.highSurrogate(codePoint)));
                out.append(BS).append('u').append(String.format("%04X", (int) Character.lowSurrogate(codePoint)));
            }
        });
        return out.toString();
    }

    private static ObjectNode toolHistory(String name, String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        var assistant = messages.addObject().put("role", "assistant").putNull("content");
        assistant
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", name)
                .put("arguments", arguments);
        messages.addObject().put("role", "tool").put("tool_call_id", "call_1").put("content", "done");
        return OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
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
        return OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
    }

    private static ObjectNode toolCallInLatestTurn(String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        messages.addObject().put("role", "assistant").put("content", "previous");
        messages.addObject().put("role", "user").put("content", "again");
        var assistant = messages.addObject().put("role", "assistant").putNull("content");
        assistant
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        return OpenAiChatJson.request(OpenAiChatJson.JSON.writeValueAsBytes(body));
    }

    /** Builds the same history with a single backslash per escape on the wire (outer JSON layer). */
    private static ObjectNode outerEscapedHistory() {
        String args = "{" + quote("q") + ":" + quote(escaped(WORD)) + "}"; // real single backslashes
        String wireArgs = args.replace("\"", BS + "\""); // escape quotes only, keep backslashes single
        String raw = "{" + quote("model") + ":" + quote("chat") + "," + quote("messages") + ":["
                + "{" + quote("role") + ":" + quote("user") + "," + quote("content") + ":" + quote("hello") + "},"
                + "{" + quote("role") + ":" + quote("assistant") + "," + quote("content") + ":null,"
                + quote("tool_calls") + ":[{" + quote("id") + ":" + quote("call_1") + ","
                + quote("type") + ":" + quote("function") + ","
                + quote("function") + ":{" + quote("name") + ":" + quote("lookup") + ","
                + quote("arguments") + ":" + quote(wireArgs) + "}}]}]}";
        return OpenAiChatJson.request(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static ObjectNode rawHistory(JsonNode toolCalls) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("model", "chat");
        var messages = body.putArray("messages");
        messages.addObject().put("role", "user").put("content", "hello");
        var assistant = messages.addObject().put("role", "assistant").putNull("content");
        assistant.set("tool_calls", toolCalls);
        return body;
    }

    private static ObjectNode callZero(ObjectNode body) {
        return (ObjectNode) body.at("/messages/1/tool_calls/0");
    }

    private static JsonNode json(String text) {
        return OpenAiChatJson.JSON.readTree(text);
    }

    private static LlmChatGuardrails.Policy policy(
            LlmChatGuardrails.Mode mode, LlmChatGuardrails.Action action, String literal) {
        return new LlmChatGuardrails.Policy(mode, List.of(new LlmChatGuardrails.Rule(INPUT, action, literal)));
    }

    private static LlmChatGuardrails.Policy latestTurn(String literal) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                """
                {"mode":"enforce","input_messages":"latest_turn","rules":[
                  {"direction":"input","action":"block","literal":"%s"}]}
                """
                        .formatted(literal)));
    }

    private static LlmChatGuardrails.Policy joined(String literal) {
        return LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                """
                {"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"%s","join_messages":true}]}
                """
                        .formatted(literal)));
    }

    private static LlmChatGuardrails.Event event(
            LlmChatGuardrails.Direction direction, LlmChatGuardrails.Mode mode, LlmChatGuardrails.Outcome outcome) {
        return new LlmChatGuardrails.Event(direction, mode, outcome);
    }
}
