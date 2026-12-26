package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Both subscribers observe the same database commits. Neither order nor batching is contractual. */
final class LlmCloudUsageCapture implements AutoCloseable {
    private static final String AWS_ID = "ASIAEXAMPLE123456789";
    private static final String SECRET = "s".repeat(40);
    private final ConcurrentLinkedQueue<String> aws = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> google = new ConcurrentLinkedQueue<>();
    private final AtomicInteger tokens = new AtomicInteger();
    private final HttpServer server;
    private final LlmUsageExportWorker s3;
    private final LlmUsageExportWorker gcs;
    private final PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
    private boolean closed;

    LlmCloudUsageCapture(ApacheLlmTransport http, JdbcLlmUsageStore usage) throws IOException {
        this(http, usage, false);
    }

    LlmCloudUsageCapture(ApacheLlmTransport http, JdbcLlmUsageStore usage, boolean cacheEvents) throws IOException {
        this(http, usage, cacheEvents, false);
    }

    LlmCloudUsageCapture(ApacheLlmTransport http, JdbcLlmUsageStore usage, boolean cacheEvents, boolean jobEvents)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/computeMetadata/v1/instance/service-accounts/default/token", exchange -> {
            try (exchange) {
                tokens.incrementAndGet();
                byte[] response =
                        "{\"token_type\":\"Bearer\",\"expires_in\":3600,\"access_token\":\"fixture-private-google\"}"
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Metadata-Flavor", "Google");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange;
                    var gzip = new GZIPInputStream(exchange.getRequestBody())) {
                String path = exchange.getRequestURI().getPath();
                String auth = exchange.getRequestHeaders().getFirst("authorization");
                boolean isGoogle = path.startsWith("/fixture-usage/clever/llm-usage/")
                        && "Bearer fixture-private-google".equals(auth);
                boolean isAmazon = path.startsWith("/clever/llm-usage/") && auth.contains(AWS_ID + "/");
                if (!"PUT".equals(exchange.getRequestMethod()) || !(isGoogle || isAmazon)) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                String body = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
                body.lines().forEach((isGoogle ? google : aws)::add);
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        var amazon = LlmS3UsageExporter.wire(
                Map.of(
                        "CLEVER_LLM_S3_CACHE_EVENTS",
                        Boolean.toString(cacheEvents),
                        "CLEVER_LLM_S3_JOB_EVENTS",
                        Boolean.toString(jobEvents),
                        "CLEVER_LLM_S3_REGION",
                        "us-east-1",
                        "CLEVER_LLM_S3_BUCKET",
                        "fixture-usage",
                        "CLEVER_LLM_S3_AUTH_MODE",
                        "cloud_identity",
                        "AWS_ACCESS_KEY_ID",
                        AWS_ID,
                        "AWS_SECRET_ACCESS_KEY",
                        SECRET,
                        "AWS_SESSION_TOKEN",
                        "fixture-private-session"),
                http,
                base);
        var storage = LlmObjectUsageExporter.gcs(
                Map.of(
                        "CLEVER_LLM_GCS_BUCKET",
                        "fixture-usage",
                        "CLEVER_LLM_GCS_AUTH_MODE",
                        "cloud_identity",
                        "CLEVER_LLM_GCS_CACHE_EVENTS",
                        Boolean.toString(cacheEvents),
                        "CLEVER_LLM_GCS_JOB_EVENTS",
                        Boolean.toString(jobEvents)),
                http,
                base);
        s3 = LlmObjectUsageExporter.start("Amazon S3", http, usage, amazon, metrics.s3Export());
        gcs = LlmObjectUsageExporter.start("GCS", http, usage, storage, metrics.gcsExport());
    }

    List<JsonNode> finish(int count) throws InterruptedException {
        close();
        assertThat(aws).hasSize(count).containsExactlyInAnyOrderElementsOf(google);
        assertThat(tokens.get()).isEqualTo(count == 0 ? 0 : 1);
        assertThat(aws.toString()).doesNotContain(AWS_ID, SECRET, "fixture-private", "Authorization", "Bearer");
        for (String sink : List.of("aws_s3", "gcs")) {
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_delivered_total{destination=\"" + sink + "\"} " + count + "\n",
                            "clever_llm_usage_export_failures_total{destination=\"" + sink + "\"} 0\n",
                            "clever_llm_usage_export_dropped_total{destination=\"" + sink + "\"} 0\n");
        }
        return aws.stream().map(line -> OpenAiChatJson.JSON.readTree(line)).toList();
    }

    @Override
    public void close() throws InterruptedException {
        if (closed) return;
        closed = true;
        try (s3;
                gcs) {
        } finally {
            server.stop(0);
        }
    }
}
