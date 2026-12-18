package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static icu.funkye.clever.llm.EscapedArguments.BS;
import static icu.funkye.clever.llm.EscapedArguments.Sink;
import static icu.funkye.clever.llm.EscapedArguments.WORD;
import static icu.funkye.clever.llm.EscapedArguments.argumentStream;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of #456: a monitored stream is matched as the frames pass, so the audit result of a literal rule on
 * tool arguments must not depend on where the provider cut the frames. The arguments are scanned once as they
 * stand and once more with JSON string escapes resolved, and that second scan must read every escape exactly
 * once whatever the framing.
 */
class LlmChatGuardrailEscapedFramingTest {

    /** Every way of cutting {@code arguments} into two frames, plus one frame and one frame per character. */
    private static List<String[]> framings(String arguments) {
        var result = new ArrayList<String[]>();
        result.add(new String[] {arguments});
        for (int cut = 1; cut < arguments.length(); cut++)
            result.add(new String[] {arguments.substring(0, cut), arguments.substring(cut)});
        var chars = new String[arguments.length()];
        for (int i = 0; i < chars.length; i++) chars[i] = arguments.substring(i, i + 1);
        result.add(chars);
        return result;
    }

    /** Audit {@code arguments} under every framing and require that each gives exactly {@code expectedEvents}. */
    private void assertSameUnderEveryFraming(String arguments, List<LlmChatGuardrails.Event> expected)
            throws Exception {
        assertSameUnderEveryFraming(arguments, BLOCK, expected);
    }

    private void assertSameUnderEveryFraming(
            String arguments, LlmChatGuardrails.Action action, List<LlmChatGuardrails.Event> expected)
            throws Exception {
        var framings = framings(arguments);
        for (var pieces : framings) {
            var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
            var sink = new Sink();
            new LlmChatGuardrails(events::add)
                            .inspectOutput(
                                    new LlmChatGuardrails.Policy(
                                            MONITOR, List.of(new LlmChatGuardrails.Rule(OUTPUT, action, WORD))),
                                    argumentStream(pieces))
                            .response()
                            .stream()
                            .produce(sink);
            assertThat(events).as("framing %s", List.of(pieces)).containsExactlyElementsOf(expected);
            assertThat(sink.frames)
                    .as("frames delivered for %s", List.of(pieces))
                    .hasSize(pieces.length + 1);
        }
    }

