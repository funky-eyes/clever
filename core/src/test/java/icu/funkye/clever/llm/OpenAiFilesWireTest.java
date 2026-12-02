package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiFilesWireTest {
    private static final String IMAGE =
            "--edge\r\nContent-Disposition: form-data; name=\"file\"; filename=\"image.bin\"\r\n\r\nabc\r\n";
    private static final String PURPOSE = field("purpose", "batch");
    private static final String EXPIRY_ANCHOR = field("expires_after[anchor]", "created_at");

    @Test
    void uploadsOnlyKnownMultipartFieldsAndPairedExpiry() {
        var upload = upload(IMAGE + PURPOSE + EXPIRY_ANCHOR + field("expires_after[seconds]", "3600"));
        assertThat(upload.filename()).isEqualTo("image.bin");
        assertThat(upload.size()).isEqualTo(3);
        assertThat(upload.type().getParameter("boundary")).isEqualTo("edge");
        assertThat(upload.purpose()).isEqualTo("batch");
        for (var invalid : List.of(
                IMAGE,
                PURPOSE,
                IMAGE + PURPOSE + PURPOSE,
                IMAGE + PURPOSE + IMAGE,
                IMAGE + PURPOSE + field("model", "other"),
                IMAGE + PURPOSE + EXPIRY_ANCHOR,
                IMAGE + PURPOSE + EXPIRY_ANCHOR + field("expires_after[seconds]", "3599"),
                IMAGE + PURPOSE + EXPIRY_ANCHOR + field("expires_after[seconds]", "2592001"),
                IMAGE.replace("image.bin", "../other") + PURPOSE)) {
            assertThatThrownBy(() -> upload(invalid)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsAmbiguousOrMalformedPaginationBeforeReadingTheStore() {
        var page = listing("order=asc&purpose=batch&limit=10000");
        assertThat(page).isEqualTo(new OpenAiFilesWire.Listing("batch", null, true, 10000));
        for (String query : List.of(
                "after=file-raw",
                "after=",
                "limit=2&limit=1",
                "order=DESC",
                "limit=10001",
                "limit=0",
                "limit=%2B5",
                "limit=%",
                "team_id=foreign")) {
            assertThatThrownBy(() -> listing(query)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void providerMetadataMustIdentifyTheUploadedBytesAndPurpose() {
        var object = OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", "file-native")
                .put("object", "file")
                .put("filename", "image.bin")
                .put("created_at", 100)
                .put("purpose", "batch")
                .put("status", "processed")
                .put("expires_at", 4000)
                .putNull("bytes");
        assertThat(OpenAiFilesWire.metadata(object, "image.bin", "batch", 3))
                .isEqualTo(new OpenAiFilesWire.Metadata("file-native", 100, "processed", 4000L));
        for (var bad : List.of(
                object.deepCopy().put("id", "file-1/content"),
                object.deepCopy().put("bytes", 4),
                object.deepCopy().put("status", 7),
                object.deepCopy().put("filename", "other"),
                object.deepCopy().put("expires_at", 50),
                object.deepCopy().put("purpose", "fine-tune"),
                object.deepCopy().put("created_at", 100.1))) {
            assertThatThrownBy(() -> OpenAiFilesWire.metadata(bad, "image.bin", "batch", 3))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    @Timeout(15)
    void realGetStreamsOnlyBoundBytesAndCancelsInvalidReplies() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var gets = new AtomicInteger();
        server.createContext("/files", exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("GET")
                        || exchange.getRequestHeaders().containsKey("Content-Type"))
                    throw new AssertionError("Expected an entity-free GET");
                gets.incrementAndGet();
                switch (exchange.getRequestURI().getPath()) {
                    case "/files/ok" -> {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write(new byte[] {0, 1, -1});
                    }
                    case "/files/empty" -> exchange.sendResponseHeaders(200, -1);
                    case "/files/oversize" -> {
                        exchange.sendResponseHeaders(200, 4);
                        exchange.getResponseBody().write(new byte[4]);
                    }
                    case "/files/changed" -> exchange.sendResponseHeaders(404, -1);
                    default -> throw new AssertionError("Unknown fixture");
                }
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(3);
        try (var http = new ApacheLlmTransport(1, timeout);
                var streams = new OpenAiStreams(http, timeout, 128, PlatformRuntimeMetrics.disabled())) {
            var base = "http://127.0.0.1:" + server.getAddress().getPort() + "/files/";
            var response = streams.openFileContent(get(base + "ok"), 3, RequestAbortSignal.NONE, deadline());
            assertThat(response.streaming()).isTrue();
            assertThat(response.headers()).containsEntry("content-type", "application/octet-stream");
            var bytes = new ByteArrayOutputStream();
            response.stream().produce(new GatewayStreamSink() {
                @Override
                public boolean isOpen() {
                    return true;
                }

                @Override
                public void write(byte[] chunk) {
                    bytes.writeBytes(chunk);
                }
            });
            assertThat(bytes.toByteArray()).containsExactly(0, 1, -1);
            assertThat(streams.openFileContent(get(base + "empty"), 0, RequestAbortSignal.NONE, deadline())
                            .body())
                    .isEmpty();
            assertThatThrownBy(() ->
                            streams.openFileContent(get(base + "oversize"), 3, RequestAbortSignal.NONE, deadline()))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() ->
                            streams.openFileContent(get(base + "changed"), 3, RequestAbortSignal.NONE, deadline()))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(404));
            assertThatThrownBy(() ->
                            streams.openFileContent(get(base + "unused"), 129, RequestAbortSignal.NONE, deadline()))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(gets).hasValue(4);
        } finally {
            server.stop(0);
        }
    }

    private static ApacheLlmTransport.Request get(String uri) {
        return new ApacheLlmTransport.Request(URI.create(uri), Map.of(), new byte[0], null, "GET");
    }

    private static long deadline() {
        return System.nanoTime() + Duration.ofSeconds(3).toNanos();
    }

    private static String field(String name, String value) {
        return "--edge\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private static OpenAiFilesWire.Upload upload(String fields) {
        return OpenAiFilesWire.upload(
                new GatewayRequest(
                        "POST",
                        "/v1/files",
                        null,
                        Map.of("content-type", List.of("multipart/form-data; boundary=edge")),
                        (fields + "--edge--\r\n").getBytes(StandardCharsets.UTF_8),
                        null),
                2048);
    }

    private static OpenAiFilesWire.Listing listing(String query) {
        return OpenAiFilesWire.listing(new GatewayRequest("GET", "/v1/files", query, Map.of(), new byte[0], null));
    }
}
