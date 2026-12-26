package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUsageObjectJobsTest {
    @Test
    void projectsKnownTerminalsWithoutRetainingJobContentOrMakingUpUsage() throws Exception {
        var source = new LlmUsageObjectEvents();
        var recorded = new ArrayList<LlmUsageObjectEvents.Event>();
        var failed = source.subscribeJobs(event -> {
            throw new IllegalStateException("fixture failure");
        });
        var detach = source.subscribeJobs(recorded::add);
        source.jobTerminal("video", snapshot("completed", true, 2L, 4L, 6L));
        source.jobTerminal("batch", snapshot("in_progress", false, null, null, null));
        source.jobTerminal("batch", snapshot("private-status", true, 1L, 2L, 3L));
        source.jobTerminal("fine_tuning", snapshot("completed", true, 1L, 2L, 3L));
        source.jobTerminal("private-kind", snapshot("completed", true, 1L, 2L, 3L));
        assertThat(recorded).isEmpty();
        source.jobTerminal("batch", snapshot("completed", true, 0L, 5L, 99L));
        source.jobTerminal("batch", snapshot("expired", true, null, null, null));
        source.jobTerminal("fine_tuning", snapshot("succeeded", true, 7L, 9L, 0L));
        source.jobTerminal("fine_tuning", snapshot("failed", true, null, null, -1L));
        source.jobTerminal("batch", snapshot("cancelled", true, -5L, 0L, null));
        detach.run();
        failed.run();
        source.jobTerminal("batch", snapshot("failed", true, 1L, 2L, null));
        var output = new String(LlmUsageObjectEvents.encode(recorded, false), StandardCharsets.UTF_8);
        assertThat(output)
                .doesNotContain(
                        "private",
                        "training_file",
                        "trained_model",
                        "job_id",
                        "prompt_tokens",
                        "completion_tokens",
                        "total_tokens",
                        "cache_layer");
        var rows =
                output.lines().map(line -> OpenAiChatJson.JSON.readTree(line)).toList();
        assertThat(rows).hasSize(5);
        assertThat(rows.getFirst().get("batch_input_tokens").longValue()).isZero();
        assertThat(rows.getFirst().get("batch_output_tokens").longValue()).isEqualTo(5);
        assertThat(rows.getFirst().has("trained_tokens")).isFalse();
        assertThat(rows.get(1).propertyNames())
                .containsExactlyInAnyOrder("schema_version", "event_type", "occurred_at", "job_kind", "job_status");
        assertThat(rows.get(2).get("trained_tokens").longValue()).isZero();
        assertThat(rows.get(2).has("batch_input_tokens")).isFalse();
        assertThat(rows.get(2).has("batch_output_tokens")).isFalse();
        assertThat(rows.get(3).has("trained_tokens")).isFalse();
        assertThat(rows.getLast().has("batch_input_tokens")).isFalse();
        assertThat(rows.getLast().get("batch_output_tokens").longValue()).isZero();
    }

    private static LlmJobStore.Snapshot snapshot(
            String status, boolean terminal, Long input, Long output, Long trained) {
        return new LlmJobStore.Snapshot(
                "{\"training_file\":\"private-file\"}",
                status,
                terminal,
                input,
                output,
                trained,
                "private-trained-model");
    }

    @Test
    @Timeout(20)
    void separatesMixedQueuesAndContinuesAfterAnUnauthorizedUpload() throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var paths = new LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/", exchange -> {
            try (exchange) {
                paths.add(exchange.getRequestURI().getPath());
                received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(paths.size() == 1 ? 401 : 201, -1);
            }
        });
        server.start();
        try (var db = new HikariDataSource(LlmSlsUsageExporterTest.database());
                var http = new ApacheLlmTransport(1, Duration.ofSeconds(1))) {
            var usage = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            var format = LlmUsageObjectFormat.from(
                    Map.of(
                            "CLEVER_LLM_S3_CACHE_EVENTS",
                            "true",
                            "CLEVER_LLM_S3_JOB_EVENTS",
                            "true",
                            "CLEVER_LLM_S3_COMPRESSION",
                            "none",
                            "CLEVER_LLM_S3_MAX_RETRIES",
                            "1"),
                    "S3",
                    "fixture");
            var queued = new CountDownLatch(1);
            var response = GatewayResponse.json(200, "{}");
            var wire = format.objectWire(
                    (path, body, deadline) -> {
                        // Enqueue the next three events before the consumer can poll again.
                        if (queued.getCount() == 1) {
                            usage.objectEvents().jobTerminal("batch", snapshot("completed", true, 2L, 3L, null));
                            usage.objectEvents()
                                    .jobTerminal("fine_tuning", snapshot("succeeded", true, null, null, 4L));
                            LlmUsageObjectEvents.cacheHit(usage, response, response, true, RequestAbortSignal.NONE);
                            queued.countDown();
                        }
                        return new ApacheLlmTransport.Request(
                                base.resolve(path),
                                Map.of("if-none-match", "*"),
                                body,
                                LlmS3UsageExporter.NDJSON,
                                "PUT");
                    },
                    null);
            try (var worker = new LlmUsageExportWorker("fixture", http, usage, 3, wire, metrics.s3Export())) {
                LlmUsageObjectEvents.cacheHit(usage, response, response, false, RequestAbortSignal.NONE);
                assertThat(queued.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(paths)
                    .extracting(path -> path.split("/")[3])
                    .containsExactly("cache_hit", "job_terminal", "cache_hit");
            var bodies = List.copyOf(received);
            assertThat(bodies.getFirst()).contains("\"exact\"").doesNotContain("job_kind");
            assertThat(bodies.get(1).lines().count()).isEqualTo(2);
            assertThat(bodies.get(1)).contains("\"batch\"", "\"fine_tuning\"").doesNotContain("cache_layer");
            assertThat(bodies.getLast()).contains("\"semantic\"").doesNotContain("job_kind");
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 1\n",
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 3\n",
                            "clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 0\n");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void validatesJobSettings() {
        for (String sink : List.of("S3", "S3_COMPAT", "GCS", "AZURE_BLOB")) {
            String name = "CLEVER_LLM_" + sink + "_JOB_EVENTS";
            for (String invalid : List.of("0", "TRUE", "yes", " false", "private-value")) {
                assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(name, invalid), sink, "bucket"))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("private-value");
            }
            assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(name, "true"), sink, ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(LlmUsageObjectFormat.from(Map.of(name, "false"), sink, "bucket"))
                    .isEqualTo(LlmUsageObjectFormat.DEFAULT);
            assertThat(LlmUsageObjectFormat.from(Map.of(name, "true"), sink + "_OTHER", ""))
                    .isEqualTo(LlmUsageObjectFormat.DEFAULT);
        }
    }
}
