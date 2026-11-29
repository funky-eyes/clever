package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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
    void heartbeatWaitsReuseOutstandingDemand() throws Exception {
        var input = new OpenAiStreamInput();
        var demand = new AtomicInteger();
        input.onSubscribe(new Flow.Subscription() {
            public void request(long count) {
                demand.incrementAndGet();
            }

            public void cancel() {}
        });
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> input.read(System.nanoTime() + 1_000_000))
                    .isInstanceOf(HttpTimeoutException.class);
        }
        input.onNext(List.of(ByteBuffer.wrap(bytes("event"))));
        assertThat(input.read(System.nanoTime() + 1_000_000_000).remaining()).isEqualTo(5);
        assertThat(demand.get()).isOne();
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
            assertThat(chunks.totalTokens()).isEqualTo(6);
            assertThat(chunks.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
        }
    }

    @Test
    void requestsOneDeliveryOnlyWhenReadAndRejectsOversizeWithoutRetainingIt() throws Exception {
        var input = new OpenAiStreamInput();
        var demand = new AtomicInteger();
        var cancelled = new CountDownLatch(1);
        input.onSubscribe(new Flow.Subscription() {
            public void request(long n) {
                assertThat(n).isEqualTo(1);
                if (demand.incrementAndGet() == 1) input.onNext(List.of(ByteBuffer.wrap(bytes("ok"))));
                else input.onNext(List.of(ByteBuffer.allocate(32769), ByteBuffer.allocate(32768)));
            }

            public void cancel() {
                cancelled.countDown();
            }
        });
        assertThat(demand.get()).isZero();
        assertThat(input.read(System.nanoTime() + 1_000_000_000).remaining()).isEqualTo(2);
        assertThat(demand.get()).isOne();
        assertThatThrownBy(() -> input.read(System.nanoTime() + 1_000_000_000)).isInstanceOf(IOException.class);
        assertThat(cancelled.getCount()).isZero();
    }

    @Test
    void distinguishesFirstIdleMissingMarkerAndShutdownAndFinalizesOnce() throws Exception {
        var hold = new CountDownLatch(1);
        var metrics = new PlatformRuntimeMetrics();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var http = HttpClient.newHttpClient();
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
                var http = HttpClient.newHttpClient();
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
        return streams.open(HttpRequest.newBuilder(url).build(), "chat", false, RequestAbortSignal.NONE);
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