    @Test
    void aHiddenWordIsRecordedOnceUnderEveryFraming() throws Exception {
        assertSameUnderEveryFraming(
                "{\"q\":\"" + escaped(WORD) + "\"}",
                List.of(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK)));
    }

    @Test
    void aRedactRuleRecordsARedactionOnceUnderEveryFraming() throws Exception {
        // A monitored stream is never rewritten, so a redact rule only records; the outcome names its action.
        assertSameUnderEveryFraming(
                "{\"q\":\"" + escaped(WORD) + "\"}",
                LlmChatGuardrails.Action.REDACT,
                List.of(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.REDACT)));
    }

    @Test
    void plainTextThenEscapesIsRecordedOnceUnderEveryFraming() throws Exception {
        String all = escaped(WORD);
        assertSameUnderEveryFraming(
                "{\"q\":\"FORBID" + all.substring(6 * 6) + "\"}",
                List.of(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK)));
    }

    @Test
    void anEscapedBackslashDoesNotTurnIntoAWordUnderAnyFraming() throws Exception {
        // The arguments hold an escaped backslash followed by the ordinary text u0046...: resolved, that is a
        // literal backslash and the letters, never the word.
        assertSameUnderEveryFraming("{\"q\":\"" + BS + BS + "u0046" + "\"}", List.of());
    }

    @Test
    void aWordBehindEscapesNextToAnEscapedBackslashIsStillFound() throws Exception {
        assertSameUnderEveryFraming(
                "{\"q\":\"x" + BS + BS + "y" + escaped(WORD) + "\"}",
                List.of(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK)));
    }

    @Test
    void aLiteralBackslashBeforeAFragmentIsNotReadAsAnEscape() throws Exception {
        // The arguments hold an escaped backslash and then, as ordinary text, the rest of an escape sequence
        // with the word inside it. Resolved once, that is a backslash followed by the letters u0046..., so the
        // word is not there. Cutting the frames between the backslash and the letters must not change that.
        // One escaped backslash, then the escapes of the word with their leading backslashes removed: the
        // characters that follow the backslash are exactly those of one escape sequence.
        String arguments = "{\"q\":\"" + BS + BS + escaped(WORD).substring(1) + "\"}";
        String reference = LlmChatGuardrails.decodedJsonString(arguments);
        assertThat(reference).doesNotContain(WORD);
        assertSameUnderEveryFraming(arguments, List.of());
    }

    @Test
    void anEscapedBackslashCutFromTheLettersAfterItIsNotReadAsAnEscape() throws Exception {
        // Here the backslash that ends the first frame is a real one: the next frame completes the escape that
        // hides the word, and the word must be found.
        String arguments = "{\"q\":\"" + escaped(WORD) + "\"}";
        // A cut after the backslash and the "u" of one escape, which is where the two differ.
        String[] cut = {
            arguments.substring(0, arguments.indexOf(BS + "u") + 2),
            arguments.substring(arguments.indexOf(BS + "u") + 2)
        };
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        new LlmChatGuardrails(events::add)
                        .inspectOutput(
                                new LlmChatGuardrails.Policy(
                                        MONITOR, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD))),
                                argumentStream(cut))
                        .response()
                        .stream()
                        .produce(new Sink());
        assertThat(events)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void anIncompleteEscapeAtTheEndIsNotAWord() throws Exception {
        // The stream ends in the middle of an escape: the fragment stays as written and nothing is recorded.
        assertSameUnderEveryFraming("{\"q\":\"" + escaped("FORBIDDE") + BS + "u004", List.of());
    }

    /** Audit a monitored stream of one tool call with a regular expression, under every framing. */
    private List<LlmChatGuardrails.Event> auditRegex(String expression, String arguments) throws Exception {
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var policy = new LlmChatGuardrails.Policy(
                MONITOR,
                List.of(new LlmChatGuardrails.Rule(
                        OUTPUT, BLOCK, null, null, true, com.google.re2j.Pattern.compile(expression))));
        new LlmChatGuardrails(events::add)
                .inspectOutput(policy, argumentStream(arguments)).response().stream()
                        .produce(new Sink());
        return events;
    }

    @Test
    void aRegularExpressionOnAMonitoredStreamSeesTheArgumentsAsTheyStand() throws Exception {
        // The rule matches the escape as written, which is not there once the escapes are resolved.
        var expected = List.of(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
        assertThat(auditRegex("u004[0-9]", "{\"q\":\"" + escaped(WORD) + "\"}")).containsExactlyElementsOf(expected);
        // And it still sees the resolved word only through the resolved text, which is added for that purpose.
        assertThat(auditRegex("FORBIDDEN[A-Z]+", "{\"q\":\"" + escaped(WORD) + "\"}"))
                .containsExactlyElementsOf(expected);
        assertThat(auditRegex("FORBIDDEN[A-Z]+", "{\"q\":" + WORD + "}")).containsExactlyElementsOf(expected);
    }

    /** Every way of cutting {@code arguments} into {@code cuts + 1} frames at distinct positions. */
    private static List<String[]> multiFramings(String arguments, int cuts) {
        var result = new ArrayList<String[]>();
        int length = arguments.length();
        if (cuts == 1) {
            for (int a = 1; a < length; a++)
                result.add(new String[] {arguments.substring(0, a), arguments.substring(a)});
        } else {
            for (int a = 1; a < length; a++)
                for (int b = a + 1; b < length; b++)
                    result.add(
                            new String[] {arguments.substring(0, a), arguments.substring(a, b), arguments.substring(b)
                            });
        }
        return result;
    }

    /** Audit {@code arguments} with one literal rule under every framing and return the events of each. */
    private static List<List<LlmChatGuardrails.Event>> auditUnderEveryFraming(
            String arguments, String literal, boolean caseSensitive) throws Exception {
        var rule = new LlmChatGuardrails.Rule(OUTPUT, BLOCK, literal, null, caseSensitive, null);
        var framings = new ArrayList<>(framings(arguments));
        framings.addAll(multiFramings(arguments, 1));
        framings.addAll(multiFramings(arguments, 2));
        var result = new ArrayList<List<LlmChatGuardrails.Event>>();
        for (var pieces : framings) {
            var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
            new LlmChatGuardrails(events::add)
                            .inspectOutput(new LlmChatGuardrails.Policy(MONITOR, List.of(rule)), argumentStream(pieces))
                            .response()
                            .stream()
                            .produce(new Sink());
            result.add(events);
        }
        return result;
    }

    /**
     * The arguments hold a JSON object whose "q" is {@code backslashes} backslashes followed by {@code u0041}.
     * Resolved once, an even number of backslashes is that many literal backslashes and the letters "u0041";
     * an odd number leaves one backslash that forms the escape of the letter A.
     */
    private static String backslashRun(int backslashes) {
        return "{\"q\":\"" + BS.repeat(backslashes) + "u0041\"}";
    }

    private static final LlmChatGuardrails.Event MATCH =
            new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK);

    @Test
    void anEvenRunOfBackslashesIsNotAnEscapeUnderEveryFraming() throws Exception {
        String arguments = backslashRun(14);
        assertThat(LlmChatGuardrails.decodedJsonString(arguments))
                .doesNotContain("A")
                .contains("u0041");
        for (int backslashes = 2; backslashes <= 14; backslashes += 2) {
            var audits = auditUnderEveryFraming(backslashRun(backslashes), "A", true);
            for (var events : audits)
                assertThat(events).as("%d backslashes", backslashes).isEmpty();
        }
    }

    @Test
    void anOddRunOfBackslashesIsOneEscapeUnderEveryFraming() throws Exception {
        String arguments = backslashRun(15);
        assertThat(LlmChatGuardrails.decodedJsonString(arguments)).contains("A");
        for (int backslashes = 1; backslashes <= 15; backslashes += 2) {
            var audits = auditUnderEveryFraming(backslashRun(backslashes), "A", true);
            for (var events : audits)
                assertThat(events).as("%d backslashes", backslashes).containsExactly(MATCH);
        }
    }

    @Test
    void theSameHoldsForACaseInsensitiveRule() throws Exception {
        for (var events : auditUnderEveryFraming(backslashRun(14), "a", false))
            assertThat(events).isEmpty();
        for (var events : auditUnderEveryFraming(backslashRun(15), "a", false))
            assertThat(events).containsExactly(MATCH);
    }

    @Test
    void theCutTheReviewNamedReportsTheEvenRunFalsely() throws Exception {
        // One frame up to and including the "u", then "0041" and the closing characters.
        String arguments = backslashRun(14);
        int cut = arguments.indexOf('u') + 1;
        var events = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        new LlmChatGuardrails(events::add)
                        .inspectOutput(
                                new LlmChatGuardrails.Policy(
                                        MONITOR,
                                        List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, "A", null, true, null))),
                                argumentStream(arguments.substring(0, cut), arguments.substring(cut)))
                        .response()
                        .stream()
                        .produce(new Sink());
        assertThat(events).isEmpty();
    }
}
