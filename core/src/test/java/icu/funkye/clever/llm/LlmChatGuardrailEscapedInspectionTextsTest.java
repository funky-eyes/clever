package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issues #458 and #456: the texts handed to semantic and external inspection must let a word hidden behind JSON
 * string escapes inside historical tool arguments be seen, in monitor mode as well as in enforce mode. A local
 * rule alone is not enough: in monitor mode the local check only records, and the request still goes on to the
 * semantic and external inspectors.
 */
class LlmChatGuardrailEscapedInspectionTextsTest {
    private static final String BS = String.valueOf((char) 92);

    private static String unicode(String word) {
        var result = new StringBuilder();
        for (char c : word.toCharArray()) result.append(BS).append('u').append(String.format("%04x", (int) c));
        return result.toString();
    }

    /** Escapes that remain inside the arguments string after the request is parsed. */
    private static String inner(String word) {
        return unicode(word).replace(String.valueOf(BS), String.valueOf(BS) + BS);
    }

    /** The wire form of a JSON string value: every backslash and quote inside it is escaped once. */
    private static String wire(String value) {
        return value.replace(String.valueOf(BS), String.valueOf(BS) + BS).replace("\"", BS + "\"");
    }

    private static byte[] calls(String... arguments) {
        var calls = new StringBuilder();
        for (int i = 0; i < arguments.length; i++) {
            if (i > 0) calls.append(',');
            calls.append("{\"id\":\"c")
                    .append(i)
                    .append("\",\"type\":\"function\",\"function\":{\"name\":\"f")
                    .append(i)
                    .append("\",\"arguments\":\"")
                    .append(wire(arguments[i]))
                    .append("\"}}");
        }
        return ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},"
                        + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" + calls + "]}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] history(String arguments) {
        return ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"look it up please\"},"
                        + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\"" + arguments
                        + "\\\"}\"}}]},"
                        + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"sunny\"}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void semanticInputTextsContainTheWordHiddenBehindEscapesInsideArguments() {
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(history(inner("FORBIDDENWORD"))), LlmChatGuardrails.InputMessages.ALL);
        assertThat(texts).anySatisfy(text -> assertThat(text).contains("FORBIDDENWORD"));
    }

    @Test
    void argumentsWithAnEscapeAreHandedOverWithTheEscapesResolved() {
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(calls("{\"q\":\"" + unicode("HARMLESSWORD") + "\"}")),
                LlmChatGuardrails.InputMessages.ALL);
        // The arguments take the place of the value as it stands once they carry an escape; nothing is added.
        assertThat(texts).containsExactly("hello", "f0", "{\"q\":\"HARMLESSWORD\"}");
    }

    @Test
    void argumentsWithoutAnEscapeAreNotDuplicated() {
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(calls("{\"q\":\"plain\"}")), LlmChatGuardrails.InputMessages.ALL);
        assertThat(texts).containsExactly("hello", "f0", "{\"q\":\"plain\"}");
    }

    @Test
    void eachToolCallStaysASeparateTextSoCallsCannotBeJoined() {
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(
                        calls("{\"a\":\"" + unicode("FORB") + "\"}", "{\"b\":\"" + unicode("IDDENWORD") + "\"}")),
                LlmChatGuardrails.InputMessages.ALL);
        assertThat(texts).noneSatisfy(text -> assertThat(text).contains("FORBIDDENWORD"));
        assertThat(texts).anySatisfy(text -> assertThat(text).contains("FORB"));
        assertThat(texts).anySatisfy(text -> assertThat(text).contains("IDDENWORD"));
        // "hello", then per call: name and arguments.
        assertThat(texts).hasSize(5);
    }

    @Test
    void anEscapedWordDoesNotAddATextSoInspectionKeepsItsLimit() {
        // One user message and seven tool calls, each with an escaped word: fifteen texts, the same as without
        // an escape. Adding a text per escaped call would exceed the inspectors' sixteen-text limit and turn a
        // request that can be inspected into one that cannot.
        var arguments = new String[7];
        java.util.Arrays.fill(arguments, "{\"q\":\"" + unicode("HARMLESSWORD") + "\"}");
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(calls(arguments)), LlmChatGuardrails.InputMessages.ALL);
        assertThat(texts).hasSize(15);
        assertThat(texts).filteredOn(text -> text.contains("HARMLESSWORD")).hasSize(7);
        assertThat(texts).noneSatisfy(text -> assertThat(text).contains(unicode("HARMLESS")));
    }

    @Test
    void latestTurnStillExcludesAnEarlierToolCall() {
        byte[] body = ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"one\"},"
                        + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\"" + inner("FORBIDDENWORD")
                        + "\\\"}\"}}]},"
                        + "{\"role\":\"tool\",\"tool_call_id\":\"c1\",\"content\":\"done\"},{\"role\":\"user\",\"content\":\"two\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        var texts = LlmChatGuardrails.inputTexts(
                OpenAiChatJson.requestObject(body), LlmChatGuardrails.InputMessages.LATEST_TURN);
        assertThat(texts).noneSatisfy(text -> assertThat(text).contains("FORBIDDENWORD"));
    }
}
