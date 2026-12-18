package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static icu.funkye.clever.llm.EscapedArguments.BS;
import static icu.funkye.clever.llm.EscapedArguments.Sink;
import static icu.funkye.clever.llm.EscapedArguments.WORD;
import static icu.funkye.clever.llm.EscapedArguments.argumentsFrame;
import static icu.funkye.clever.llm.EscapedArguments.assertRefused;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.stream;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #456: a streamed tool call whose arguments arrive in several frames. The word may start as ordinary
 * text in an early frame and continue behind JSON string escapes in a later one, an escape may itself straddle
 * two frames, and several tool calls may interleave. Frames are never held in monitor mode, so the word has to
 * be found as the frames pass; in enforce mode the frames are held and inspected whole.
 */
class LlmChatGuardrailEscapedOutputSplitTest {

    private static LlmChatGuardrails.Policy policy(LlmChatGuardrails.Mode mode, LlmChatGuardrails.Rule rule) {
        return new LlmChatGuardrails.Policy(mode, List.of(rule));
    }

    /** Produce the stream and return the frames the caller received. */
    private static List<String> deliver(LlmChatGuardrails.Output inspected) throws Exception {
        var sink = new Sink();
        inspected.response().stream().produce(sink);
        return sink.frames;
    }

    // ---------------------------------------------- plain text first, escapes later

    /** "FORBID" as ordinary text, then "DENWORD" behind escapes, both for the same tool call. */
    private static byte[][] plainThenEscaped() {
        String all = escaped(WORD);
        return new byte[][] {
            argumentsFrame(0, "{\"q\":\"FORBID", false),
            argumentsFrame(0, all.substring(6 * "FORBID".length()) + "\"}", true)
        };
    }

