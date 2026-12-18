package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static icu.funkye.clever.llm.EscapedArguments.Sink;
import static icu.funkye.clever.llm.EscapedArguments.argumentsFrame;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.outputBlocks;
import static icu.funkye.clever.llm.EscapedArguments.stream;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #456, streamed output: a word hidden behind JSON string escapes inside the tool arguments of an SSE
 * response is seen by an enforcing output rule before any part of the arguments reaches the caller.
 */
class LlmChatGuardrailEscapedStreamTest {
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(event -> {});

    private static final LlmChatGuardrails.Policy POLICY = outputBlocks("FORBIDDENWORD");

    /** Splits text into pieces of the given size, so an escape sequence is cut across frames. */
    private static List<String> pieces(String text, int size) {
        var pieces = new ArrayList<String>();
        for (int i = 0; i < text.length(); i += size) pieces.add(text.substring(i, Math.min(text.length(), i + size)));
        return pieces;
    }

    @Test
    void blocksAnEscapedWordSplitAcrossFramesBeforeAnyArgumentIsDelivered() throws Exception {
        var output = new Sink();
        var fragments = pieces(escaped("FORBIDDENWORD"), 5);
        var frames = frames(fragments);
        guardrails.inspectOutput(POLICY, stream(frames)).response().stream().produce(output);
        assertThat(output.frames).singleElement().asString().contains("guardrail_blocked");
    }

    @Test
    void passesAHarmlessEscapedWordThroughUnchanged() throws Exception {
        var output = new Sink();
        var provider = stream(argumentsFrame(0, escaped("HARMLESS"), false), argumentsFrame(0, escaped("WORD"), true));
        guardrails.inspectOutput(POLICY, provider).response().stream().produce(output);
        assertThat(output.frames).isNotEmpty();
        assertThat(output.frames).noneSatisfy(frame -> assertThat(frame).contains("guardrail_blocked"));
        // The caller still receives the arguments as the provider sent them.
        assertThat(String.join("", output.frames)).contains("u0048").contains("[DONE]");
    }

    /** The fragments as frames; the last fragment closes the call, as a real provider does. */
    private static byte[][] frames(List<String> fragments) {
        var bytes = new byte[fragments.size()][];
        for (int i = 0; i < fragments.size(); i++)
            bytes[i] = argumentsFrame(0, fragments.get(i), i == fragments.size() - 1);
        return bytes;
    }
}
