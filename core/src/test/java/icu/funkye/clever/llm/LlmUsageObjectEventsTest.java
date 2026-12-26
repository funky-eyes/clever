package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmUsageObjectEvents.cacheHit;
import static icu.funkye.clever.routing.RequestAbortSignal.NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUsageObjectEventsTest {
    private static final GatewayResponse READY = GatewayResponse.json(200, "{\"private\":\"text\"}");

    @Test
    void cacheObserverOnlySeesReadyNonAbortedOutputs() {
        try (var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            var usage = new JdbcLlmUsageStore(db);
            var received = new ArrayList<LlmUsageObjectEvents.Event>();
            var broken = usage.objectEvents().subscribeCache(e -> {
                throw new IllegalStateException();
            });
            var detach = usage.objectEvents().subscribeCache(received::add);
            cacheHit(null, READY, READY, false, NONE);
            cacheHit(usage, READY, GatewayResponse.empty(422), false, NONE);
            cacheHit(usage, GatewayResponse.text(200, "{"), READY, false, NONE);
            cacheHit(usage, GatewayResponse.json(200, "[]"), READY, false, NONE);
            cacheHit(usage, READY, READY, false, abortOnCheck(1));
            cacheHit(usage, READY, READY, false, abortOnCheck(2));
            assertThat(received).isEmpty();
            cacheHit(usage, READY, READY, false, NONE);
            detach.run();
            broken.run();
            cacheHit(usage, READY, READY, false, NONE);
            assertThat(received).hasSize(1);
            assertThat(received.getFirst()).isInstanceOfSatisfying(LlmUsageObjectEvents.CacheHit.class, event -> {
                assertThat(event.semantic()).isFalse();
                assertThat(event.saved()).isNull();
            });
        }
    }

    private static RequestAbortSignal abortOnCheck(int target) {
        return new RequestAbortSignal() {
            private int checks;

            @Override
            public boolean isAborted() {
                return ++checks >= target;
            }

            @Override
            public CompletableFuture<Void> whenAborted() {
                throw new AssertionError("No asynchronous callbacks expected");
            }
        };
    }

    @Test
    void preservesUnknownAndZeroCountsInTheAsyncAccountingPath() throws Exception {
        try (var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var sent = new ArrayList<LlmUsageObjectEvents.Event>();
            try (var prices = new LlmPriceSnapshot(usage);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var store = LlmAsyncUsageStore.database(usage, queue, prices)) {
                var detach = usage.objectEvents().subscribeCache(sent::add);
                cacheHit(store, READY, READY, true, NONE);
                var zero = GatewayResponse.json(
                        200,
                        """
                        {"usage":{"prompt_tokens":0,"completion_tokens":0,"total_tokens":0}}
                        """);
                cacheHit(store, zero, READY, true, NONE);
                var reasoning = GatewayResponse.json(
                        200,
                        """
                        {"nested":{"usage":{"prompt_tokens":90}},"usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":12,
                          "completion_tokens_details":{"reasoning_tokens":3}}}
                        """);
                cacheHit(store, reasoning, READY, true, NONE);
                detach.run();
                assertThat(queue.queued()).isZero();
                assertThat(usage.aggregate(LlmRegistry.PLATFORM, null, null).attempts())
                        .isZero();
            }
            var body = new String(LlmUsageObjectEvents.encode(sent, false), StandardCharsets.UTF_8);
            assertThat(body)
                    .doesNotContain("private", "text", "reasoning_tokens")
                    .endsWith("\n");
            var rows =
                    body.lines().map(line -> OpenAiChatJson.JSON.readTree(line)).toList();
            assertThat(rows).hasSize(3);
            assertThat(rows.getFirst().propertyNames())
                    .containsExactlyInAnyOrder("schema_version", "occurred_at", "event_type", "cache_layer");
            assertThat(rows.get(1).get("saved_total_tokens").longValue()).isZero();
            assertThat(rows.getLast().get("saved_output_tokens").longValue()).isEqualTo(5);
            assertThat(rows.getLast().get("saved_total_tokens").longValue()).isEqualTo(12);
        }
    }

    @Test
    @Timeout(20)
    void aFullQueueDropsSupplementalEventsWithoutBlockingCallers() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sizes = new ArrayList<Integer>();
        var starts = new AtomicInteger();
        var format = LlmUsageObjectFormat.from(
                Map.of("CLEVER_LLM_GCS_CACHE_EVENTS", "true", "CLEVER_LLM_GCS_COMPRESSION", "none"), "GCS", "fixture");
        var upload = format.objectWire(
                (path, body, deadline) -> {
                    starts.incrementAndGet();
                    sizes.add(Math.toIntExact(
                            new String(body, StandardCharsets.UTF_8).lines().count()));
                    entered.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Worker timed out");
                    throw new IOException("receiver offline");
                },
                null);
        var metrics = new PlatformRuntimeMetrics();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            var usage = new JdbcLlmUsageStore(db);
            // No schema. Any attempt to read the usage ledger would fail before encoding.
            try (var worker = new LlmUsageExportWorker("GCS", http, usage, 64, upload, metrics.gcsExport())) {
                cacheHit(usage, READY, READY, false, NONE);
                try {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    for (int i = 0; i < 65; i++) cacheHit(usage, READY, READY, false, NONE);
                    assertThat(starts).hasValue(1);
                    assertThat(metrics.prometheus())
                            .contains("clever_llm_usage_export_dropped_total{destination=\"gcs\"} 1\n");
                } finally {
                    release.countDown();
                }
            }
            cacheHit(usage, READY, READY, true, NONE);
            assertThat(sizes).containsExactly(1, 64);
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_dropped_total{destination=\"gcs\"} 1\n",
                            "clever_llm_usage_export_failures_total{destination=\"gcs\"} 65\n",
                            "clever_llm_usage_export_delivered_total{destination=\"gcs\"} 0\n");
        }
    }

    @Test
    void requiresAnExplicitCacheEventOptInAndADestination() {
        for (String sink : List.of("S3", "S3_COMPAT", "GCS", "AZURE_BLOB")) {
            String option = "CLEVER_LLM_" + sink + "_CACHE_EVENTS";
            for (String invalid : List.of("", "TRUE", " true", "0", "yes", "private-value")) {
                assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(option, invalid), sink, "bucket"))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("private-value");
            }
            assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(option, "true"), sink, ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(LlmUsageObjectFormat.from(Map.of(option, "false"), sink, "bucket"))
                    .isEqualTo(LlmUsageObjectFormat.DEFAULT);
            assertThat(LlmUsageObjectFormat.from(Map.of(option, "true"), sink + "_OTHER", ""))
                    .isEqualTo(LlmUsageObjectFormat.DEFAULT);
        }
    }
}