    @Test
    void enforceBlocksAWordThatStartsAsPlainTextAndContinuesBehindEscapes() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        // The frames are held, so the caller receives the refusal and no part of the arguments.
        assertRefused(new LlmChatGuardrails(events::add)
                .inspectOutput(
                        policy(ENFORCE, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), stream(plainThenEscaped())));
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void monitorRecordsAWordThatStartsAsPlainTextAndContinuesBehindEscapesAndDeliversEveryFrame() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var frames = deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(
                        policy(MONITOR, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), stream(plainThenEscaped())));
        // Monitored frames are delivered as they stand: two argument frames and the end marker.
        assertThat(frames).hasSize(3);
        assertThat(frames.get(0)).contains("FORBID");
        String doubled = escaped("DENWORD").replace(String.valueOf(BS), String.valueOf(BS) + BS);
        assertThat(frames.get(1)).contains(doubled, "finish_reason\":\"tool_calls");
        assertThat(frames.get(2)).isEqualTo("data: [DONE]\n\n");
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    // ------------------------------------------------ an escape across two frames

    /** Every escape of the word, cut between two frames in the middle of an escape sequence. */
    private static byte[][] escapeAcrossFrames() {
        String all = "{\"q\":\"" + escaped(WORD) + "\"}";
        // The cut leaves the first escape of the word without its last two digits in the first frame.
        int cut = "{\"q\":\"".length() + 4;
        return new byte[][] {
            argumentsFrame(0, all.substring(0, cut), false), argumentsFrame(0, all.substring(cut), true)
        };
    }

    @Test
    void monitorRecordsAWordWhoseEscapeStraddlesTwoFrames() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(
                        policy(MONITOR, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)),
                        stream(escapeAcrossFrames())));
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void enforceBlocksAWordWhoseEscapeStraddlesTwoFrames() throws Exception {
        assertRefused(new LlmChatGuardrails(event -> {})
                .inspectOutput(
                        policy(ENFORCE, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)),
                        stream(escapeAcrossFrames())));
    }

    // ------------------------------------------------------ interleaved tool calls

    /** Two tool calls whose fragments alternate; neither one's arguments contain the word. */
    private static byte[][] interleaved() {
        return new byte[][] {
            argumentsFrame(0, "{\"a\":\"" + escaped(WORD.substring(0, 7)) + "\"", false),
            argumentsFrame(1, "{\"b\":\"" + escaped(WORD.substring(7)) + "\"", false),
            argumentsFrame(0, "}", false),
            argumentsFrame(1, "}", true)
        };
    }

    @Test
    void interleavedToolCallsAreNeverJoinedInMonitorMode() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var frames = deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(
                        policy(MONITOR, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), stream(interleaved())));
        assertThat(frames).hasSize(5);
        assertThat(events).isEmpty();
    }

    @Test
    void interleavedToolCallsAreNeverJoinedInEnforceMode() throws Exception {
        var frames = deliver(new LlmChatGuardrails(event -> {})
                .inspectOutput(
                        policy(ENFORCE, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), stream(interleaved())));
        assertThat(frames).hasSize(5);
    }

    @Test
    void interleavedToolCallsAreNeverJoinedInBufferedOutput() {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var choice = body.putArray("choices").addObject().put("index", 0).put("finish_reason", "tool_calls");
        var message = choice.putObject("message").put("role", "assistant");
        message.putNull("content");
        for (var part : List.of(escaped(WORD.substring(0, 7)), escaped(WORD.substring(7)))) {
            message.putArray("tool_calls")
                    .addObject()
                    .put("id", "call")
                    .put("type", "function")
                    .putObject("function")
                    .put("name", "lookup")
                    .put("arguments", "{\"q\":\"" + part + "\"}");
        }
        var provider = GatewayResponse.json(200, body.toString());
        var output = new LlmChatGuardrails(event -> {})
                .inspectOutput(policy(ENFORCE, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), provider);
        assertThat(output.response()).isSameAs(provider);
    }

    // ----------------------------------------------------------------- regex rule

    @Test
    void monitorRecordsAHiddenWordForARegularExpression() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(
                        policy(
                                MONITOR,
                                new LlmChatGuardrails.Rule(
                                        OUTPUT,
                                        BLOCK,
                                        null,
                                        null,
                                        true,
                                        com.google.re2j.Pattern.compile("FORBIDDEN[A-Z]+"))),
                        stream(escapeAcrossFrames())));
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    // ---------------------------------------------------------------------- bounds

    /** A frame carrying ordinary assistant text. */
    private static byte[] contentFrame(String content, boolean terminal) {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        if (terminal) choice.put("finish_reason", "stop");
        else choice.putNull("finish_reason");
        choice.putObject("delta").put("content", content);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
    }

    @Test
    void aLiteralRuleAloneDoesNotHoldOrdinaryTextSoALongAnswerPasses() throws Exception {
        // Nothing is held for a literal rule alone: an answer far beyond the held-text limit is delivered whole
        // and nothing is reported, exactly as for a stream without a guardrail.
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var response = GatewayResponse.stream(200, EscapedArguments.STREAM_HEADERS, out -> {
            String part = "safe ".repeat(2000);
            for (int i = 0; i < 20; i++) out.write(contentFrame(part, false));
            out.write(contentFrame("end", true));
            out.write(OpenAiStreamChunks.DONE);
        });
        var frames = deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(policy(MONITOR, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), response));
        assertThat(frames).hasSize(22);
        assertThat(String.join("", frames).split("safe", -1)).hasSize(40_001);
        assertThat(events).isEmpty();
    }

    @Test
    void aLiteralRuleAloneDoesNotHoldToolArgumentsSoALongToolCallPasses() throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var response = GatewayResponse.stream(200, EscapedArguments.STREAM_HEADERS, out -> {
            for (int i = 0; i < 20; i++) out.write(argumentsFrame(0, "a".repeat(1000), false));
            out.write(argumentsFrame(0, "end", true));
            out.write(OpenAiStreamChunks.DONE);
        });
        var frames = deliver(new LlmChatGuardrails(events::add)
                .inspectOutput(policy(MONITOR, new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD)), response));
        assertThat(frames).hasSize(22);
        assertThat(events).isEmpty();
    }

    @Test
    void heldTextOverflowIsStillReportedWhenTheTextIsHeld() throws Exception {
        // A regular expression makes the text be held, and the held-text limit is unchanged by escapes.
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var response = GatewayResponse.stream(200, EscapedArguments.STREAM_HEADERS, out -> {
            out.write(argumentsFrame(0, escaped("a").repeat(LlmExternalChatInspector.MAX_TEXT_UNITS / 6 + 1), false));
            out.write(argumentsFrame(0, "end", true));
            out.write(OpenAiStreamChunks.DONE);
        });
        new LlmChatGuardrails(events::add)
                        .inspectOutput(
                                policy(
                                        MONITOR,
                                        new LlmChatGuardrails.Rule(
                                                OUTPUT,
                                                BLOCK,
                                                null,
                                                null,
                                                true,
                                                com.google.re2j.Pattern.compile("FORBIDDEN[A-Z]+"))),
                                response)
                        .response()
                        .stream()
                        .produce(new Sink());
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.ERROR));
    }
}
