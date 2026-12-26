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
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmCloudIdentityTest {
    private static final String MODE = "cloud_identity";
    private static final String KEY = "ASIAEXAMPLE123456789";
    private static final String SECRET = "s".repeat(40);
    private static final String GCS_TOKEN_PATH = "/computeMetadata/v1/instance/service-accounts/default/token";
    private static final Map<String, String> GOOGLE =
            Map.of("CLEVER_LLM_GCS_BUCKET", "example-bucket", "CLEVER_LLM_GCS_AUTH_MODE", MODE);
    private static final Map<String, String> AMAZON = Map.of(
            "CLEVER_LLM_S3_BUCKET",
            "example-bucket",
            "CLEVER_LLM_S3_REGION",
            "us-east-1",
            "CLEVER_LLM_S3_AUTH_MODE",
            MODE);
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final List<JdbcLlmUsageStore.SettledUsage> EVENTS = List.of(new JdbcLlmUsageStore.SettledUsage(
            "CHAT", "openai", "safe-model", false, false, 0, "SUCCESS", "reported", 19, 7L, 5L, 3L, null, null, null));

    @Test
    void onlyNativeSinksAcceptExplicitCloudIdentityAndNeverMixConfiguredKeysOrCustomUploads() throws Exception {
        for (String mode : List.of(MODE, "ambient", "CLOUD_IDENTITY", " ")) {
            assertThatThrownBy(() ->
                            LlmObjectUsageExporter.azure(Map.of("CLEVER_LLM_AZURE_BLOB_AUTH_MODE", mode), TARGETS))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() ->
                            LlmObjectUsageExporter.compatible(Map.of("CLEVER_LLM_S3_COMPAT_AUTH_MODE", mode), TARGETS))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var googleOrigin = URI.create("https://storage.googleapis.com");
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            var usage = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            assertThatThrownBy(() ->
                            LlmObjectUsageExporter.gcs(Map.of("CLEVER_LLM_GCS_AUTH_MODE", MODE), http, googleOrigin))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() ->
                            LlmS3UsageExporter.from(Map.of("CLEVER_LLM_S3_AUTH_MODE", MODE), http, usage, metrics))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(LlmObjectUsageExporter.compatible(
                            Map.of("CLEVER_LLM_S3_COMPAT_AUTH_MODE", "credential_ref"), TARGETS))
                    .isNull();
            assertThat(LlmObjectUsageExporter.azure(
                            Map.of("CLEVER_LLM_AZURE_BLOB_AUTH_MODE", "credential_ref"), TARGETS))
                    .isNull();
            assertThatThrownBy(() -> LlmObjectUsageExporter.gcs(
                            Map.of("CLEVER_LLM_GCS_AUTH_MODE", "ambiguous"), http, googleOrigin))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String key : List.of("CLEVER_LLM_GCS_ENDPOINT", "CLEVER_LLM_GCS_SERVICE_ACCOUNT_JSON")) {
                var invalid = new HashMap<>(GOOGLE);
                invalid.put(key, "https://secret.invalid");
                assertThatThrownBy(() -> LlmObjectUsageExporter.gcs(invalid, http, googleOrigin))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("secret.invalid");
            }
            assertThatThrownBy(() -> LlmS3UsageExporter.from(
                            Map.of("CLEVER_LLM_S3_AUTH_MODE", "ambiguous"), http, usage, metrics))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String key : List.of(
                    "CLEVER_LLM_S3_ENDPOINT",
                    "CLEVER_LLM_S3_ACCESS_KEY_ID",
                    "CLEVER_LLM_S3_SECRET_ACCESS_KEY",
                    "CLEVER_LLM_S3_SESSION_TOKEN")) {
                var invalid = new HashMap<>(AMAZON);
                invalid.put(key, "https://secret.invalid");
                assertThatThrownBy(() -> LlmS3UsageExporter.from(invalid, http, usage, metrics))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageNotContaining("secret.invalid");
            }
            assertThat(LlmObjectUsageExporter.gcs(GOOGLE, http, googleOrigin)).isNotNull();
        }
    }

    @Test
    void closesTheIdentityClientOnceWhenTheWorkerExitsWithoutDeliveries() throws Exception {
        var closes = new AtomicInteger();
        var wire = new LlmUsageExportWorker.TimedWire() {
            @Override
            public ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events, long deadline) {
                throw new AssertionError();
            }

            @Override
            public void close() {
                closes.incrementAndGet();
            }
        };
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database());
                var worker = LlmObjectUsageExporter.start(
                        "gcs", http, new JdbcLlmUsageStore(db), wire, new PlatformRuntimeMetrics().gcsExport())) {
            assertThat(closes.get()).isZero();
        }
        assertThat(closes.get()).isOne();
    }

    @Test
    @Timeout(20)
    void gcsRejectsInvalidMetadataAndExpiredBudgetsWithoutSendingTokensOrFollowingRedirects() throws Exception {
        var requests = new AtomicInteger();
        var redirects = new AtomicInteger();
        var reply = new AtomicReference<>("missing");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext(GCS_TOKEN_PATH, exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                var mode = reply.get();
                var body = "{\"access_token\":\"fixture-private\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
                if (mode.equals("malformed")) body = "[]";
                if (mode.equals("mixed")) body = body.replace("{", "{\"error\":\"fixture-private\",");
                if (mode.equals("oversize")) body = " ".repeat(33000) + body;
                if (!mode.equals("missing")) exchange.getResponseHeaders().add("Metadata-Flavor", "Google");
                if (mode.equals("duplicate")) exchange.getResponseHeaders().add("Metadata-Flavor", "Google");
                if (mode.equals("redirect")) exchange.getResponseHeaders().set("Location", origin + "/other");
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                var payload = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(mode.equals("redirect") ? 302 : 200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.createContext("/other", exchange -> {
            try (exchange) {
                redirects.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var wire = LlmObjectUsageExporter.gcs(GOOGLE, http, origin)) {
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime())).isInstanceOf(HttpTimeoutException.class);
            assertThat(requests.get()).isZero();
            for (String invalid : List.of("missing", "duplicate", "malformed", "oversize", "redirect", "mixed")) {
                reply.set(invalid);
                assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
                        .isInstanceOfAny(IOException.class, OpenAiApi.Failure.class)
                        .hasMessageNotContaining("fixture-private");
            }
            assertThat(requests.get()).isEqualTo(6);
            assertThat(redirects.get()).isZero();
            reply.set("valid");
            assertThat(wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                            .headers())
                    .containsEntry("authorization", "Bearer fixture-private");
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime())).isInstanceOf(HttpTimeoutException.class);
            assertThat(requests.get()).isEqualTo(7);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void awsCloudSelectionIsLazyAndExplicitCredentialsRemainTheDefault() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            var usage = new JdbcLlmUsageStore(db);
            var env = new HashMap<>(AMAZON);
            env.put("AWS_ACCESS_KEY_ID", KEY);
            env.put("AWS_SECRET_ACCESS_KEY", SECRET);
            env.put("AWS_SESSION_TOKEN", "test-session");
            try (var exporter = LlmS3UsageExporter.from(env, http, usage, metrics)) {
                assertThat(exporter).isNotNull();
            }
            env.remove("CLEVER_LLM_S3_AUTH_MODE");
            assertThatThrownBy(() -> LlmS3UsageExporter.from(env, http, usage, metrics))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(KEY)
                    .hasMessageNotContaining(SECRET);
            assertThat(LlmS3UsageExporter.from(
                            Map.of("AWS_ACCESS_KEY_ID", KEY, "AWS_SECRET_ACCESS_KEY", SECRET), http, usage, metrics))
                    .isNull();
            try (var metadata = LlmS3UsageExporter.from(AMAZON, http, usage, metrics)) {
                assertThat(metadata).isNotNull();
            }
        }
    }

    @Test
    @Timeout(25)
    void nativeGcsAcquiresBoundedMetadataTokensAndSettledUploadsNeverReplay() throws Exception {
        var tokens = new AtomicInteger();
        var puts = new AtomicInteger();
        var metadata = new LinkedBlockingQueue<Boolean>();
        var uploads = new LinkedBlockingQueue<String>();
        var headers = new LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext(GCS_TOKEN_PATH, exchange -> {
            try (exchange) {
                metadata.add(exchange.getRequestMethod().equals("GET")
                        && exchange.getRequestURI().getRawQuery() == null
                        && exchange.getRequestHeaders().get("Metadata-Flavor").equals(List.of("Google"))
                        && exchange.getRequestHeaders().getFirst("Authorization") == null);
                var payload = ("{\"access_token\":\"fixture-" + tokens.incrementAndGet()
                                + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Metadata-Flavor", "Google");
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.createContext("/example-bucket/", exchange -> {
            try (exchange;
                    var encoded = new GZIPInputStream(
                            new ByteArrayInputStream(exchange.getRequestBody().readAllBytes()))) {
                int n = puts.incrementAndGet();
                headers.add(exchange.getRequestMethod() + " "
                        + exchange.getRequestHeaders().getFirst("Authorization") + " "
                        + exchange.getRequestHeaders().getFirst("x-goog-if-generation-match"));
                exchange.sendResponseHeaders(n == 2 ? 401 : n == 3 ? 403 : 200, -1);
                uploads.add(new String(encoded.readAllBytes(), StandardCharsets.UTF_8));
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            var model = LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider");
            var wire = LlmObjectUsageExporter.gcs(GOOGLE, http, origin);
            assertThat(tokens.get()).isZero();
            try (var worker = LlmObjectUsageExporter.start("gcs", http, usage, wire, metrics.gcsExport())) {
                for (int attempt = 1; attempt <= 4; attempt++) {
                    var id = UUID.randomUUID().toString();
                    var key = new LlmUsageStore.Key(id, 1);
                    assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(5, 3, 1L, 8), 19, 7L))
                            .isTrue();
                    assertThat(uploads.poll(4, TimeUnit.SECONDS))
                            .contains("safe-model", "\"total_tokens\":8")
                            .doesNotContain(id, "private", "fixture", "Bearer", "Metadata-Flavor");
                }
            }
            assertThat(puts.get()).isEqualTo(4);
            assertThat(tokens.get()).isEqualTo(2);
            assertThat(metadata).containsExactly(true, true);
            assertThat(headers)
                    .containsExactly(
                            "PUT Bearer fixture-1 0",
                            "PUT Bearer fixture-1 0",
                            "PUT Bearer fixture-2 0",
                            "PUT Bearer fixture-2 0");
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"gcs\"} 2",
                            "clever_llm_usage_export_delivered_total{destination=\"gcs\"} 2")
                    .doesNotContain("fixture", "Bearer", "private-caller");
        } finally {
            server.stop(0);
        }
    }
}
