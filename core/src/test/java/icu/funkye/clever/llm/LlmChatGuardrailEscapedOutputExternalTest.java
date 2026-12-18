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
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.MONITOR;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #456: external OUTPUT inspection must see a forbidden word hidden behind JSON string escapes inside a
 * tool call's arguments. The analyzer is a real loopback HTTP service that records every text it is asked to
 * classify, so the test also shows exactly what is sent: the arguments as they stand and, only when they carry
 * an escape, the same value once more with the escapes resolved.
 */
class LlmChatGuardrailEscapedOutputExternalTest {

    /** The arguments value as it stands after the outer JSON is parsed: a JSON document with an escaped word. */
    private static String rawArguments(String word) {
        return arguments(escaped(word));
    }

    private static GatewayResponse streamed(String arguments) {
        int cut = arguments.length() / 2;
        return stream(
                argumentsFrame(0, arguments.substring(0, cut), false),
                argumentsFrame(0, arguments.substring(cut), true));
    }

    // ------------------------------------------------------------------ enforce

    @Test
    void enforceBlocksTheHiddenWordAndTheAnalyzerReceivesTheResolvedArguments() throws Exception {
        try (var fixture = new Analyzer()) {
            assertBlocked(() -> fixture.engine.inspectOutput(
                    null,
                    fixture.config(ENFORCE),
                    null,
                    toolCall(rawArguments(WORD)),
                    false,
                    deadline(),
                    RequestAbortSignal.NONE));
            assertThat(fixture.requests).containsExactly("{\"q\":\"" + WORD + "\"}");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    @Test
    void enforceBlocksTheHiddenWordInAStreamedToolCall() throws Exception {
        try (var fixture = new Analyzer()) {
            var sink = new Sink();
            fixture
                    .engine
                    .inspectOutput(
                            null,
                            fixture.config(ENFORCE),
                            null,
                            streamed(rawArguments(WORD)),
                            false,
                            deadline(),
                            RequestAbortSignal.NONE)
                    .response()
                    .stream()
                    .produce(sink);
            assertThat(sink.frames)
                    .singleElement()
                    .asString()
                    .contains("guardrail_blocked")
                    .doesNotContain("tool_calls", WORD, "[DONE]");
            assertThat(fixture.requests).containsExactly("{\"q\":\"" + WORD + "\"}");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, ENFORCE, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    // ------------------------------------------------------------------ monitor

    @Test
    void monitorRecordsTheHiddenWordAndDeliversTheBufferedResponseUnchanged() throws Exception {
        try (var fixture = new Analyzer()) {
            var provider = toolCall(rawArguments(WORD));
            var output = fixture.engine.inspectOutput(
                    null, fixture.config(MONITOR), null, provider, false, deadline(), RequestAbortSignal.NONE);
            assertThat(output.response()).isSameAs(provider);
            // A monitored hit is delivered as it stands, but the response is not offered for reuse.
            assertThat(output.reusable()).isFalse();
            assertThat(fixture.requests).containsExactly("{\"q\":\"" + WORD + "\"}");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    @Test
    void monitorRecordsTheHiddenWordAndDeliversTheStreamUnchanged() throws Exception {
        try (var fixture = new Analyzer()) {
            var sink = new Sink();
            fixture
                    .engine
                    .inspectOutput(
                            null,
                            fixture.config(MONITOR),
                            null,
                            streamed(rawArguments(WORD)),
                            false,
                            deadline(),
                            RequestAbortSignal.NONE)
                    .response()
                    .stream()
                    .produce(sink);
            // Every frame is delivered as it stands: joined, the argument deltas are the raw text and nothing more.
            assertThat(sink.frames).hasSize(3);
            var delivered = new StringBuilder();
            for (var frame : sink.frames.subList(0, 2)) {
                var delta =
                        OpenAiChatJson.object(frame.substring("data: ".length()).getBytes(StandardCharsets.UTF_8));
                assertThat(delta).isNotNull();
                delivered.append(delta.at("/choices/0/delta/tool_calls/0/function/arguments")
                        .asString());
            }
            assertThat(delivered.toString()).isEqualTo(rawArguments(WORD));
            assertThat(sink.frames.get(2)).isEqualTo("data: [DONE]\n\n");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    // ------------------------------------------------------------- no escape sent

    @Test
    void argumentsWithoutAnEscapeAreSentOnce() throws Exception {
        try (var fixture = new Analyzer()) {
            // The plain word is still found, and nothing is added next to the arguments.
            assertBlocked(() -> fixture.engine.inspectOutput(
                    null,
                    fixture.config(ENFORCE),
                    null,
                    toolCall("{\"q\":\"" + WORD + "\"}"),
                    false,
                    deadline(),
                    RequestAbortSignal.NONE));
            assertThat(fixture.requests).containsExactly("{\"q\":\"" + WORD + "\"}");
        }
    }

    @Test
    void aHarmlessHiddenWordIsNotAMatch() throws Exception {
        try (var fixture = new Analyzer()) {
            var provider = toolCall(rawArguments("HARMLESS"));
            var output = fixture.engine.inspectOutput(
                    null, fixture.config(ENFORCE), null, provider, false, deadline(), RequestAbortSignal.NONE);
            assertThat(output.response()).isSameAs(provider);
            assertThat(fixture.events).isEmpty();
        }
    }

    // ------------------------------------------------- monitor while streaming

    @Test
    void aMonitoredStreamWithALocalRuleAlsoGoesToTheAnalyzerAndIsDelivered() throws Exception {
        // A monitored local rule makes the stream pass frame by frame; at its end the held text goes to the
        // analyzer, once per field, with the arguments resolved.
        try (var fixture = new Analyzer()) {
            var sink = new Sink();
            fixture
                    .engine
                    .inspectOutput(
                            new LlmChatGuardrails.Policy(
                                    MONITOR, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, "unrelated"))),
                            fixture.config(MONITOR),
                            null,
                            streamed(rawArguments(WORD)),
                            false,
                            deadline(),
                            RequestAbortSignal.NONE)
                    .response()
                    .stream()
                    .produce(sink);
            assertThat(sink.frames).hasSize(3);
            assertThat(fixture.requests).containsExactly("{\"q\":\"" + WORD + "\"}");
            assertThat(fixture.events)
                    .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
        }
    }

    @Test
    void monitorRecordsTheHiddenWordForALocalRuleWhileStreaming() throws Exception {
        // A monitored stream is inspected as it passes, without holding the frames, so this is a separate path.
        var localEvents = new CopyOnWriteArrayList<LlmChatGuardrails.Event>();
        var sink = new Sink();
        new LlmChatGuardrails(localEvents::add)
                        .inspectOutput(
                                new LlmChatGuardrails.Policy(
                                        MONITOR, List.of(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, WORD))),
                                streamed(rawArguments(WORD)))
                        .response()
                        .stream()
                        .produce(sink);
        assertThat(sink.frames).hasSize(3);
        assertThat(localEvents)
                .containsExactly(new LlmChatGuardrails.Event(OUTPUT, MONITOR, LlmChatGuardrails.Outcome.BLOCK));
    }

    @Test
    void aMonitoredStreamWithoutAnyTextIsNotSentToTheAnalyzer() throws Exception {
        // A stream that carries no content and no arguments has nothing to inspect: the analyzer is not called.
        try (var fixture = new Analyzer()) {
            var empty = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
            empty.putArray("choices")
                    .addObject()
                    .put("index", 0)
                    .put("finish_reason", "stop")
                    .putObject("delta");
            var sink = new Sink();
            fixture
                    .engine
                    .inspectOutput(
                            null,
                            fixture.config(MONITOR),
                            null,
                            stream(OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(empty))),
                            false,
                            deadline(),
                            RequestAbortSignal.NONE)
                    .response()
                    .stream()
                    .produce(sink);
            assertThat(sink.frames).hasSize(2);
            assertThat(fixture.requests).isEmpty();
            assertThat(fixture.events).isEmpty();
        }
    }

    /** A presidio-style analyzer reporting a span whenever {@link #WORD} appears in the text it receives. */
    private static final class Analyzer implements AutoCloseable {
        private final HttpServer server;
        private final ApacheLlmTransport transport = new ApacheLlmTransport(2, Duration.ofSeconds(2));
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<LlmChatGuardrails.Event> events = new CopyOnWriteArrayList<>();
        private final LlmChatGuardrails engine;

        private Analyzer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/analyze", exchange -> {
                try (exchange) {
                    var node = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                    String text = node == null ? "" : node.path("text").stringValue();
                    requests.add(text);
                    String body = text.contains(WORD)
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

        private LlmExternalChatInspector.Config config(LlmChatGuardrails.Mode mode) {
            return new LlmExternalChatInspector.Config(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/analyze",
                    OUTPUT,
                    mode,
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
