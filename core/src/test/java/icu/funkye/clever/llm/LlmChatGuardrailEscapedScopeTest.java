package icu.funkye.clever.llm;

import com.google.re2j.Pattern;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.BS;
import static icu.funkye.clever.llm.EscapedArguments.completion;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.request;
import static icu.funkye.clever.llm.EscapedArguments.toolCall;
import static icu.funkye.clever.llm.EscapedArguments.wire;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Review of #458 / #456: a field is scanned a second time with its JSON string escapes resolved only when it is
 * a tool call's arguments and only when resolving changes it. Every other field keeps its one scan, so a
 * regular expression is charged once and text that merely looks like an escape is not decoded.
 */
class LlmChatGuardrailEscapedScopeTest {
    private static final String AUDIO = "audio.transcript";
    private static final long MAX_REGEX_WORK = 16_000_000;
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static LlmChatGuardrails.Policy regex(String expression) {
        var node = OpenAiChatJson.JSON.createObjectNode().put("mode", "enforce");
        node.putArray("rules")
                .addObject()
                .put("direction", "input")
                .put("action", "block")
                .put("regex", expression);
        return LlmChatGuardrails.Policy.parse(node);
    }

    @Test
    void argumentsWithoutAnEscapeAreChargedToTheRegexBudgetOnce() {
        // A rule and a text size chosen so that one scan fits the budget and two scans do not.
        var pattern = Pattern.compile("zz-[0-9]{8}");
        long perScan = (long) pattern.programSize();
        int length = (int) ((MAX_REGEX_WORK + MAX_REGEX_WORK / 2) / (2 * perScan)) - 1;
        String arguments = "{\"q\":\"" + "a".repeat(Math.max(1, length - 8)) + "\"}";
        assertThat((long) pattern.programSize() * (arguments.length() + 1)).isLessThanOrEqualTo(MAX_REGEX_WORK);
        assertThat(2L * pattern.programSize() * (arguments.length() + 1)).isGreaterThan(MAX_REGEX_WORK);
        assertThatCode(() -> guardrails.inspectInput(regex("zz-[0-9]{8}"), request(arguments)))
                .doesNotThrowAnyException();
    }

    @Test
    void structuredContentAndAudioTranscriptAreNotDecoded() {
        // Both are marked as fields that must not be rewritten, but they are plain text, not a JSON string
        // inside a JSON document. A backslash and a letter in them are two ordinary characters.
        var policy = new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, "x\ty")));
        String written = "x" + BS + "ty";
        assertThatCode(() -> guardrails.inspectOutput(policy, completion("content", written), true))
                .doesNotThrowAnyException();
        assertThatCode(() -> guardrails.inspectOutput(policy, completion(AUDIO, written), false))
                .doesNotThrowAnyException();
        // Tool arguments are the one field that carries a second JSON layer.
        assertThatThrownBy(() -> guardrails.inspectOutput(policy, toolCall("{\"q\":\"" + written + "\"}")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void aToolNameIsNotDecoded() {
        // A tool name is a plain JSON string: the request parser has already resolved any escape in it, so a
        // backslash left in the name is an ordinary character and never hides a word.
        var policy =
                new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDEN")));
        var body = OpenAiChatJson.requestObject(
                ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},"
                                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                                + "\"function\":{\"name\":\""
                                + wire(escaped("FORBIDDEN"))
                                + "\",\"arguments\":\"{}\"}}]}]}")
                        .getBytes(StandardCharsets.UTF_8));
        assertThatCode(() -> guardrails.inspectInput(policy, body)).doesNotThrowAnyException();
    }

    @Test
    void aNonStringEscapeInsideArgumentsIsLeftAsWritten() {
        // The arguments are scanned as text; a backslash that does not begin a JSON string escape stays.
        var policy =
                new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, BLOCK, "FORBIDDEN")));
        assertThatCode(() -> guardrails.inspectInput(
                        policy,
                        request("{\"q\":\"" + BS + "x" + escaped("FORBIDDEN").substring(1) + "\"}")))
                .doesNotThrowAnyException();
    }

    @Test
    void theResolvedTextOnlyRefusesAndIsNeverRedacted() {
        var policy =
                new LlmChatGuardrails.Policy(ENFORCE, List.of(new LlmChatGuardrails.Rule(INPUT, REDACT, "FORBIDDEN")));
        var body = request("{\"q\":\"" + escaped("FORBIDDEN") + "\"}");
        assertThatThrownBy(() -> guardrails.inspectInput(policy, body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.code).isEqualTo("guardrail_blocked");
                    assertThat(failure.getMessage()).doesNotContain("FORBIDDEN", escaped("FORBIDDEN"));
                });
    }
}
