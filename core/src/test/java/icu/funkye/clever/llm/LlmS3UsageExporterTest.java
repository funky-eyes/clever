package icu.funkye.clever.llm;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore.SettledUsage;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmS3UsageExporterTest {
    private static final String REGION = "us-east-1";
    private static final String KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";
    private static final String TOKEN = "fixture-session";
    private static final Instant START = Instant.parse("2026-10-05T11:12:13Z");

    @Test
    void exposesIndependentZeroCountersBeforeAnyUploads() {
        assertThat(new PlatformRuntimeMetrics().prometheus())
                .contains(
                        "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 0",
                        "clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 0",
                        "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 0");
    }

    @Test
    void signsUncompressedNdjsonWithoutContentEncoding() {
        var target = LlmS3UsageExporter.endpoint(REGION, "clever-test")
                .resolve("/data/v2/dt%3D2026-10-05/hh%3D11/object.ndjson");
        // Independent Python hashlib and hmac vector for this exact path, date and plain UTF-8 entity.
        byte[] bytes = "{}\n".getBytes(StandardCharsets.UTF_8);
        var signed = LlmS3UsageExporter.signedHeaders(target, bytes, REGION, KEY, SECRET, TOKEN, START, false);
        assertThat(signed)
                .doesNotContainKey("content-encoding")
                .containsEntry(
                        "x-amz-content-sha256", "ca3d163bab055381827226140568f3bef7eaac187cebd76878e0b63e9e442356");
        assertThat(signed.get("authorization"))
                .doesNotContain("content-encoding")
                .endsWith("Signature=6482533a00963f7031a4996bfb67c2a91518ab297a0b4c0be25c318fd457e7ab");
    }

    @Test
    void signsConditionalPutWithSingleEncodedPartitionAndCompressedPayloadDigest() {
        var endpoint = LlmS3UsageExporter.endpoint(REGION, "clever-test");
        assertThat(endpoint).isEqualTo(URI.create("https://clever-test.s3.us-east-1.amazonaws.com"));
        var target = endpoint.resolve("/clever/llm-usage/dt%3D2026-10-05/hh%3D11/object.ndjson.gz");
        // gzip("{}\n"), signed independently with Python hashlib and hmac.
        var bytes = HexFormat.of().parseHex("1f8b08000000000002ffabaee5020006b0a1dd03000000");
        var signed = LlmS3UsageExporter.signedHeaders(target, bytes, REGION, KEY, SECRET, TOKEN, START);
        assertThat(signed)
                .containsEntry("x-amz-security-token", TOKEN)
                .containsEntry(
                        "x-amz-content-sha256", "8b0b8749aba12de93f3cf5d86f9fac9d6de7cac400a17473718f182a34ebb7e9")
                .containsEntry(
                        "authorization",
                        "AWS4-HMAC-SHA256 Credential=" + KEY + "/20261005/us-east-1/s3/aws4_request, "
                                + "SignedHeaders=content-encoding;content-type;host;if-none-match;x-amz-content-sha256;x-amz-date;x-amz-security-token, "
                                + "Signature=1944eb8f3ba8a7fc5a9654c6d9041c84638c06e68dbc280e4c4c4f851420f2e8");
        var permanent = LlmS3UsageExporter.signedHeaders(target, bytes, REGION, KEY, SECRET, null, START);
        assertThat(permanent).doesNotContainKey("x-amz-security-token");
        assertThat(permanent.get("authorization"))
                .endsWith("Signature=2adff3ce5530431dfae72128eda46db70ec890c369436ddcf41a28b5566a5552");
    }

    @Test
    void rejectsUnknownRegionsAndUnsafeOrReservedBucketNames() {
        assertThatThrownBy(() -> LlmS3UsageExporter.endpoint("us-east-1.example", "bucket"))
                .isInstanceOf(IllegalArgumentException.class);
        for (String bucket : List.of(
                "ab",
                "x".repeat(64),
                "example.test",
                "test/path",
                "a@b",
                "aB1",
                "xn--bucket",
                "sthree-test",
                "test-s3alias",
                "test--ol-s3",
                "test--x-s3",
                "test--table-s3")) {
            assertThatThrownBy(() -> LlmS3UsageExporter.endpoint(REGION, bucket))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(LlmS3UsageExporter.endpoint("eu-west-1", "x".repeat(63)).getHost())
                .isEqualTo("x".repeat(63) + ".s3.eu-west-1.amazonaws.com");
    }

    @Test
    void disablesEmptySettingsAndRejectsIncompleteOrUnsafeConfigurationWithoutEchoingSecrets() throws Exception {
        var required = Map.of(
                "CLEVER_LLM_S3_REGION", REGION,
                "CLEVER_LLM_S3_BUCKET", "example-bucket",
                "CLEVER_LLM_S3_ACCESS_KEY_ID", KEY,
                "CLEVER_LLM_S3_SECRET_ACCESS_KEY", SECRET);
        var metrics = new PlatformRuntimeMetrics();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            var usage = new JdbcLlmUsageStore(db);
            assertThat(LlmS3UsageExporter.from(Map.of(), transport, usage, metrics))
                    .isNull();
            for (String field : required.keySet()) {
                var partial = Map.of(field, required.get(field));
                assertThatThrownBy(() -> LlmS3UsageExporter.from(partial, transport, usage, metrics))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining(KEY)
                        .hasMessageNotContaining(SECRET);
                var incomplete = new HashMap<>(required);
                incomplete.remove(field);
                assertThatThrownBy(() -> LlmS3UsageExporter.from(incomplete, transport, usage, metrics))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining(KEY)
                        .hasMessageNotContaining(SECRET);
            }
            String session = "CLEVER_LLM_S3_SESSION_TOKEN";
            assertThatThrownBy(() -> LlmS3UsageExporter.from(Map.of(session, TOKEN), transport, usage, metrics))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(TOKEN);
            var temporary = new HashMap<>(required);
            temporary.put(session, TOKEN + "\r\nunsafe");
            assertThatThrownBy(() -> LlmS3UsageExporter.from(temporary, transport, usage, metrics))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(TOKEN)
                    .hasMessageNotContaining(KEY)
                    .hasMessageNotContaining(SECRET);
            temporary.put(session, TOKEN);
            try (var first = LlmS3UsageExporter.from(required, transport, usage, metrics);
                    var second = LlmS3UsageExporter.from(temporary, transport, usage, metrics)) {
                assertThat(first).isNotNull();
                assertThat(second).isNotNull();
            }
        }
    }

    @Test
    void emitsOneJsonObjectPerLineWithEstimatesSeparatedAndUntrustedModelOmitted() throws Exception {
        var estimated = new SettledUsage(
                null,
                null,
                "https://private-model",
                true,
                null,
                0,
                "CLIENT_CLOSED",
                "estimated_incomplete",
                41,
                null,
                6L,
                4L,
                1L,
                2L,
                null,
                10L);
        var audio = new SettledUsage(
                "FUN_ASR",
                "fun_asr",
                null,
                false,
                true,
                0,
                "SUCCESS",
                "reported",
                42,
                12L,
                null,
                null,
                null,
                null,
                240L);
        String raw = gunzip(LlmS3UsageExporter.encode(List.of(estimated, audio)));
        assertThat(raw)
                .endsWith("\n")
                .doesNotContain("private", "prompt_tokens", "completion_tokens", "cache_", "model_id");
        var lines = raw.lines().toList();
        assertThat(lines).hasSize(2);
        assertThat(JSON.readTree(lines.getFirst()))
                .isEqualTo(
                        JSON.readTree(
                                """
                {"schema_version":"1.0","occurred_at":"1970-01-01T00:00:00Z","outcome":"client_closed",
                 "usage_state":"estimated_incomplete","duration_ns":41,"stream":true,
                 "estimated_input_tokens":6,"estimated_output_tokens":4,"estimated_total_tokens":10}
                """));
        var second = JSON.readTree(lines.getLast());
        assertThat(second.has("total_tokens")).isFalse();
        assertThat(second.has("estimated_total_tokens")).isFalse();
        assertThat(second.path("operation").asText()).isEqualTo("fun_asr");
        assertThat(second.path("audio_duration_ms").asLong()).isEqualTo(240);
        assertThat(second.path("fallback").asBoolean()).isTrue();
    }

    @Test
    void distinguishesAnExplicitZeroFromCountsWithoutAStoredTotal() throws Exception {
        var legacy = new SettledUsage(
                "CHAT",
                "openai",
                "model",
                false,
                null,
                0,
                "SUCCESS",
                "provider_reported",
                19,
                null,
                5L,
                3L,
                null,
                null,
                null);
        var zero = new SettledUsage(
                "CHAT",
                "openai",
                "model",
                false,
                null,
                0,
                "SUCCESS",
                "provider_reported",
                19,
                null,
                0L,
                0L,
                null,
                null,
                null,
                0L);
        var lines =
                gunzip(LlmS3UsageExporter.encode(List.of(legacy, zero))).lines().toList();
        assertThat(lines).hasSize(2);
        var missing = JSON.readTree(lines.getFirst());
        assertThat(missing.path("prompt_tokens").longValue()).isEqualTo(5);
        assertThat(missing.path("completion_tokens").longValue()).isEqualTo(3);
        assertThat(missing.has("total_tokens")).isFalse();
        var present = JSON.readTree(lines.getLast()).path("total_tokens");
        assertThat(present.isIntegralNumber()).isTrue();
        assertThat(present.longValue()).isZero();
    }

    @Test
    void missingSettlementsFailIndividuallyWithoutAnEmptyUploadOrBorrowingAnotherAttemptsTotal() throws Exception {
        var receipts = new LinkedBlockingQueue<byte[]>();
        var intake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
        intake.createContext("/", exchange -> {
            try (exchange) {
                receipts.add(exchange.getRequestBody().readAllBytes());
                exchange.sendResponseHeaders(200, -1);
            }
        });
        var pause = new AtomicBoolean();
        var reading = new CountDownLatch(1);
        var resume = new CompletableFuture<Void>();
        intake.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database()) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        if (pause.compareAndSet(true, false)) {
                            reading.countDown();
                            resume.orTimeout(8, TimeUnit.SECONDS).join();
                        }
                        return super.getConnection();
                    }
                }) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model = LlmSlsUsageExporterTest.registerModel(
                    db, "private-alias", "configured-model", "private-provider-key");
            var metrics = new PlatformRuntimeMetrics();
            var id = UUID.randomUUID().toString();
            var first = new LlmUsageStore.Key(id, 1);
            var second = new LlmUsageStore.Key(id, 2);
            var third = new LlmUsageStore.Key(id, 3);
            for (var key : List.of(first, second, third)) {
                assertThat(usage.begin(key, "private-caller", model, false, START.toEpochMilli()))
                        .isTrue();
            }
            usage.observeSettledUsage(key -> pause.set(key.equals(first)));
            try (var exporter =
                    new LlmS3UsageExporter(transport, usage, base, REGION, KEY, SECRET, TOKEN, 4, metrics.s3Export())) {
                // Hold the first single-key read until the next two attempts form a second batch.
                try {
                    assertThat(usage.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 1, null, 2), 19, 7L))
                            .isTrue();
                    assertThat(reading.await(4, TimeUnit.SECONDS)).isTrue();
                    assertThat(usage.finish(second, SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5), 19, 7L))
                            .isTrue();
                    assertThat(usage.finish(third, SUCCESS, new LlmUsageStore.Counts(5, 3, null, 13), 19, 7L))
                            .isTrue();
                    // Simulate loss between commit notification and asynchronous projection.
                    try (var connection = db.getConnection();
                            var delete = connection.prepareStatement(
                                    "DELETE FROM clever_llm_usage WHERE request_id=? AND attempt_no IN (1,2)")) {
                        delete.setString(1, id);
                        assertThat(delete.executeUpdate()).isEqualTo(2);
                    }
                } finally {
                    resume.complete(null);
                }
            }
            assertThat(receipts).hasSize(1);
            var lines = gunzip(receipts.remove()).lines().toList();
            assertThat(lines).hasSize(1);
            assertThat(lines.getFirst()).doesNotContain(id, "private-");
            assertThat(JSON.readTree(lines.getFirst()).path("total_tokens").longValue())
                    .isEqualTo(13);
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 1",
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 2",
                            "clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 0");
        } finally {
            intake.stop(0);
        }
    }

    @Test
    void deliversCommittedUsageDropsOverflowAndDrainsWithoutFollowingRedirects() throws Exception {
        var receipts = new LinkedBlockingQueue<Delivery>();
        var resume = new CountDownLatch(1);
        var accepted = new java.util.concurrent.atomic.AtomicBoolean();
        var intake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
        intake.createContext("/", exchange -> {
            try (exchange) {
                receipts.add(new Delivery(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI(),
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes()));
                if (accepted.compareAndSet(false, true)) {
                    try {
                        if (resume.await(4, TimeUnit.SECONDS)) exchange.sendResponseHeaders(200, -1);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    exchange.getResponseHeaders()
                            .set("Location", base.resolve("/redirect").toString());
                    exchange.sendResponseHeaders(307, -1);
                }
            }
        });
        intake.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model = LlmSlsUsageExporterTest.registerModel(
                    db, "private-alias", "configured-model", "private-provider-key");
            var metrics = new PlatformRuntimeMetrics();
            var counts = new LlmUsageStore.Counts(5, 3, 1L, 13, 2L);
            var keys = new java.util.ArrayList<LlmUsageStore.Key>();
            for (int i = 0; i < 4; i++) {
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                keys.add(key);
                assertThat(usage.begin(key, "private-caller", model, false, START.toEpochMilli()))
                        .isTrue();
            }
            // The settled projection prefers the database clock over the caller's start time.
            try (var connection = db.getConnection();
                    var update = connection.prepareStatement("UPDATE clever_llm_usage SET route_started_ms=?")) {
                update.setLong(1, START.toEpochMilli());
                assertThat(update.executeUpdate()).isEqualTo(keys.size());
            }
            Delivery first;
            try (var exporter =
                    new LlmS3UsageExporter(transport, usage, base, REGION, KEY, SECRET, TOKEN, 1, metrics.s3Export())) {
                try {
                    assertThat(usage.finish(keys.getFirst(), SUCCESS, counts, 19, 7L))
                            .isTrue();
                    assertThat(usage.finish(keys.getFirst(), SUCCESS, counts, 20, 9L))
                            .isFalse();
                    first = receipts.poll(4, TimeUnit.SECONDS);
                    assertThat(first).isNotNull();
                    assertThat(usage.finish(keys.get(1), SUCCESS, counts, 19, 7L))
                            .isTrue();
                    assertThat(usage.finish(keys.get(2), SUCCESS, counts, 19, 7L))
                            .isTrue();
                    assertThat(metrics.prometheus())
                            .contains("clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 1");
                } finally {
                    resume.countDown();
                }
            }
            assertThat(usage.finish(keys.getLast(), SUCCESS, counts, 19, 7L)).isTrue();
            assertThat(receipts).hasSize(1);
            var second = receipts.remove();
            assertThat(second.uri()).isNotEqualTo(first.uri());
            for (var delivery : List.of(first, second)) {
                assertThat(delivery.method()).isEqualTo("PUT");
                assertThat(delivery.uri().toString())
                        .matches("/clever/llm-usage/dt%3D2026-10-05/hh%3D11/[0-9a-f-]{36}\\.ndjson\\.gz");
                var headers = delivery.headers();
                assertThat(headers.getFirst("Content-Encoding")).isEqualTo("gzip");
                assertThat(headers.getFirst("Content-Type")).isEqualTo("application/x-ndjson");
                assertThat(headers.getFirst("If-None-Match")).isEqualTo("*");
                var date = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssX", Locale.ROOT)
                        .parse(headers.getFirst("x-amz-date"), Instant::from);
                var signed = LlmS3UsageExporter.signedHeaders(
                        base.resolve(delivery.uri()), delivery.body(), REGION, KEY, SECRET, TOKEN, date);
                signed.forEach((name, value) -> assertThat(headers.get(name)).containsExactly(value));
                var raw = gunzip(delivery.body());
                assertThat(raw)
                        .doesNotContain(
                                KEY,
                                SECRET,
                                TOKEN,
                                "private-",
                                keys.getFirst().requestId(),
                                keys.get(1).requestId());
                assertThat(raw.lines().toList()).hasSize(1);
                var event = JSON.readTree(raw);
                assertThat(event.path("model_id").asText()).isEqualTo("configured-model");
                assertThat(event.path("prompt_tokens").asLong()).isEqualTo(5);
                assertThat(event.path("completion_tokens").asLong()).isEqualTo(3);
                assertThat(event.path("total_tokens").isIntegralNumber()).isTrue();
                assertThat(event.path("total_tokens").longValue()).isEqualTo(13);
                assertThat(event.has("estimated_total_tokens")).isFalse();
                assertThat(event.path("cache_read_tokens").asLong()).isEqualTo(1);
                assertThat(event.path("cache_creation_tokens").asLong()).isEqualTo(2);
                assertThat(event.path("first_content_ns").asLong()).isEqualTo(7);
            }
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} 1",
                            "clever_llm_usage_export_failures_total{destination=\"aws_s3\"} 1",
                            "clever_llm_usage_export_dropped_total{destination=\"aws_s3\"} 1",
                            "clever_llm_usage_export_failures_total{destination=\"aliyun_sls\"} 0",
                            "clever_llm_usage_export_dropped_total{destination=\"datadog\"} 0");
        } finally {
            intake.stop(0);
        }
    }

    private record Delivery(String method, URI uri, Headers headers, byte[] body) {}

    private static String gunzip(byte[] body) throws IOException {
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
