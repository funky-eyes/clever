package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.wire;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Issue #458: a word hidden behind JSON string escapes inside historical tool arguments is seen by an enforcing
 * input rule. The paired comparison with AISIX OSS 3061a56 showed this as the one differing case.
 */
class LlmChatGuardrailEscapedArgumentsTest {
    /**
     * {@code FORBIDDENWORD} written with Unicode escape sequences inside the arguments value. Every backslash is
     * escaped once more, because the arguments value is a JSON string inside the request: after the request is
     * parsed the escape sequences are still inside the arguments string (a second JSON layer), and only resolving
     * them shows the word.
     */
    private static final String INNER_ESCAPED = wire(escaped("FORBIDDENWORD"));
    /** The same word escaped in the outer layer only: the request parser resolves them before inspection. */
    private static final String OUTER_ESCAPED = escaped("FORBIDDENWORD");

    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static byte[] history(String arguments) {
        return ("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"look it up please\"},"
                        + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\\\"q\\\":\\\"" + arguments
                        + "\\\"}\"}}]},"
                        + "{\"role\":\"tool\",\"tool_call_id\":\"call_1\",\"content\":\"sunny\"}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void blocksAWordHiddenBehindUnicodeEscapesInsideTheArguments() {
        var body = OpenAiChatJson.request(history(INNER_ESCAPED));
        assertThatThrownBy(() -> guardrails.inspectInput(policy("FORBIDDENWORD"), body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("guardrail_blocked"));
    }

    @Test
    void stillBlocksThePlainAndTheOuterEscapedWordAndIgnoresAHarmlessWord() {
        var policy = policy("FORBIDDENWORD");
        assertThatThrownBy(() -> guardrails.inspectInput(policy, OpenAiChatJson.request(history("FORBIDDENWORD"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> guardrails.inspectInput(policy, OpenAiChatJson.request(history(OUTER_ESCAPED))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatCode(() ->
                        guardrails.inspectInput(policy, OpenAiChatJson.request(history(wire(escaped("HARMLESSWORD"))))))
                .doesNotThrowAnyException();
    }

    private static LlmChatGuardrails.Policy policy(String literal) {
        return new LlmChatGuardrails.Policy(
                LlmChatGuardrails.Mode.ENFORCE,
                List.of(new LlmChatGuardrails.Rule(
                        LlmChatGuardrails.Direction.INPUT, LlmChatGuardrails.Action.BLOCK, literal)),
                LlmChatGuardrails.InputMessages.ALL);
    }
}
