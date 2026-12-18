package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import static icu.funkye.clever.llm.EscapedArguments.arguments;
import static icu.funkye.clever.llm.EscapedArguments.assertBlocked;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.outputBlocks;
import static icu.funkye.clever.llm.EscapedArguments.toolCall;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue #456: a word hidden behind JSON string escapes inside buffered tool-call arguments of the response is seen
 * by an enforcing output rule. Output counterpart of the input case in LlmChatGuardrailEscapedArgumentsTest.
 */
class LlmChatGuardrailEscapedOutputTest {
    // The completion is built with JSON nodes, so these are the arguments as the response parser hands them
    // on. The escapes of the first survive parsing: each backslash is escaped once on the wire.
    private static final String INNER_ESCAPED = escaped("FORBIDDENWORD");

    // Resolved by the response parser: on the wire each backslash is written once, so the word arrives plain.
    private static final String OUTER_ESCAPED = "FORBIDDENWORD";

    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static final LlmChatGuardrails.Policy POLICY = outputBlocks("FORBIDDENWORD");

    @Test
    void blocksAWordHiddenBehindUnicodeEscapesInsideBufferedArguments() {
        assertBlocked(() -> guardrails.inspectOutput(POLICY, toolCall(arguments(INNER_ESCAPED))));
    }

    @Test
    void stillBlocksThePlainAndTheOuterEscapedWordAndPassesAHarmlessWord() {
        assertThatThrownBy(() -> guardrails.inspectOutput(POLICY, toolCall(arguments("FORBIDDENWORD"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> guardrails.inspectOutput(POLICY, toolCall(arguments(OUTER_ESCAPED))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatCode(() -> guardrails.inspectOutput(POLICY, toolCall(arguments(escaped("HARMLESSWORD")))))
                .doesNotThrowAnyException();
    }
}
