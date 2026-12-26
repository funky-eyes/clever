package icu.funkye.clever.observability;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.BoundedHttpClient;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class OtlpHttpTraceExporterTest {
    @Test
    void encodesOtlpHttpJsonUsingHexIdsAndStringNanoseconds() {
        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                "1111111111111111",
                "vendor=value",
                "MCP tools/list",
                TelemetryTracer.SPAN_KIND_CLIENT,
                1_700_000_000_000_000_000L,
                1_700_000_000_001_000_000L,
                Map.of("rpc.system", "mcp", "http.response.status_code", 503L),
                true);

        String json = OtlpHttpTraceExporter.encodeJson("clever", List.of(span));

        assertThat(json)
                .contains("\"service.name\"")
                .contains("\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\"")
                .contains("\"spanId\":\"00f067aa0ba902b7\"")
                .contains("\"parentSpanId\":\"1111111111111111\"")
                .contains("\"kind\":3")
                .contains("\"startTimeUnixNano\":\"1700000000000000000\"")
                .contains("\"status\":{\"code\":2}")
                .doesNotContain("Bearer", "access_token", "password");
    }

    @Test
    void encodesBoundedEventsAndLinksInOtlpJson() {
        SpanEvent event = new SpanEvent(
                1_700_000_000_000_500_000L,
                "retry",
                Map.of("retry.attempt", 2, "authorization", "Bearer must-not-export"));
        SpanLink link = new SpanLink(
                "11111111111111111111111111111111",
                "2222222222222222",
                "vendor=linked",
                Map.of("messaging.operation", "receive", "gateway.id", "private"),
                1);
        SpanData span = new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                null,
                null,
                "linked-operation",
                TelemetryTracer.SPAN_KIND_INTERNAL,
                1_700_000_000_000_000_000L,
                1_700_000_000_001_000_000L,
                Map.of("rpc.system", "mcp"),
                List.of(event),
                List.of(link),
                false);

        String json = OtlpHttpTraceExporter.encodeJson("clever", List.of(span));

        assertThat(json)
                .contains("\"events\":[{")
                .contains("\"timeUnixNano\":\"1700000000000500000\"")
                .contains("\"name\":\"retry\"")
                .contains("\"retry.attempt\"")
                .contains("\"links\":[{")
                .contains("\"traceId\":\"11111111111111111111111111111111\"")
                .contains("\"spanId\":\"2222222222222222\"")
                .contains("\"traceState\":\"vendor=linked\"")
                .contains("\"flags\":1")
                .contains("\"messaging.operation\"")
                .doesNotContain("Bearer must-not-export", "gateway.id", "private");
    }

    @Test
    void recognizesNumericRetryAfterAndCapsIt() {
        assertThat(OtlpHttpTraceExporter.parseRetryAfterMillis("2")).isEqualTo(2000L);
        assertThat(OtlpHttpTraceExporter.parseRetryAfterMillis("999999")).isEqualTo(30_000L);
        assertThat(OtlpHttpTraceExporter.parseRetryAfterMillis("invalid")).isEqualTo(-1L);
    }

    @Test
    void reentrantExportEnqueuesTheNextBatchAndDrainsItBeforeTheWorkerExits() throws Exception {
        TelemetrySettings settings = new TelemetrySettings(
                true,
                URI.create("http://127.0.0.1:4318/v1/traces"),
                "clever-test",
                1.0,
                8,
                4,
                Duration.ofMillis(25),
                Duration.ofSeconds(2),
                1024 * 1024,
                4096,
                false,
                Map.of());
        var metrics = new PlatformRuntimeMetrics();
        var bodies = new ArrayList<byte[]>();
        var worker = new CompletableFuture<Thread>();
        var sink = new AtomicReference<OtlpHttpTraceExporter>();
        BoundedHttpClient client = (request, body, deadline, maxBytes, check, dispatched) -> {
            bodies.add(body);
            if (worker.complete(Thread.currentThread())) {
                // A is already in flight. Only this worker can drain B and C after close returns.
                sink.get().export(span("B"));
                sink.get().export(span("C"));
                sink.get().close();
                sink.get().export(span("D"));
            }
            return new ApacheAsyncHttpTransport.Response(200, HttpHeaders.of(Map.of(), (k, v) -> true), new byte[0]);
        };
        try (var exporter = new OtlpHttpTraceExporter(settings, metrics, client, true)) {
            sink.set(exporter);
            exporter.export(span("A"));
            assertThat(worker.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5)))
                    .isTrue();
        }
        var mapper = JsonMapper.builderWithJackson2Defaults().build();
        var batches = new ArrayList<List<String>>();
        for (byte[] body : bodies) {
            var names = new ArrayList<String>();
            for (var span : mapper.readTree(body).at("/resourceSpans/0/scopeSpans/0/spans")) {
                names.add(span.path("name").asString());
            }
            batches.add(names);
        }
        assertThat(batches).containsExactly(List.of("A"), List.of("B", "C"));
        assertThat(metrics.prometheus())
                .contains("clever_telemetry_spans_enqueued_total 3", "clever_telemetry_spans_exported_total 3");
    }

    private static SpanData span(String name) {
        return new SpanData(
                "4bf92f3577b34da6a3ce929d0e0e4736",
                "00f067aa0ba902b7",
                null,
                null,
                name,
                TelemetryTracer.SPAN_KIND_INTERNAL,
                1000L,
                2000L,
                Map.of("rpc.system", "mcp"),
                false);
    }

    @Test
    void closeDrainsTheFinalBatchWithoutInterruptingInflightExport() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/traces", exchange -> {
            try {
                authorization.set(exchange.getRequestHeaders().getFirst("authorization"));
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                exchange.getRequestBody().transferTo(bytes);
                body.set(bytes.toString(StandardCharsets.UTF_8));
                byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            TelemetrySettings settings = new TelemetrySettings(
                    true,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces"),
                    "clever-test",
                    1.0,
                    8,
                    4,
                    Duration.ofMillis(25),
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    4096,
                    false,
                    Map.of("authorization", "Bearer collector-secret"));
            PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
            OtlpHttpTraceExporter exporter = new OtlpHttpTraceExporter(settings, metrics);
            exporter.export(new SpanData(
                    "4bf92f3577b34da6a3ce929d0e0e4736",
                    "00f067aa0ba902b7",
                    null,
                    null,
                    "shutdown-test",
                    TelemetryTracer.SPAN_KIND_INTERNAL,
                    1000L,
                    2000L,
                    Map.of("rpc.system", "mcp"),
                    false));

            exporter.close();

            assertThat(authorization.get()).isEqualTo("Bearer collector-secret");
            assertThat(body.get()).contains("\"resourceSpans\"");
            assertThat(metrics.prometheus()).contains("clever_telemetry_spans_exported_total 1");
        } finally {
            server.stop(0);
        }
    }
}
