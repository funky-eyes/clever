package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static icu.funkye.clever.llm.EscapedArguments.Sink;
import static icu.funkye.clever.llm.EscapedArguments.WORD;
import static icu.funkye.clever.llm.EscapedArguments.arguments;
import static icu.funkye.clever.llm.EscapedArguments.argumentsFrame;
import static icu.funkye.clever.llm.EscapedArguments.assertBlocked;
import static icu.funkye.clever.llm.EscapedArguments.deadline;
import static icu.funkye.clever.llm.EscapedArguments.escaped;
import static icu.funkye.clever.llm.EscapedArguments.stream;
import static icu.funkye.clever.llm.EscapedArguments.toolCall;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Action.REDACT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #456: output guardrails must see a forbidden word that is hidden behind JSON string escapes inside a
 * tool call's arguments (the arguments field is itself a JSON string, so a second layer of escaping can hide a
 * word from the raw-text scan). These tests pin buffered and streamed behaviour across the policy surfaces.
 *
 * <p>Escape text is built from character codes: a literal backslash-u sequence may not appear in Java source
 * because the compiler resolves it before the test runs.
 */
class LlmChatGuardrailToolArgumentsOutputTest {

    private final ArrayList<LlmChatGuardrails.Event> events = new ArrayList<>();
    private final LlmChatGuardrails guardrails = new LlmChatGuardrails(events::add);

    // ---------------------------------------------------------------- helpers

    /** A buffered chat.completion whose single tool call carries {@code arguments}. */
    private static GatewayResponse bufferedToolCall(String id, String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var message = body.putArray("choices")
                .addObject()
                .put("finish_reason", "tool_calls")
                .put("index", 0)
                .putObject("message");
        message.put("role", "assistant").putNull("content");
        message.putArray("tool_calls")
                .addObject()
                .put("id", id)
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        return GatewayResponse.json(200, body.toString());
    }

    private static byte[] contentChunk(String content, boolean terminal) {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        if (terminal) choice.put("finish_reason", "stop");
        else choice.putNull("finish_reason");
        choice.putObject("delta").put("content", content);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
    }

    private static LlmChatGuardrails.Event event(LlmChatGuardrails.Mode mode, LlmChatGuardrails.Outcome outcome) {
        return new LlmChatGuardrails.Event(OUTPUT, mode, outcome);
    }

    private static LlmChatGuardrails.Policy policy(
            LlmChatGuardrails.Mode mode, LlmChatGuardrails.Action action, String literal) {
        return new LlmChatGuardrails.Policy(mode, List.of(new LlmChatGuardrails.Rule(OUTPUT, action, literal)));
    }

    // ------------------------------------------------------- #1 buffered output

