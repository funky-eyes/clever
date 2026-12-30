package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class OpenAiStreamTest {
    private static final String DELTA =
            """
            {"id":"r","object":"chat.completion.chunk","created":1,"model":"private","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}
            """
                    .strip();
    private static final String FINISH = DELTA.replace("null", "\"stop\"");
    private static final String USAGE =
            """
            {"id":"r","object":"chat.completion.chunk","created":1,"model":"private","choices":[],"usage":{"prompt_tokens":2,"completion_tokens":4,"total_tokens":6}}
            """
                    .strip();

    @Test
    void handlesEverySplitIncludingUtf8AndLineTerminators() {
        for (var ending : List.of("\r", "\n", "\r\n")) {
            String middle = DELTA.replace(",\"choices\"", ",%sdata: \"choices\"".formatted(ending));
            var raw = bytes(":heartbeat" + ending + ending + "data: " + middle + ending + ending + "data:[DONE]"
                    + ending + ending);
            for (int split = 0; split <= raw.length; split++) {
                var decoder = new OpenAiSseDecoder(2048);
                var events = new java.util.ArrayList<String>();
                for (ByteBuffer part :
                        List.of(ByteBuffer.wrap(raw, 0, split), ByteBuffer.wrap(raw, split, raw.length - split))) {
                    while (part.hasRemaining()) {
                        byte[] event = decoder.next(part);
                        if (event != null) events.add(new String(event, StandardCharsets.UTF_8));
                    }
                }
                assertThat(events).containsExactly(DELTA.replace(",\"choices\"", ",\n\"choices\""), "[DONE]");
            }
        }
        assertThatThrownBy(() -> new OpenAiSseDecoder(16).next(ByteBuffer.wrap(bytes(":1234567890123456789"))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void countsBothBytesOfCrLfWithinAnEvent() {
        byte[] event = bytes(":x\r\n:x\r\n:x\r\ndata: ok\r\n\r\n");
        assertThatThrownBy(() -> new OpenAiSseDecoder(19).next(ByteBuffer.wrap(event)))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void heartbeatReadsDoNotGrantAdditionalCreditWhileWaiting() throws Exception {
        var input = new ApacheLlmTransport.Stream();
        var credit = new AtomicInteger();
        input.updateCapacity(credit::addAndGet);
        int original = credit.get();
        for (int i = 0; i < 2; i++)
            assertThatThrownBy(() -> input.read(System.nanoTime() + 1_000_000))
                    .isInstanceOf(HttpTimeoutException.class);
        input.consume(ByteBuffer.wrap(bytes("event")));
        assertThat(input.read(System.nanoTime() + 1_000_000_000).remaining()).isEqualTo(5);
        assertThat(credit.get()).isEqualTo(original);
        input.cancel();
    }

    @Test
    void accountsOnlyFinalUsageAndValidatesCachedInput() {
        var chunks = new OpenAiStreamChunks("chat", false);
        var delta = OpenAiChatJson.object(bytes(DELTA));
        var report = OpenAiChatJson.object(bytes(USAGE));
        delta.set("usage", report.get("usage"));
        chunks.project(OpenAiChatJson.JSON.writeValueAsBytes(delta));
        assertThat(chunks.counts).isNull();
        chunks.project(bytes(FINISH));
        var usage = (tools.jackson.databind.node.ObjectNode) report.get("usage");
        usage.putObject("prompt_tokens_details")
                .put("cached_tokens", usage.get("prompt_tokens").longValue() + 1);
        assertThatThrownBy(() -> chunks.project(OpenAiChatJson.JSON.writeValueAsBytes(report)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(chunks.counts).isNull();
        usage.putObject("prompt_tokens_details").put("cached_tokens", 0);
        assertThat(chunks.project(OpenAiChatJson.JSON.writeValueAsBytes(report)))
                .isNull();
        assertThat(chunks.counts.cached()).isZero();
    }

    @Test
    void rejectsUndercountedStreamUsage() {
        var chunks = new OpenAiStreamChunks("public", true);
        chunks.project(bytes(DELTA));
        chunks.project(bytes(FINISH));
        // prompt 2 + completion 4 cannot fit in a total of 5.
        assertThatThrownBy(() -> chunks.project(bytes(USAGE.replace("\"total_tokens\":6", "\"total_tokens\":5"))))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(chunks.counts).isNull();
    }

    @Test
    void chatErrorsAreRejectedBeforePublishingChoicesOrUsageButDoNotReplaceAnEarlierReport() {
        for (boolean azure : List.of(true, false)) {
            for (String error : List.of("{\"message\":\"private\"}", "\"private\"", "false")) {
                var chunks = new OpenAiStreamChunks("public", true, null, OpenAiTools.Selection.NONE, azure);
                String mixed = "{\"error\":" + error + ",";
                assertThatThrownBy(() -> chunks.project(bytes(mixed + DELTA.substring(1))))
                        .isInstanceOf(OpenAiApi.Failure.class);
                assertThat(chunks.counts()).isNull();
                chunks.project(bytes("{\"error\":null," + FINISH.substring(1)));
                chunks.project(bytes("{\"error\":null," + USAGE.substring(1)));
                var first = chunks.counts();
                assertThat(first.total()).isEqualTo(6);
                assertThatThrownBy(() -> chunks.project(
                                bytes(mixed + USAGE.substring(1).replace("\"total_tokens\":6", "\"total_tokens\":8"))))
                        .isInstanceOf(OpenAiApi.Failure.class);
                assertThat(chunks.counts()).isEqualTo(first);
            }
        }
    }

    @Test
    void ensembleReportsReachTheRelayAfterDispatchAndDoNotChangeNestedOrLaterChat() throws Exception {
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 5000, null, null, null, false);
        var telemetry = TelemetryTracer.disabled();
        var judge = LlmUsageAttempt.withEnsembleRoute(route, telemetry, "openai", () -> {
            var chat =
                    LlmUsageAttempt.withRoute(route, telemetry, "openai", () -> new OpenAiStreamChunks("chat", true));
            chat.project(bytes(FINISH));
            assertThat(chat.project(bytes(USAGE))).isNull();
            assertThat(chat.donePending()).isFalse();
            assertThat(chat.project(bytes("[DONE]"))).isNotEqualTo(OpenAiStreamChunks.DONE);
            assertThat(chat.donePending()).isTrue();
            return new OpenAiStreamChunks("judge", true);
        });
        assertThat(LlmUsageAttempt.ensemble()).isFalse();
        judge.project(bytes(FINISH));
        assertThat(new String(judge.project(bytes(USAGE)), StandardCharsets.UTF_8))
                .contains("\"total_tokens\":6");
        var corrected = USAGE.replace(
                "\"completion_tokens\":4,\"total_tokens\":6", "\"completion_tokens\":5,\"total_tokens\":7");
        assertThat(new String(judge.project(bytes(corrected)), StandardCharsets.UTF_8))
                .contains("\"total_tokens\":7");
        assertThat(judge.counts().total()).isEqualTo(7);
        assertThat(judge.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
        assertThat(judge.donePending()).isFalse();
    }

    @Test
    void separatesTheLastReportedAggregateWithoutRetainingChoiceContentOrAddingInterimReports() {
        var chunks = new OpenAiStreamChunks("public", true);
        var report = OpenAiChatJson.object(bytes(USAGE)).get("usage");
        var early = OpenAiChatJson.object(bytes(DELTA)).set("usage", report);
        var content = new String(chunks.project(bytes(early.toString())), StandardCharsets.UTF_8);
        assertThat(content).contains("你好").doesNotContain("usage", "total_tokens");
        assertThat(chunks.counts()).isNull();
        var terminal = OpenAiChatJson.object(bytes(FINISH)).set("usage", report);
        assertThat(new String(chunks.project(bytes(terminal.toString())), StandardCharsets.UTF_8))
                .contains("\"finish_reason\":\"stop\"")
                .doesNotContain("total_tokens", "private");
        assertThat(chunks.counts().total()).isEqualTo(6);
        assertThat(chunks.project(bytes(USAGE.replace(
                        "\"completion_tokens\":4,\"total_tokens\":6", "\"completion_tokens\":5,\"total_tokens\":7"))))
                .isNull();
        assertThat(chunks.counts().total()).isEqualTo(7);
        String last = new String(chunks.project(bytes("[DONE]")), StandardCharsets.UTF_8);
        assertThat(last)
                .contains("\"total_tokens\":7", "\"choices\":[]", "\"model\":\"public\"")
                .doesNotContain("你好", "finish_reason", "[DONE]", "private");
        assertThatThrownBy(() -> chunks.project(bytes(USAGE))).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> chunks.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(chunks.counts().total()).isEqualTo(7);
    }

    @Test
    void validatesChunkOrderAndSeparatesAccountingFromCallerProjection() {
        for (boolean show : List.of(true, false)) {
            var chunks = new OpenAiStreamChunks("public", show);
            assertThat(new String(chunks.project(bytes(DELTA)), StandardCharsets.UTF_8))
                    .contains("public", "你好")
                    .doesNotContain("private");
            assertThatThrownBy(() -> chunks.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> chunks.project(bytes(USAGE))).isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> chunks.project(bytes(DELTA.replace("\"r\"", "\"other\""))))
                    .isInstanceOf(OpenAiApi.Failure.class);
            chunks.project(bytes(FINISH));
            assertThat(chunks.project(bytes(USAGE))).isNull();
            assertThat(chunks.counts().total()).isEqualTo(6);
            assertThat(chunks.donePending()).isFalse();
            var frame = chunks.project(bytes("[DONE]"));
            assertThat(chunks.donePending()).isEqualTo(show);
            if (show)
                assertThat(new String(frame, StandardCharsets.UTF_8)).contains("\"total_tokens\":6", "\"choices\":[]");
            else assertThat(frame).isSameAs(OpenAiStreamChunks.DONE);
        }
    }

    @Test
    void defersCapacityUntilBufferedBytesAreReadAndRejectsOversize() throws Exception {
        var input = new ApacheLlmTransport.Stream();
        var credit = new AtomicInteger();
        input.consume(ByteBuffer.wrap(bytes("ok")));
        input.updateCapacity(credit::addAndGet);
        assertThat(credit.get()).isZero();
        assertThat(input.read(System.nanoTime() + 1_000_000_000).remaining()).isEqualTo(2);
        assertThat(credit.get()).isPositive();
        assertThatThrownBy(() -> input.consume(ByteBuffer.allocate(ApacheLlmTransport.MAX_BATCH_BYTES + 1)))
                .isInstanceOf(IOException.class);
        input.cancel();
        assertThatThrownBy(() -> input.read(System.nanoTime() + 1_000_000_000)).isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transfersOnlyFreshChatAndMessagesDataFrames(boolean messages) throws Exception {
        String events = messages
                ? """
                data: {"type":"message_start","message":{"type":"message","id":"msg_1","role":"assistant","model":"private","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":0}}}

                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":3}}

                data: {"type":"message_stop"}

                """
                : "data: " + DELTA + "\n\ndata: " + FINISH + "\n\ndata: [DONE]\n\n";
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var bytes = bytes(events);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(5);
        try (var http = new ApacheLlmTransport(1, timeout);
                var streams = new OpenAiStreams(http, timeout, 4096, new PlatformRuntimeMetrics())) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var response = messages
                    ? streams.openMessages(
                            new ApacheLlmTransport.Request(uri, java.util.Map.of(), new byte[0]),
                            "alias",
                            Set.of(),
                            RequestAbortSignal.NONE,
                            null,
                            System.nanoTime() + timeout.toNanos(),
                            false,
                            false)
                    : open(streams, server, "chat");
            var owned = new ArrayList<byte[]>();
            var borrowed = new ArrayList<byte[]>();
            response.stream().produce(new GatewayStreamSink() {
                @Override
                public void writeOwned(byte[] frame) {
                    owned.add(frame);
                }

                @Override
                public void write(byte[] frame) {
                    borrowed.add(frame);
                }

                @Override
                public boolean isOpen() {
                    return true;
                }
            });
            assertThat(owned).hasSize(2);
            assertThat(owned.getFirst()).isNotSameAs(owned.getLast());
            assertThat(new String(owned.getFirst(), StandardCharsets.UTF_8))
                    .contains(messages ? "event: message_start" : "你好");
            assertThat(new String(owned.getLast(), StandardCharsets.UTF_8))
                    .contains(messages ? "event: message_delta" : "\"finish_reason\":\"stop\"");
            assertThat(borrowed).hasSize(1);
            if (messages)
                assertThat(new String(borrowed.getFirst(), StandardCharsets.UTF_8))
                        .contains("event: message_stop");
            else assertThat(borrowed.getFirst()).isSameAs(OpenAiStreamChunks.DONE);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void distinguishesFirstIdleMissingMarkerAndShutdownAndFinalizesOnce() throws Exception {
        var hold = new CountDownLatch(1);
        var metrics = new PlatformRuntimeMetrics();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var http = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var streams = new OpenAiStreams(
                        http, Duration.ofSeconds(8), Duration.ofMillis(800), Duration.ofMillis(180), 4096, metrics)) {
            server.setExecutor(workers);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var mode = exchange.getRequestURI().getPath();
                    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    if (mode.equals("/first")) {
                        await(hold);
                        return;
                    }
                    exchange.getResponseBody().write(bytes("data: " + DELTA + "\n\n"));
                    exchange.getResponseBody().flush();
                    if (mode.equals("/ok")) {
                        exchange.getResponseBody()
                                .write(bytes("data: " + FINISH + "\n\ndata: " + USAGE + "\n\ndata: [DONE]\n\n"));
                    } else if (mode.equals("/bad-total")) {
                        // A usage total below prompt + completion must not be reported or finished cleanly.
                        exchange.getResponseBody()
                                .write(bytes("data: " + FINISH + "\n\ndata: "
                                        + USAGE.replace("\"total_tokens\":6", "\"total_tokens\":5")
                                        + "\n\ndata: [DONE]\n\n"));
                    } else if (!mode.equals("/cut")) await(hold);
                }
            });
            server.start();
            try {
                assertThatThrownBy(() -> open(streams, server, "first")).isInstanceOf(HttpTimeoutException.class);
                for (var mode : List.of("cut", "idle", "ok", "bad-total")) {
                    var response = open(streams, server, mode);
                    var output = new java.io.ByteArrayOutputStream();
                    response.stream().produce(sink(frame -> {
                        output.writeBytes(frame);
                        if (frame == OpenAiStreamChunks.DONE
                                || new String(frame, StandardCharsets.UTF_8).contains("\"error\""))
                            response.abortStream();
                    }));
                    String text = output.toString(StandardCharsets.UTF_8);
                    if (mode.equals("ok")) assertThat(text).contains("[DONE]").doesNotContain("total_tokens");
                    else if (mode.equals("bad-total")) {
                        // The undercounted usage ends the stream with a terminal error, never with DONE.
                        assertThat(text).contains("upstream_error").doesNotContain("[DONE]", "total_tokens");
                    } else
                        assertThat(text)
                                .contains(mode.equals("cut") ? "upstream_error" : "upstream_timeout")
                                .doesNotContain("[DONE]");
                    response.abortStream();
                }
                var abort = open(streams, server, "abort");
                abort.abortStream();
                abort.abortStream();
                var pending = open(streams, server, "shutdown");
                streams.close();
                pending.abortStream();
                String report = metrics.prometheus();
                for (String outcome : List.of("success", "client_closed", "shutdown"))
                    assertThat(report).contains("clever_llm_streams_total{outcome=\"" + outcome + "\"} 1\n");
                // The cut stream and the undercounted usage stream both fail against the provider.
                assertThat(report)
                        .contains(
                                "clever_llm_streams_total{outcome=\"upstream_error\"} 2\n",
                                "clever_llm_streams_total{outcome=\"timeout\"} 2\n",
                                "clever_llm_stream_reported_tokens_total 6\n");
            } finally {
                hold.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    void overallDeadlineReleasesBlockedDownstreamWriter() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                byte[] events = bytes("data: " + DELTA + "\n\ndata: " + FINISH + "\n\ndata: [DONE]\n\n");
                exchange.sendResponseHeaders(200, events.length);
                exchange.getResponseBody().write(events);
            }
        });
        server.start();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var http = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var streams = new OpenAiStreams(http, Duration.ofMillis(600), 4096, metrics)) {
            var response = open(streams, server, "slow");
            var writes = new AtomicInteger();
            var done = workers.submit(() -> {
                response.stream().produce(sink(chunk -> {
                    writes.incrementAndGet();
                    new CountDownLatch(1).await();
                }));
                return null;
            });
            assertThatThrownBy(() -> done.get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            response.abortStream();
            assertThat(writes.get()).isOne();
            assertThat(metrics.prometheus()).contains("clever_llm_streams_total{outcome=\"timeout\"} 1\n");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void estimatesAcceptedOutputWithoutChangingWireUsage() throws Exception {
        var report = new ConcurrentHashMap<Integer, Settlement>();
        var store = usageStore(report);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                String mode = exchange.getRequestURI().getPath().split("/")[1];
                var events =
                        switch (mode) {
                            case "cut" -> "data: " + DELTA + "\n\n";
                            case "done", "bridge-done" ->
                                "data: " + DELTA + "\n\ndata: " + FINISH.replace("你好", "") + "\n\ndata: [DONE]\n\n";
                            case "bridge-cut" ->
                                "data: " + DELTA + "\n\ndata: " + FINISH.replace("你好", "") + "\n\ndata: " + USAGE
                                        + "\n\n";
                            case "claude-cut" ->
                                """
                        data: {"type":"message_start","message":{"type":"message","role":"assistant","id":"m","model":"vendor","content":[],"usage":{"input_tokens":2,"output_tokens":0}}}

                        data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"你好"}}

                        data: {"type":"content_block_stop","index":0}

                        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}

                        """;
                            default -> null;
                        };
                String wire = events != null
                        ? events
                        : """
                        {"id":"r","object":"chat.completion","model":"private","created":1,"choices":[
                        {"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"你好"}}]%s}
                        """
                                .formatted(
                                        mode.equals("zero")
                                                ? ",\"usage\":{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}"
                                                : "");
                byte[] response = bytes(wire);
                exchange.getResponseHeaders()
                        .add("Content-Type", events != null ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try (var client = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(
                        client, Duration.ofSeconds(3), 4096, 4096, new PlatformRuntimeMetrics(), store)) {
            var body = OpenAiChatJson.request(
                    bytes(
                            """
                    {"model":"public","messages":[{"role":"user","content":"Hello"}]}
                    """));
            var model = new LlmRegistry.Model("id", "team", "public", "provider", "gpt-4o", true, 0);
            var modes = List.of("cut", "done", "json", "zero");
            for (int i = 0; i < modes.size(); i++) {
                var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + modes.get(i));
                boolean stream = i < 2;
                var response = adapter.complete(
                        body.deepCopy().put("stream", stream),
                        model,
                        base,
                        "key",
                        RequestAbortSignal.NONE,
                        new LlmUsageStore.Key("request", i + 1),
                        "caller");
                if (stream) {
                    var output = new java.io.ByteArrayOutputStream();
                    response.stream().produce(sink(output::writeBytes));
                    response.abortStream();
                    assertThat(output.toString(StandardCharsets.UTF_8))
                            .contains("你好")
                            .doesNotContain("total_tokens");
                } else {
                    var usage = OpenAiChatJson.object(response.body()).get("usage");
                    if (i == 2) assertThat(usage).isNull();
                    else assertThat(usage.path("total_tokens").longValue()).isZero();
                }
            }
            var input = OpenAiResponses.request(bytes(
                    """
                    {"model":"public","input":"Hello","stream":true}
                    """));
            var bridges = List.of("bridge-cut", "bridge-done", "claude-cut");
            for (int i = 0; i < bridges.size(); i++) {
                var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + bridges.get(i));
                var response = adapter.respondFromChat(
                        input,
                        model,
                        base,
                        "key",
                        RequestAbortSignal.NONE,
                        new LlmUsageStore.Key("request", i + 5),
                        "caller",
                        adapter.deadline(),
                        i == 2);
                var output = new java.io.ByteArrayOutputStream();
                response.stream().produce(sink(output::writeBytes));
                response.abortStream();
                var wire = output.toString(StandardCharsets.UTF_8);
                assertThat(wire).contains("你好").doesNotContain("total_tokens");
                if (i == 1) assertThat(wire).contains("response.completed").doesNotContain("upstream_error");
                else assertThat(wire).contains("upstream_error").doesNotContain("response.completed");
            }
        } finally {
            server.stop(0);
        }
        var estimate = new LlmUsageStore.Counts(12, 2, null, 14, null, true);
        var exact = new Settlement(LlmStreamOutcome.UPSTREAM_ERROR, new LlmUsageStore.Counts(2, 4, null, 6));
        assertThat(report)
                .containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                        1, new Settlement(LlmStreamOutcome.UPSTREAM_ERROR, estimate),
                        2, new Settlement(LlmStreamOutcome.SUCCESS, estimate),
                        3, new Settlement(LlmStreamOutcome.SUCCESS, estimate),
                        4, new Settlement(LlmStreamOutcome.SUCCESS, new LlmUsageStore.Counts(0, 0, null, 0)),
                        5, exact,
                        6, new Settlement(LlmStreamOutcome.SUCCESS, estimate),
                        7, exact));
    }

    @Test
    void closedSinkAtHandoffSettlesAcceptedContentWithoutWritingOrReplaying() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                var events = bytes("data: " + DELTA + "\n\ndata: " + FINISH.replace("你好", "") + "\n\ndata: " + USAGE
                        + "\n\ndata: [DONE]\n\n");
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, events.length);
                exchange.getResponseBody().write(events);
            }
        });
        server.start();
        var report = new ConcurrentHashMap<Integer, Settlement>();
        var finishes = new AtomicInteger();
        var metrics = new PlatformRuntimeMetrics();
        var timeout = Duration.ofSeconds(5);
        try (var client = new ApacheLlmTransport(1, timeout);
                var adapter =
                        new OpenAiChatAdapter(client, timeout, 4096, 4096, metrics, usageStore(report, finishes))) {
            var model = new LlmRegistry.Model("id", "team", "public", "provider", "gpt-4o", true, 0);
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var body = OpenAiChatJson.request(
                    bytes(
                            """
                    {"model":"public","stream":true,"messages":[{"role":"user","content":"Hello"}]}
                    """));
            for (boolean open : List.of(false, true)) {
                var key = new LlmUsageStore.Key("handoff", open ? 2 : 1);
                var response =
                        adapter.complete(body.deepCopy(), model, base, "key", RequestAbortSignal.NONE, key, "caller");
                assertThat(response.status()).isEqualTo(200);
                // The first delta is validated before handoff. The transport may close before the
                // producer starts, even if the abort notification has not yet reached the adapter.
                var output = new java.io.ByteArrayOutputStream();
                response.stream().produce(new GatewayStreamSink() {
                    public boolean isOpen() {
                        return open;
                    }

                    public void write(byte[] frame) {
                        if (!open) fail("wrote to a closed client");
                        output.writeBytes(frame);
                    }
                });
                if (open) {
                    assertThat(output.toString(StandardCharsets.UTF_8))
                            .contains("你好", "[DONE]")
                            .doesNotContain("total_tokens");
                } else {
                    assertThat(output.size()).isZero();
                    assertThat(metrics.prometheus())
                            .contains("clever_llm_streams_total{outcome=\"client_closed\"} 1\n");
                }
                response.abortStream();
                response.abortStream();
            }
        } finally {
            server.stop(0);
        }
        assertThat(calls).hasValue(2);
        assertThat(finishes).hasValue(2);
        var accepted = new LlmUsageStore.Counts(12, 2, null, 14, null, true);
        var reported = new LlmUsageStore.Counts(2, 4, null, 6);
        assertThat(report)
                .containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                        1, new Settlement(LlmStreamOutcome.CLIENT_CLOSED, accepted),
                        2, new Settlement(LlmStreamOutcome.SUCCESS, reported)));
        assertThat(metrics.prometheus())
                .contains(
                        "clever_llm_streams_total{outcome=\"client_closed\"} 1\n",
                        "clever_llm_streams_total{outcome=\"success\"} 1\n",
                        "clever_llm_stream_reported_tokens_total 6\n");
    }

    private static LlmUsageStore usageStore(ConcurrentHashMap<Integer, Settlement> report) {
        return usageStore(report, new AtomicInteger());
    }

    private static LlmUsageStore usageStore(ConcurrentHashMap<Integer, Settlement> report, AtomicInteger finishes) {
        return new LlmUsageStore() {
            @Override
            public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long start) {
                return true;
            }

            @Override
            public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long firstContent) {
                finishes.incrementAndGet();
                return report.putIfAbsent(key.attempt(), new Settlement(outcome, counts)) == null;
            }

            @Override
            public Aggregate aggregate(String team, String caller, String model, String provider) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void sseSummaryStaysFixedSizeAndCountsBytesBeyondTwoGiB() {
        var summary = new LlmSseSummary();
        var exported = new LinkedBlockingQueue<SpanData>();
        try (var tracer = new TelemetryTracer(true, 1, exported::add);
                var span = tracer.startDetachedClientSpan("chat", java.util.Map.of())) {
            for (int i = 0; i < 100_000; i++) {
                summary.received(65_536);
                summary.projected();
                summary.writing();
                summary.written(65_544);
            }
            summary.record(span);
        }
        var result = exported.remove();
        assertThat(result.events()).isEmpty();
        assertThat(result.attributes())
                .containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                        "clever.llm.sse.upstream.events", 100_000L,
                        "clever.llm.sse.upstream.data_bytes", 6_553_600_000L,
                        "clever.llm.sse.upstream.no_output_events", 0L,
                        "clever.llm.sse.downstream.writes", 100_000L,
                        "clever.llm.sse.downstream.bytes", 6_554_400_000L,
                        "clever.llm.sse.downstream.unconfirmed_writes", 0L));
    }

    @Test
    void malformedSseAndDisconnectedWritesOnlyExportNumericSummaries() throws Exception {
        var spans = new LinkedBlockingQueue<SpanData>();
        var metrics = new PlatformRuntimeMetrics();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String poisoned = DELTA.replace("你好", "private-fragment!");
        var invalid = bytes(poisoned);
        invalid[poisoned.indexOf('!')] = (byte) 0xff;
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                var wire = exchange.getResponseBody();
                wire.write(bytes("data: " + DELTA + "\n\ndata: "));
                wire.write(exchange.getRequestURI().getPath().equals("/invalid") ? invalid : bytes(FINISH));
                wire.write(bytes("\n\ndata: [DONE]\n\n"));
            }
        });
        server.start();
        var report = new ConcurrentHashMap<Integer, Settlement>();
        var store = usageStore(report);
        var timeout = Duration.ofSeconds(5);
        try (var http = new ApacheLlmTransport(1, timeout);
                var streams = new OpenAiStreams(http, timeout, 4096, metrics)) {
            var model = new LlmRegistry.Model("id", "team", "chat", "provider", "gpt-4o", true, 0);
            var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 5000, null);
            int attempt = 0;
            for (String mode : List.of("invalid", "disconnect", "abort", "unsampled")) {
                var key = new LlmUsageStore.Key("stream", ++attempt);
                try (var tracer = new TelemetryTracer(true, mode.equals("unsampled") ? 0 : 1, spans::add)) {
                    var usage = LlmUsageAttempt.withRoute(
                            route,
                            tracer,
                            "openai",
                            () -> LlmUsageAttempt.begin(store, key, "private-caller", model, true, 5000, metrics));
                    var uri =
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + mode);
                    var response = streams.open(
                            new ApacheLlmTransport.Request(uri, java.util.Map.of(), new byte[0]),
                            "chat",
                            false,
                            RequestAbortSignal.NONE,
                            usage,
                            System.nanoTime() + timeout.toNanos(),
                            OpenAiTools.Selection.NONE,
                            false,
                            false);
                    if (mode.equals("abort")) {
                        // The provider's first event has been validated but the client never starts reading.
                        response.abortStream();
                        assertThat(spans.remove().attributes())
                                .containsEntry("clever.llm.outcome", "client_closed")
                                .containsEntry("clever.llm.sse.upstream.events", 1L)
                                .containsEntry("clever.llm.sse.downstream.writes", 0L)
                                .containsEntry("clever.llm.sse.downstream.bytes", 0L)
                                .containsEntry("clever.llm.sse.downstream.unconfirmed_writes", 0L);
                        continue;
                    }
                    var output = new java.io.ByteArrayOutputStream();
                    boolean disconnect = mode.equals("disconnect");
                    if (disconnect) {
                        assertThatThrownBy(() -> response.stream().produce(sink(frame -> {
                                    if (output.size() > 0) throw new IOException("private-sink-error");
                                    output.writeBytes(frame);
                                })))
                                .isInstanceOf(IOException.class)
                                .hasMessage("private-sink-error");
                    } else {
                        response.stream().produce(sink(output::writeBytes));
                    }
                    response.abortStream();
                    String wire = output.toString(StandardCharsets.UTF_8);
                    assertThat(wire).contains("你好").doesNotContain("private-fragment", "clever.llm.sse.");
                    if (mode.equals("unsampled")) {
                        assertThat(wire).contains("[DONE]");
                        assertThat(spans).isEmpty();
                        continue;
                    }
                    assertThat(wire).doesNotContain("[DONE]");
                    if (!disconnect) assertThat(wire).contains("upstream_error");
                    var span = spans.remove();
                    assertThat(spans).isEmpty();
                    assertThat(span.toString()).doesNotContain("private-", "你好", "\uFFFD");
                    assertThat(span.attributes())
                            .containsEntry("clever.llm.outcome", disconnect ? "client_closed" : "upstream_error")
                            .containsEntry("clever.llm.sse.upstream.events", 2L)
                            .containsEntry(
                                    "clever.llm.sse.upstream.data_bytes",
                                    (long) bytes(DELTA).length + (disconnect ? bytes(FINISH).length : invalid.length))
                            .containsEntry("clever.llm.sse.upstream.no_output_events", disconnect ? 0L : 1L)
                            .containsEntry("clever.llm.sse.downstream.writes", disconnect ? 1L : 2L)
                            .containsEntry("clever.llm.sse.downstream.bytes", (long) output.size())
                            .containsEntry("clever.llm.sse.downstream.unconfirmed_writes", disconnect ? 1L : 0L);
                }
            }
        } finally {
            server.stop(0);
        }
        assertThat(report).hasSize(4);
        assertThat(report.get(1).outcome()).isEqualTo(LlmStreamOutcome.UPSTREAM_ERROR);
        assertThat(report.get(2).outcome()).isEqualTo(LlmStreamOutcome.CLIENT_CLOSED);
        assertThat(report.get(3).outcome()).isEqualTo(LlmStreamOutcome.CLIENT_CLOSED);
        assertThat(report.get(4).outcome()).isEqualTo(LlmStreamOutcome.SUCCESS);
    }

    private record Settlement(LlmStreamOutcome outcome, LlmUsageStore.Counts counts) {}

    private interface Writer {
        void write(byte[] chunk) throws Exception;
    }

    private static GatewayStreamSink sink(Writer writer) {
        return new GatewayStreamSink() {
            public void write(byte[] chunk) throws Exception {
                writer.write(chunk);
            }

            public boolean isOpen() {
                return true;
            }
        };
    }

    private static GatewayResponse open(OpenAiStreams streams, HttpServer server, String mode) throws Exception {
        var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + mode);
        return streams.open(
                new ApacheLlmTransport.Request(url, java.util.Map.of(), new byte[0]),
                "chat",
                false,
                RequestAbortSignal.NONE);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
