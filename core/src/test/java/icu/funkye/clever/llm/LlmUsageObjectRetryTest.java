package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUsageObjectRetryTest {
    @Test
    void retryLimitsAreExplicitPerSinkAndRequireADestination() {
        for (var name : List.of("S3", "S3_COMPAT", "GCS", "AZURE_BLOB")) {
            String option = "CLEVER_LLM_" + name + "_MAX_RETRIES";
            for (String invalid : List.of("", "-1", "3", "true", "1.0", "+1", " 2", "01", "private-value")) {
                assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(option, invalid), name, "bucket"))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("private-value");
            }
            assertThatThrownBy(() -> LlmUsageObjectFormat.from(Map.of(option, "1"), name, ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(LlmUsageObjectFormat.from(Map.of(option, "2"), name + "_OTHER", ""))
                    .isEqualTo(LlmUsageObjectFormat.DEFAULT);
        }
    }

    private static ApacheLlmTransport.Response unavailable(String... hints) {
        return new ApacheLlmTransport.Response(
                503, HttpHeaders.of(Map.of("rETRy-AFTER", List.of(hints)), (k, v) -> true), new byte[0]);
    }

    @Test
    void respectsTheSharedDeadlineAndNeverRetriesEarlyOnAmbiguousHints() throws Exception {
        for (String invalid : List.of("2", "-1", "120", "+0", "0,1", "invalid", "Sun, 06 Nov 1994 08:49:37 GMT")) {
            assertThat(LlmUsageObjectFormat.retryDelayMillis(1, unavailable(invalid)))
                    .isZero();
        }
        assertThat(LlmUsageObjectFormat.retryDelayMillis(1, unavailable("0", "1")))
                .isZero();
        assertThat(LlmUsageObjectFormat.retryDelayMillis(1, unavailable("1"))).isEqualTo(1000);
        assertThat(LlmUsageObjectFormat.retryDelayMillis(1, unavailable("0"))).isEqualTo(50);
        assertThat(LlmUsageObjectFormat.retryDelayMillis(2, unavailable("0"))).isEqualTo(100);
        var targets = new UpstreamTargetPolicy(Set.of(), false);
        var request = new ApacheLlmTransport.Request(
                URI.create("https://127.0.0.1/object"), Map.of(), new byte[0], LlmS3UsageExporter.NDJSON, "PUT");
        var retry = unavailable("1");
        for (var sink : List.of("S3_COMPAT", "GCS", "AZURE_BLOB")) {
            var format = LlmUsageObjectFormat.from(Map.of("CLEVER_LLM_" + sink + "_MAX_RETRIES", "2"), sink, "bucket");
            var wire = format.objectWire((path, bytes, deadline) -> request, targets);
            assertThat(wire.retry(1, request, retry, System.nanoTime() + 1_000_000))
                    .isFalse();
            assertThatThrownBy(() -> wire.retry(1, request, unavailable("0"), System.nanoTime() + 2_000_000_000L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("private-host allowlist");
            try {
                Thread.currentThread().interrupt();
                assertThatThrownBy(() -> wire.retry(1, request, retry, System.nanoTime() + 2_000_000_000L))
                        .isInstanceOf(InterruptedException.class);
            } finally {
                Thread.interrupted();
            }
        }
    }

    private record Receipt(String path, String method, String condition, String authorization, byte[] body) {}

    @ParameterizedTest
    @CsvSource({
        "1, 503, 200, 2, 1",
        "2, 429, 503, 3, 1",
        "1, 502, 504, 2, 0",
        "2, 500, 412, 2, 0",
        "2, 504, 200, 2, 1",
        "0, 503, 200, 1, 0",
        ", 503, 200, 1, 0",
        "2, 401, 200, 1, 0",
        "2, 403, 200, 1, 0",
        "2, 307, 200, 1, 0",
        "2, 409, 200, 1, 0",
        "2, 412, 200, 1, 0",
        "2, 0, 200, 1, 0"
    })
    void keepsTheOriginalCreateOnlyRequestAndCountsEachCommittedEventOnce(
            String limit, int first, int next, int expectedAttempts, int delivered) throws Exception {
        verifyUpload(limit, List.of(first, next, 200), null, expectedAttempts, delivered);
    }

    @Test
    void aDelayOutsideTheSingleDeliveryBudgetStopsRetries() throws Exception {
        verifyUpload("2", List.of(429, 200), "120", 1, 0);
    }

    @Test
    void anImmediateRetryHintStillUsesTheSameRequest() throws Exception {
        verifyUpload("1", List.of(429, 201), "0", 2, 1);
    }

    private static void verifyUpload(
            String limit, List<Integer> statuses, String retryAfter, int expectedAttempts, int delivered)
            throws Exception {
        var requests = new LinkedBlockingQueue<Receipt>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                requests.add(new Receipt(
                        exchange.getRequestURI().getRawPath(),
                        exchange.getRequestMethod(),
                        headers.getFirst("If-None-Match"),
                        headers.getFirst("Authorization"),
                        exchange.getRequestBody().readAllBytes()));
                int index = requests.size() - 1;
                if (retryAfter != null) exchange.getResponseHeaders().add("Retry-After", retryAfter);
                int code = index < statuses.size() ? statuses.get(index) : 500;
                if (code != 0) exchange.sendResponseHeaders(code, -1);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model = LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-key");
            var metrics = new PlatformRuntimeMetrics();
            var settings = new HashMap<>(Map.of(
                    "CLEVER_LLM_S3_BUCKET", "fixture-bucket",
                    "CLEVER_LLM_S3_REGION", "us-east-1",
                    "CLEVER_LLM_S3_AUTH_MODE", "cloud_identity",
                    "AWS_ACCESS_KEY_ID", "ASIAEXAMPLE123456789",
                    "AWS_SECRET_ACCESS_KEY", "s".repeat(40),
                    "AWS_SESSION_TOKEN", "fixture-session"));
            if (limit != null) settings.put("CLEVER_LLM_S3_MAX_RETRIES", limit);
            var wire = LlmS3UsageExporter.wire(settings, http, origin);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            try (var worker = LlmObjectUsageExporter.start("Amazon S3", http, usage, wire, metrics.s3Export())) {
                assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                        .isTrue();
                var counts = new LlmUsageStore.Counts(5, 3, 1L, 13, 2L);
                assertThat(usage.finish(key, SUCCESS, counts, 19, 7L)).isTrue();
                assertThat(usage.finish(key, SUCCESS, counts, 20, 8L)).isFalse();
            }
            var sent = new ArrayList<>(requests);
            assertThat(sent.size()).isEqualTo(expectedAttempts);
            var first = sent.getFirst();
            assertThat(first.authorization()).startsWith("AWS4-HMAC-SHA256 ");
            assertThat(first.body()).isNotEmpty();
            for (var request : sent) {
                assertThat(request.method()).isEqualTo("PUT");
                assertThat(request.condition()).isEqualTo("*");
                assertThat(request.path()).isEqualTo(first.path()).doesNotContain("private-", key.requestId());
                assertThat(request.authorization()).isEqualTo(first.authorization());
                assertThat(request.body()).containsExactly(first.body());
            }
            assertThat(usage.aggregate(LlmRegistry.PLATFORM, "private-caller", null, null)
                            .attempts())
                    .isEqualTo(1);
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} " + delivered,
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} " + (1 - delivered),
                            "clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 0")
                    .doesNotContain("private-", "fixture-session", key.requestId());
        } finally {
            server.stop(0);
        }
    }
}