    @Test
    void bufferedOutputBlocksWordHiddenBehindUnicodeEscapesInToolArguments() {
        var escapedBody = escaped(WORD);
        // Sanity: the raw arguments really do not contain the word, only escapes do.
        var rawArguments = arguments(escapedBody);
        assertThat(rawArguments).doesNotContain(WORD);
        assertThat(LlmChatGuardrails.decodedJsonString(rawArguments)).contains(WORD);
        assertBlocked(() -> guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), toolCall(rawArguments)));
        assertThat(events).containsExactly(event(ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void bufferedOutputStillBlocksPlainWordInToolArguments() {
        assertBlocked(() -> guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), toolCall(arguments(WORD))));
    }

    @Test
    void bufferedOutputIgnoresWordInToolCallIdentityOnly() {
        var provider = bufferedToolCall(WORD, "{}");
        var output = guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider);
        assertThat(output.response()).isSameAs(provider);
        assertThat(output.reusable()).isTrue();
        assertThat(events).isEmpty();
    }

    @Test
    void bufferedOutputPassesHarmlessToolArguments() {
        var provider = toolCall(arguments("HARMLESSVALUE"));
        var output = guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider);
        assertThat(output.response()).isSameAs(provider);
        assertThat(events).isEmpty();
    }

    // ------------------------------------------------------- #2 streamed output

    @Test
    void streamedOutputBlocksEscapedWordBeforeAnyArgumentFragmentIsDelivered() throws Exception {
        String raw = arguments(escaped(WORD));
        // Split the escaped body across three argument-delta frames; reassembled it decodes to the word.
        int cut1 = raw.length() / 3;
        int cut2 = 2 * raw.length() / 3;
        var sink = new Sink();
        var provider = stream(
                argumentsFrame(0, raw.substring(0, cut1), false),
                argumentsFrame(0, raw.substring(cut1, cut2), false),
                argumentsFrame(0, raw.substring(cut2), true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("tool_calls", "[DONE]");
        assertThat(events).containsExactly(event(ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    // ---------------------------------------- #3 multiple concurrent tool calls

    @Test
    void streamedOutputDoesNotMatchAcrossSeparateToolCallIndexes() throws Exception {
        // "FORBIDDEN" lives in call 0, "WORD" in call 1: concatenating different calls would forge the word.
        var sink = new Sink();
        var provider = stream(argumentsFrame(0, "FORBIDDEN", false), argumentsFrame(1, "WORD", true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(String.join("", sink.frames))
                .doesNotContain("guardrail_blocked")
                .contains("FORBIDDEN")
                .contains("WORD");
        assertThat(sink.frames).hasSize(3);
        assertThat(events).isEmpty();
    }

    @Test
    void streamedOutputBlocksWordWithinOneCallWhileOtherCallsInterleave() throws Exception {
        var sink = new Sink();
        var provider = stream(
                argumentsFrame(0, "FORB", false),
                argumentsFrame(1, "unrelated", false),
                argumentsFrame(0, "IDDENWORD", false),
                argumentsFrame(1, "tail", true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("FORB", "IDDEN", "unrelated");
    }

    // ------------------------------------------------------------ #4 split Unicode

    @Test
    void streamedOutputBlocksEscapedSurrogatePairSplitAcrossFrames() throws Exception {
        // "A" + U+1F600 + "B"; the emoji is the surrogate pair D83D DE00, escaped and split between frames.
        var emoji = new String(Character.toChars(0x1F600));
        String word = "A" + emoji + "B";
        String raw = arguments("A" + escaped(emoji) + "B");
        int boundary = raw.indexOf(escaped(String.valueOf(Character.lowSurrogate(0x1F600))));
        assertThat(boundary).isGreaterThan(0);
        var sink = new Sink();
        var provider = stream(
                argumentsFrame(0, raw.substring(0, boundary), false), argumentsFrame(0, raw.substring(boundary), true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, word), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("tool_calls");
    }

    // -------------------------------------------------- #5 external policy surface

    @Test
    void externalInspectionBlocksAPlainToolArgumentWordAndSeesTheRawText() throws Exception {
        try (var fixture = new Analyzer("secret")) {
            // Buffered: the analyzer sees the raw arguments text and reports a span over it.
            var buffered = toolCall(arguments("secret"));
            assertBlocked(() -> fixture.engine.inspectOutput(
                    null, fixture.config(), null, buffered, false, deadline(), RequestAbortSignal.NONE));
            assertThat(fixture.requests).contains(arguments("secret"));

            // Streamed: the assembled raw argument text is still inspected as one field.
            fixture.requests.clear();
            var sink = new Sink();
            var provider = stream(argumentsFrame(0, "{\"q\":\"sec", false), argumentsFrame(0, "ret\"}", true));
            fixture
                    .engine
                    .inspectOutput(null, fixture.config(), null, provider, false, deadline(), RequestAbortSignal.NONE)
                    .response()
                    .stream()
                    .produce(sink);
            assertThat(sink.frames)
                    .singleElement()
                    .asString()
                    .contains("guardrail_blocked")
                    .doesNotContain("tool_calls", "sec", "ret");
            assertThat(fixture.requests).containsExactly(arguments("secret"));
        }
    }

    // ------------------------------------------- #6 monitor vs enforce + audit

    @Test
    void monitorRecordsHitAndDeliversStreamUnchangedWhileEnforceBlocks() throws Exception {
        var monitorSink = new Sink();
        var provider = stream(argumentsFrame(0, "sec", false), argumentsFrame(0, "ret", true));
        guardrails.inspectOutput(policy(MONITOR, BLOCK, "secret"), provider).response().stream()
                .produce(monitorSink);
        assertThat(monitorSink.frames).hasSize(3);
        assertThat(String.join("", monitorSink.frames)).contains("sec", "ret", "[DONE]");
        assertThat(events).containsExactly(event(MONITOR, LlmChatGuardrails.Outcome.BLOCK));

        events.clear();
        var enforceSink = new Sink();
        var enforced = stream(argumentsFrame(0, "sec", false), argumentsFrame(0, "ret", true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, "secret"), enforced).response().stream()
                .produce(enforceSink);
        assertThat(enforceSink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("sec", "ret", "[DONE]");
        assertThat(events).containsExactly(event(ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    // ------------------------------------------------- #7 structured redaction

    @Test
    void redactOnStructuredToolArgumentsFailsClosed() {
        // A redact action cannot rewrite a structured arguments field in place, so it is refused.
        assertBlocked(() -> guardrails.inspectOutput(policy(ENFORCE, REDACT, WORD), toolCall(arguments(WORD))));
    }

    @Test
    void redactOfOrdinaryContentKeepsToolIdentityAndValidJson() {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var message = body.putArray("choices")
                .addObject()
                .put("finish_reason", "tool_calls")
                .put("index", 0)
                .putObject("message");
        message.put("role", "assistant").put("content", "hello secret world");
        message.putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", "{}");
        var provider = GatewayResponse.json(200, body.toString());

        var output = guardrails.inspectOutput(policy(ENFORCE, REDACT, "secret"), provider);
        var result = OpenAiChatJson.object(output.response().body());
        // The JSON is still well formed and every key survives.
        assertThat(result).isNotNull();
        var messageOut = result.at("/choices/0/message");
        assertThat(messageOut.path("content").stringValue()).isEqualTo("hello [REDACTED] world");
        assertThat(messageOut.at("/tool_calls/0/id").stringValue()).isEqualTo("call_1");
        assertThat(messageOut.at("/tool_calls/0/function/name").stringValue()).isEqualTo("lookup");
        assertThat(messageOut.at("/tool_calls/0/function/arguments").stringValue())
                .isEqualTo("{}");
        assertThat(messageOut.at("/tool_calls/0/type").stringValue()).isEqualTo("function");
    }

    // --------------------------------------------------- #8 invalid shapes/limits

    @Test
    void streamedNonStringToolArgumentsFailClosedWithoutPartialDelivery() throws Exception {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0).putNull("finish_reason");
        choice.putObject("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .putObject("function")
                .put("arguments", 5);
        var malformed = OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
        var sink = new Sink();
        var provider = stream(malformed, contentChunk("safe", true));
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("tool_calls", "safe", "[DONE]");
    }

    @Test
    void streamedToolArgumentsBeyondHeldBytesFailClosed() throws Exception {
        var sink = new Sink();
        var frames = new byte[20][];
        for (int i = 0; i < frames.length; i++) frames[i] = argumentsFrame(0, "a".repeat(60_000), false);
        var provider = stream(frames);
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_unavailable")
                .doesNotContain("aaaa", "[DONE]");
    }

    // ---------------------------------------- #10 scoped binding (deployment)

    @Test
    void scopedDeploymentRuleAlsoSeesEscapedToolArgumentWord() throws Exception {
        var definitions = LlmGuardrailBindings.parse(
                        """
                {"definitions":[{"id":"rule","local":{"mode":"enforce","rules":[
                  {"direction":"output","action":"block","literal":"%s"}]}}],
                 "bindings":[{"guardrail_id":"rule","scope":"deployment"}]}
                """
                                .formatted(WORD))
                .resolve("model", "team", "caller", List.of());
        var scope = new LlmChatGuardrails.Scope(definitions, null, null);
        var provider = toolCall(arguments(escaped(WORD)));
        assertBlocked(() -> guardrails.inspectOutput(
                null, null, null, provider, false, 0, RequestAbortSignal.NONE, () -> {}, scope));
        assertThat(events).containsExactly(event(ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
    }

    // ------------------------------------------------------ #9 non-tool unchanged

    @Test
    void nonToolBufferedOutputPassesThroughUnchanged() {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        body.putArray("choices")
                .addObject()
                .put("finish_reason", "stop")
                .put("index", 0)
                .putObject("message")
                .put("role", "assistant")
                .put("content", "an ordinary answer");
        var provider = GatewayResponse.json(200, body.toString());
        var output = guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider);
        assertThat(output.response()).isSameAs(provider);
        assertThat(output.reusable()).isTrue();
        assertThat(events).isEmpty();
    }

    @Test
    void nonToolStreamedOutputPassesThroughUnchangedByteForByte() throws Exception {
        var first = contentChunk("hello", false);
        var second = contentChunk(" world", true);
        var sink = new Sink();
        var provider = stream(first, second);
        guardrails.inspectOutput(policy(ENFORCE, BLOCK, WORD), provider).response().stream()
                .produce(sink);
        assertThat(sink.frames)
                .containsExactly(
                        new String(first, StandardCharsets.UTF_8),
                        new String(second, StandardCharsets.UTF_8),
                        "data: [DONE]\n\n");
        assertThat(events).isEmpty();
    }

    /** A presidio-style analyzer that reports a span covering {@code flagged} whenever it appears in the text. */
    private static final class Analyzer implements AutoCloseable {
        private final HttpServer server;
        private final ApacheLlmTransport transport = new ApacheLlmTransport(2, Duration.ofSeconds(2));
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<LlmChatGuardrails.Event> events = new CopyOnWriteArrayList<>();
        private final LlmChatGuardrails engine;
        private final String flagged;

        private Analyzer(String flagged) throws IOException {
            this.flagged = flagged;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/analyze", exchange -> {
                try (exchange) {
                    var node = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                    String text = node == null ? "" : node.path("text").stringValue();
                    requests.add(text);
                    String body = text.contains(flagged)
                            ? "[{\"entity_type\":\"EMAIL_ADDRESS\",\"score\":1.0,\"start\":0,\"end\":1}]"
                            : "[]";
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            engine = new LlmChatGuardrails(
                    new LlmExternalChatInspector(transport, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                    events::add);
        }

        private LlmExternalChatInspector.Config config() {
            return new LlmExternalChatInspector.Config(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/analyze",
                    OUTPUT,
                    ENFORCE,
                    BLOCK,
                    "en",
                    List.of("EMAIL_ADDRESS"),
                    2000);
        }

        @Override
        public void close() {
            server.stop(0);
            transport.close();
        }
    }
}
