package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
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
            byte[] frame = chunks.project(bytes(USAGE));
            if (show) assertThat(new String(frame, StandardCharsets.UTF_8)).contains("\"total_tokens\":6");
            else assertThat(frame).isNull();
            assertThat(chunks.counts().total()).isEqualTo(6);
            assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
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
                    } else if (!mode.equals("/cut")) await(hold);
                }
            });
            server.start();
            try {
                assertThatThrownBy(() -> open(streams, server, "first")).isInstanceOf(HttpTimeoutException.class);
                for (var mode : List.of("cut", "idle", "ok")) {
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
                    else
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
                for (String outcome : List.of("success", "upstream_error", "client_closed", "shutdown"))
                    assertThat(report).contains("clever_llm_streams_total{outcome=\"" + outcome + "\"} 1\n");
                assertThat(report)
                        .contains(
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
        var store = new LlmUsageStore() {
            @Override
            public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long start) {
                return true;
            }

            @Override
            public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long firstContent) {
                return report.putIfAbsent(key.attempt(), new Settlement(outcome, counts)) == null;
            }

            @Override
            public Aggregate aggregate(String team, String caller, String model, String provider) {
                throw new UnsupportedOperationException();
            }
        };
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
