package icu.funkye.clever.llm;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmUsageExportWorker.TimedWire;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.llm.LlmObjectUsageExporter.*;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmObjectUsageExporterTest {
    private static final URI GCS = URI.create("https://storage.googleapis.com");
    private static final String ACCOUNT = "exampleaccount";
    private static final String AZURE_KEY =
            "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+Pw==";
    private static final SecretKeySpec SIGNER =
            new SecretKeySpec(Base64.getDecoder().decode(AZURE_KEY), "HmacSHA256");
    private static final Map<String, String> AZURE = Map.of(
            "CLEVER_LLM_AZURE_BLOB_ACCOUNT", ACCOUNT,
            "CLEVER_LLM_AZURE_BLOB_CONTAINER", "example-container",
            "CLEVER_LLM_AZURE_BLOB_ACCOUNT_KEY", AZURE_KEY);
    private static final String GCS_ENDPOINT = "CLEVER_LLM_GCS_ENDPOINT";
    private static final String AZURE_ENDPOINT = "CLEVER_LLM_AZURE_BLOB_ENDPOINT";
    private static final String ENDPOINT = "CLEVER_LLM_S3_COMPAT_ENDPOINT";
    private static final Map<String, String> COMPAT = Map.of(
            ENDPOINT,
            "https://127.0.0.1:9443/",
            "CLEVER_LLM_S3_COMPAT_BUCKET",
            "example-bucket",
            "CLEVER_LLM_S3_COMPAT_REGION",
            "auto",
            "CLEVER_LLM_S3_COMPAT_ACCESS_KEY_ID",
            "fixtureKey",
            "CLEVER_LLM_S3_COMPAT_SECRET_ACCESS_KEY",
            "fixtureSecret",
            "CLEVER_LLM_S3_COMPAT_SESSION_TOKEN",
            "fixtureSession");
    private static final UpstreamTargetPolicy ALLOW = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final List<JdbcLlmUsageStore.SettledUsage> EVENTS = List.of(new JdbcLlmUsageStore.SettledUsage(
            "CHAT", "openai", "safe-model", false, false, 0, "SUCCESS", "reported", 19, 7L, 5L, 3L, null, null, null));
    private static KeyPair rsa;

    @BeforeAll
    static void keys() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        rsa = generator.generateKeyPair();
    }

    @Test
    void rejectsAnUnlistedPrivateAddressBeforeBuildingTheSignedPut() {
        var wire = compatible(COMPAT, new UpstreamTargetPolicy(Set.of(), false));
        assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("private-host allowlist")
                .hasMessageNotContaining("fixture");
    }

    @Test
    void gcsEndpointAloneFailsClosedWithoutOtherSettings() {
        assertThatThrownBy(() -> gcs(Map.of(GCS_ENDPOINT, "https://127.0.0.1:9443/"), null, GCS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasNoCause();
    }

    @Test
    void gcsEndpointWithValidCredentialsRejectsUnsafeEndpointsWithoutSecrets() {
        var google = new HashMap<>(googleSettings("https://oauth2.googleapis.com/token"));
        google.put(GCS_ENDPOINT, "https://127.0.0.1:9443/");
        assertThat(gcs(google, null, GCS)).isNotNull();
        for (String invalid : List.of(
                "http://127.0.0.1:9443/",
                "ftp://storage.googleapis.com/",
                "https://private-user:private-pass@storage.googleapis.com/",
                "https://storage.googleapis.com/private-path",
                "https://storage.googleapis.com/prefix/",
                "https://storage.googleapis.com:0/",
                "https://storage.googleapis.com:65536/",
                "https://storage.googleapis.com:private-port/",
                "https://storage.googleapis.com/?q=private-query",
                "https://storage.googleapis.com/#private-fragment",
                "https://bad_host/",
                "https://",
                "not a uri",
                " https://storage.googleapis.com/")) {
            var settings = new HashMap<>(google);
            settings.put(GCS_ENDPOINT, invalid);
            assertThatThrownBy(() -> gcs(settings, null, GCS))
                    .as("endpoint %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("PRIVATE KEY")
                    .hasMessageNotContaining("private-")
                    .hasMessageNotContaining("iam.gserviceaccount.com")
                    .hasNoCause();
        }
    }

    @Test
    void gcsCustomEndpointIsRejectedByThePrivateHostAllowlistBeforeTokenAcquisition() {
        var google = new HashMap<>(googleSettings("https://oauth2.googleapis.com/token"));
        google.put(GCS_ENDPOINT, "https://127.0.0.1:9443/");
        var wire = gcs(google, null, GCS);
        // The policy must reject the target before OAuth can touch the null transport.
        assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("private-host allowlist")
                .hasMessageNotContaining("PRIVATE KEY")
                .hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "https://127.0.0.1:9443/"})
    void gcsNeverRenewsAnExpiredDeliveryBudgetForAnAllowedDestination(String endpoint) {
        var settings = new HashMap<>(googleSettings("https://oauth2.googleapis.com/token"));
        settings.put(GCS_ENDPOINT, endpoint);
        var wire = gcs(settings, null, GCS, ALLOW);
        assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() - 1))
                .isInstanceOf(java.net.http.HttpTimeoutException.class);
    }

    @Test
    void customStorageOriginCannotRedirectTheGoogleTokenExchange() {
        var settings = new HashMap<>(googleSettings("http://127.0.0.1:9443/token"));
        settings.put(GCS_ENDPOINT, "https://127.0.0.1:9443");
        assertThatThrownBy(() -> gcs(settings, null, GCS, ALLOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid GCS service-account credential")
                .hasNoCause();
    }

    @Test
    void aFailedOrExpiredTokenDoesNotAuthorizeNewUploads() throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/token", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                var response =
                        switch (requests.incrementAndGet()) {
                            case 1 -> "{\"access_token\":\"invalid\",\"expires_in\":3600}";
                            case 2 ->
                                "{\"access_token\":\"private-denied\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"error\":\"invalid_grant\"}";
                            case 3 -> "{\"access_token\":\"short\",\"token_type\":\"Bearer\",\"expires_in\":1}";
                            default -> "{\"access_token\":\"fresh\",\"token_type\":\"Bearer\",\"expires_in\":3600}";
                        };
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1))) {
            var wire = gcs(googleSettings(origin + "/token"), http, origin);
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() - 1))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
            assertThat(requests.get()).isZero();
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)))
                    .isInstanceOf(OpenAiApi.Failure.class)
                    .hasMessageNotContaining("private-denied");
            for (String expected : List.of("short", "fresh", "fresh")) {
                var put = wire.request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2));
                assertThat(put.headers()).containsEntry("authorization", "Bearer " + expected);
            }
            assertThat(requests.get()).isEqualTo(4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelledJdbcReadCannotStartGcsTokenExchangeOrUploadAfterClose() throws Exception {
        var requests = new LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getPath());
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(500, -1);
            }
        });
        server.start();
        var pauseRead = new AtomicBoolean();
        var reading = new CompletableFuture<Thread>();
        var resume = new CompletableFuture<Void>();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database()) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        if (pauseRead.compareAndSet(true, false)) {
                            reading.complete(Thread.currentThread());
                            resume.orTimeout(8, TimeUnit.SECONDS).join();
                            // Simulate a driver that consumes interruption and still completes the read.
                            Thread.interrupted();
                        }
                        return super.getConnection();
                    }
                };
                var closer = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            usage.observeSettledUsage(key -> pauseRead.set(true));
            var model =
                    LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider-key");
            var metrics = new PlatformRuntimeMetrics();
            var wire = gcs(googleSettings(origin + "/token"), http, origin);
            try (var worker = start("gcs", http, usage, wire, metrics.gcsExport())) {
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                        .isTrue();
                assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(5, 3, 1L, 8), 19, 7L))
                        .isTrue();
                Thread reader;
                try {
                    reader = reading.get(3, TimeUnit.SECONDS);
                    // Force the cancellation path without waiting out the normal drain period.
                    closer.submit(() -> {
                                Thread.currentThread().interrupt();
                                assertThatThrownBy(worker::close).isInstanceOf(InterruptedException.class);
                            })
                            .get(3, TimeUnit.SECONDS);
                } finally {
                    resume.complete(null);
                }
                assertThat(reader.join(Duration.ofSeconds(4))).isTrue();
                assertThat(requests).isEmpty();
                assertThat(metrics.prometheus())
                        .contains(
                                "clever_llm_usage_export_dropped_total{destination=\"gcs\"} 1",
                                "clever_llm_usage_export_failures_total{destination=\"gcs\"} 0",
                                "clever_llm_usage_export_delivered_total{destination=\"gcs\"} 0");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectedGcsTokenIsRefreshedForTheNextBatchButForbiddenUploadsDoNotRefreshOrReplay() throws Exception {
        var exchanges = new AtomicInteger();
        var puts = new AtomicInteger();
        var receipts = new LinkedBlockingQueue<Boolean>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/token", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body =
                        """
                        {"access_token":"fixture-%d","token_type":"Bearer","expires_in":3600}
                        """
                                .formatted(exchanges.incrementAndGet())
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/google-usage/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                int attempt = puts.incrementAndGet();
                String expected = attempt == 1 ? "Bearer fixture-1" : "Bearer fixture-2";
                boolean correctToken =
                        expected.equals(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.sendResponseHeaders(attempt == 1 ? 401 : attempt < 4 ? 403 : 200, -1);
                receipts.add(correctToken);
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model =
                    LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider-key");
            var metrics = new PlatformRuntimeMetrics();
            var wire = gcs(googleSettings(origin + "/token"), http, origin);
            try (var worker = start("gcs", http, usage, wire, metrics.gcsExport())) {
                for (int batch = 1; batch <= 4; batch++) {
                    var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(5, 3, 1L, 8), 19, 7L))
                            .isTrue();
                    assertThat(receipts.poll(4, TimeUnit.SECONDS))
                            .as("expected GCS token for batch %d", batch)
                            .isTrue();
                }
            }
            assertThat(exchanges.get()).isEqualTo(2);
            assertThat(puts.get()).isEqualTo(4);
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"gcs\"} 3",
                            "clever_llm_usage_export_delivered_total{destination=\"gcs\"} 1")
                    .doesNotContain("fixture-", "Bearer");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void eachObjectSinkRejectsPartialOrUnsafeKeyOptionsBeforeAttemptingIdentityAcquisition() {
        for (String sink : List.of("S3", "S3_COMPAT", "GCS", "AZURE_BLOB")) {
            String base = "CLEVER_LLM_" + sink + "_";
            var configured = new HashMap<>(
                    switch (sink) {
                        case "S3" ->
                            Map.of(
                                    base + "BUCKET",
                                    "example-bucket",
                                    base + "REGION",
                                    "us-east-1",
                                    base + "AUTH_MODE",
                                    "cloud_identity");
                        case "S3_COMPAT" -> COMPAT;
                        case "GCS" -> Map.of(base + "BUCKET", "example-bucket", base + "AUTH_MODE", "cloud_identity");
                        case "AZURE_BLOB" -> AZURE;
                        default -> throw new AssertionError();
                    });
            for (String invalid : List.of("br", "GZIP", "none ", "invalid-secret")) {
                configured.put(base + "COMPRESSION", invalid);
                assertInvalidFormat(sink, configured);
            }
            configured.remove(base + "COMPRESSION");
            for (String prefix : List.of(
                    "",
                    "a/./b",
                    "a//b",
                    "..",
                    "../bucket",
                    "a/..",
                    "//host/?p",
                    "invalid-secret%2Fok",
                    "s3://invalid-secret",
                    "a\nb",
                    "a\\b",
                    "a".repeat(65),
                    "a/".repeat(16) + "z",
                    "a/".repeat(257))) {
                configured.put(base + "PREFIX", prefix);
                assertInvalidFormat(sink, configured);
            }
            assertInvalidFormat(sink, Map.of(base + "PREFIX", "custom"));
            assertInvalidFormat(sink, Map.of(base + "COMPRESSION", "none"));
        }
    }

    private static void assertInvalidFormat(String sink, Map<String, String> settings) {
        assertThatThrownBy(() -> {
                    switch (sink) {
                        case "S3" -> LlmS3UsageExporter.wire(settings, null, null);
                        case "S3_COMPAT" -> compatible(settings, ALLOW);
                        case "GCS" -> gcs(settings, null, GCS);
                        case "AZURE_BLOB" -> azure(settings, ALLOW);
                        default -> throw new AssertionError();
                    }
                })
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("invalid-secret")
                .hasNoCause();
    }

    @Test
    void supplementalObjectsKeepDestinationSpecificPathsAndPreconditions() throws Exception {
        var settings = new HashMap<>(COMPAT);
        settings.putAll(AZURE);
        settings.put("CLEVER_LLM_S3_COMPAT_COMPRESSION", "none");
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", "//analytics/env=prod//");
        settings.put("CLEVER_LLM_S3_COMPAT_CACHE_EVENTS", "true");
        var compatible = (LlmUsageObjectFormat.Upload) compatible(settings, ALLOW);
        assertThat(compatible.format().cacheEvents()).isTrue();
        assertThat(((LlmUsageObjectFormat.Upload) azure(settings, ALLOW))
                        .format()
                        .cacheEvents())
                .isFalse();
        settings.put("CLEVER_LLM_AZURE_BLOB_CACHE_EVENTS", "true");
        var azure = (LlmUsageObjectFormat.Upload) azure(settings, ALLOW);
        assertThat(azure.format().cacheEvents()).isTrue();
        var hits = List.<LlmUsageObjectEvents.Event>of(new LlmUsageObjectEvents.CacheHit(0, true, null));
        var plain = compatible.supplemental(hits, Long.MAX_VALUE);
        var zipped = azure.supplemental(hits, Long.MAX_VALUE);
        assertThat(plain.target().getRawPath())
                .matches(
                        "/example-bucket/analytics/env%3Dprod/cache_hit/dt%3D1970-01-01/hh%3D00/[0-9a-f-]{36}\\.ndjson");
        assertThat(zipped.target().getRawPath())
                .startsWith("/example-container/clever/llm-usage/cache_hit/dt%3D1970-01-01/")
                .endsWith(".ndjson.gz");
        assertThat(plain.headers()).containsEntry("if-none-match", "*").doesNotContainKey("content-encoding");
        assertThat(zipped.headers()).containsEntry("if-none-match", "*").containsEntry("content-encoding", "gzip");
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(zipped.body()))) {
            assertThat(stream.readAllBytes()).isEqualTo(plain.body());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void supplementalSubscriptionsAreIndependentAcrossCustomOrigins(boolean azureJobs) throws Exception {
        var settings = new HashMap<>(COMPAT);
        settings.putAll(AZURE);
        settings.put(AZURE_ENDPOINT, "https://127.0.0.1:9443");
        settings.put("CLEVER_LLM_S3_COMPAT_COMPRESSION", "none");
        settings.put("CLEVER_LLM_S3_COMPAT_" + (azureJobs ? "CACHE_EVENTS" : "JOB_EVENTS"), "true");
        settings.put("CLEVER_LLM_AZURE_BLOB_" + (azureJobs ? "JOB_EVENTS" : "CACHE_EVENTS"), "true");
        var received = new LinkedBlockingQueue<Delivery>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/", exchange -> {
            try (exchange) {
                received.add(new Delivery(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(201, -1);
            }
        });
        server.start();
        var metrics = new PlatformRuntimeMetrics();
        try (var db = new HikariDataSource(LlmSlsUsageExporterTest.database());
                var http = new ApacheLlmTransport(2, Duration.ofSeconds(1))) {
            // No schema. Neither event is allowed to depend on a settled usage row.
            var usage = new JdbcLlmUsageStore(db);
            try (var first = start(
                            "compatible",
                            http,
                            usage,
                            supplementalLoopback(compatible(settings, ALLOW), origin),
                            metrics.compatibleS3Export());
                    var second = start(
                            "azure",
                            http,
                            usage,
                            supplementalLoopback(azure(settings, ALLOW), origin),
                            metrics.azureBlobExport())) {
                var cached = GatewayResponse.json(200, "{\"content\":\"private-prompt\"}");
                LlmUsageObjectEvents.cacheHit(usage, cached, cached, false, RequestAbortSignal.NONE);
                usage.objectEvents()
                        .jobTerminal(
                                "batch",
                                new LlmJobStore.Snapshot(
                                        "{\"payload\":\"private-prompt\"}", "failed", true, 5L, 0L, null, null));
            }
        } finally {
            server.stop(0);
        }
        assertThat(received).hasSize(2);
        for (Delivery item : received) {
            boolean isAzure = item.path().startsWith("/example-container/");
            boolean job = isAzure == azureJobs;
            String type = job ? "job_terminal" : "cache_hit";
            assertThat(item.method()).isEqualTo("PUT");
            assertThat(item.path())
                    .startsWith((isAzure ? "/example-container/" : "/example-bucket/") + "clever/llm-usage/" + type
                            + "/dt=");
            assertThat(item.headers().getFirst("If-None-Match")).isEqualTo("*");
            assertThat(item.headers().getFirst("Content-Encoding")).isEqualTo(isAzure ? "gzip" : null);
            try (var raw = new ByteArrayInputStream(item.body());
                    var body = isAzure ? new GZIPInputStream(raw) : raw) {
                String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(text.lines().count()).isOne();
                assertThat(text).doesNotContain("private-prompt", "fixture", AZURE_KEY);
                var row = JSON.readTree(text);
                assertThat(row.path("event_type").asText()).isEqualTo(type);
                assertThat(row.has("cache_layer")).isEqualTo(!job);
                assertThat(row.has("job_kind")).isEqualTo(job);
            }
        }
        assertThat(metrics.prometheus())
                .contains(
                        "clever_llm_usage_export_delivered_total{destination=\"azure_blob\"} 1\n",
                        "clever_llm_usage_export_delivered_total{destination=\"s3_compatible\"} 1\n");
    }

    private static TimedWire supplementalLoopback(TimedWire wire, URI origin) {
        var upload = (LlmUsageObjectFormat.Upload) wire;
        return upload.format()
                .objectWire(
                        (path, body, deadline) -> {
                            var request = upload.delegate().request(path, body, deadline);
                            assertThat(request.target().resolve("/")).isEqualTo(URI.create("https://127.0.0.1:9443/"));
                            return new ApacheLlmTransport.Request(
                                    origin.resolve(request.target().getRawPath()),
                                    request.headers(),
                                    request.body(),
                                    request.contentType(),
                                    request.method());
                        },
                        upload.customTarget());
    }

    @Test
    void objectPrefixesStayUnderTheSelectedBucketAndOnlyTheConfiguredSinkChanges() throws Exception {
        var settings = new HashMap<>(COMPAT);
        settings.putAll(AZURE);
        settings.put("CLEVER_LLM_S3_COMPAT_COMPRESSION", "none");
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", "//analytics/env=prod//");
        var uncompressed = compatible(settings, ALLOW).request(EVENTS, Long.MAX_VALUE);
        assertThat(uncompressed.target().getRawPath())
                .matches("/example-bucket/analytics/env%3Dprod/dt%3D1970-01-01/hh%3D00/[0-9a-f-]{36}\\.ndjson");
        assertThat(uncompressed.headers()).doesNotContainKey("content-encoding").containsEntry("if-none-match", "*");
        assertThat(uncompressed.headers().get("authorization")).doesNotContain("content-encoding");
        var raw = new String(uncompressed.body(), StandardCharsets.UTF_8);
        assertThat(raw).endsWith("\n").doesNotContain("fixture");
        var compressed = azure(settings, ALLOW).request(EVENTS, Long.MAX_VALUE);
        assertThat(compressed.target().getRawPath())
                .startsWith("/example-container/clever/llm-usage/")
                .endsWith(".ndjson.gz");
        assertThat(compressed.headers()).containsEntry("content-encoding", "gzip");
        try (var zipped = new GZIPInputStream(new ByteArrayInputStream(compressed.body()))) {
            assertThat(zipped.readAllBytes()).isEqualTo(uncompressed.body());
        }
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", "/");
        settings.put("CLEVER_LLM_S3_COMPAT_COMPRESSION", "gzip");
        assertThat(compatible(settings, ALLOW)
                        .request(EVENTS, Long.MAX_VALUE)
                        .target()
                        .getRawPath())
                .startsWith("/example-bucket/dt%3D1970-01-01/")
                .endsWith(".ndjson.gz");
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", "a".repeat(64) + "/data");
        assertThat(compatible(settings, ALLOW)
                        .request(EVENTS, Long.MAX_VALUE)
                        .target()
                        .getRawPath())
                .startsWith("/example-bucket/" + "a".repeat(64) + "/data/dt%3D");
    }

    @Test
    void prefixAndCompressionAreIndependentAndBoundTheRawLengthBeforeTrimmingSlashes() throws Exception {
        var settings = new HashMap<>(COMPAT);
        settings.put("CLEVER_LLM_S3_COMPAT_COMPRESSION", "none");
        assertThat(compatible(settings, ALLOW)
                        .request(EVENTS, Long.MAX_VALUE)
                        .target()
                        .getRawPath())
                .startsWith("/example-bucket/clever/llm-usage/")
                .endsWith(".ndjson");
        settings.remove("CLEVER_LLM_S3_COMPAT_COMPRESSION");
        String prefix = ("a".repeat(31) + "/").repeat(16);
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", prefix);
        assertThat(compatible(settings, ALLOW)
                        .request(EVENTS, Long.MAX_VALUE)
                        .target()
                        .getRawPath())
                .startsWith("/example-bucket/" + prefix + "dt%3D")
                .endsWith(".ndjson.gz");
        settings.put("CLEVER_LLM_S3_COMPAT_PREFIX", prefix + "/");
        assertInvalidFormat("S3_COMPAT", settings);
    }

    @Test
    void signsPlainAzureObjectsIncludingTheEmptyContentEncodingField() {
        var target = URI.create(
                "https://exampleaccount.blob.core.windows.net/example-container/data/v2/dt%3D2026-10-05/hh%3D11/object.ndjson");
        // Independent Python hashlib and hmac vector over the uncompressed bytes.
        var signed = azureHeaders(
                target,
                "{}\n".getBytes(StandardCharsets.UTF_8),
                ACCOUNT,
                SIGNER,
                Instant.parse("2026-10-05T11:12:13Z"),
                false);
        assertThat(signed)
                .doesNotContainKey("content-encoding")
                .containsEntry("content-md5", "ioBVTJHZ/KisuC8CPeAvEQ==")
                .containsEntry(
                        "authorization", "SharedKey exampleaccount:LGG5f7X/o16p+NMPoOS+tMEWlAKJ8tDJXirNIQfyoEA=");
    }

    @Test
    void azureSharedKeySignsEncodedPathAndPreconditionWithAnIndependentVector() {
        var uri = URI.create(
                "https://exampleaccount.blob.core.windows.net/example-container/clever/llm-usage/dt%3D2026-10-05/hh%3D11/object.ndjson.gz");
        var bytes = HexFormat.of().parseHex("1f8b08000000000002ffabaee5020006b0a1dd03000000");
        // Independent Python hmac/hashlib calculation for the exact gzip entity and date.
        assertThat(azureHeaders(uri, bytes, ACCOUNT, SIGNER, Instant.parse("2026-10-05T11:12:13Z")))
                .containsEntry("content-md5", "45gcoQFpoxnVqgYr9DpfoQ==")
                .containsEntry("if-none-match", "*")
                .containsEntry("x-ms-blob-type", "BlockBlob")
                .containsEntry("x-ms-date", "Mon, 05 Oct 2026 11:12:13 GMT")
                .containsEntry(
                        "authorization", "SharedKey exampleaccount:+LeNoHCeBtNQDRqYrysjhlYrO4jr/nIS8dnHsrwN9I8=");
    }

    @Test
    void emptySettingsDisableAndPartialOrUnsafeSettingsFailClosedWithoutCredentials() {
        assertThat(compatible(Map.of("CLEVER_LLM_S3_ACCESS_KEY_ID", "ignored"), ALLOW))
                .isNull();
        assertThat(gcs(Map.of(), null, GCS)).isNull();
        assertThat(azure(Map.of(), ALLOW)).isNull();
        var google = googleSettings("https://oauth2.googleapis.com/token");
        assertThat(gcs(google, null, GCS)).isNotNull();
        for (String field : COMPAT.keySet()) {
            var partial = new HashMap<>(COMPAT);
            partial.remove(field);
            if (field.endsWith("SESSION_TOKEN")) {
                assertThat(compatible(partial, ALLOW)).isNotNull();
                continue;
            }
            assertThatThrownBy(() -> compatible(partial, ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("fixture")
                    .hasNoCause();
        }
        for (String invalid : List.of(
                "http://private.example",
                "https://fixtureKey@host",
                "https://host:0",
                "https://host:65536",
                "https://host/prefix",
                "https://host?q=fixtureSecret",
                "https://host#fragment",
                "https://host:\r\nfixture")) {
            var settings = new HashMap<>(COMPAT);
            settings.put(ENDPOINT, invalid);
            assertThatThrownBy(() -> compatible(settings, ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("fixture")
                    .hasNoCause();
        }
        for (String field : AZURE.keySet()) {
            var settings = new HashMap<>(AZURE);
            settings.put(field, "private-/bad");
            assertThatThrownBy(() -> azure(settings, ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("private-")
                    .hasMessageNotContaining(AZURE_KEY)
                    .hasNoCause();
        }
        for (String field : google.keySet()) {
            var settings = new HashMap<>(google);
            settings.remove(field);
            assertThatThrownBy(() -> gcs(settings, null, GCS))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("PRIVATE KEY")
                    .hasNoCause();
        }
        for (String token : List.of("https://untrusted.example/token", "http://127.0.0.1:8080/token"))
            assertThatThrownBy(() -> gcs(googleSettings(token), null, GCS))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("PRIVATE KEY")
                    .hasNoCause();
    }

    @Test
    void validatesEachDestinationIndependentlyAndNormalizesDefaultHttpsPorts() throws Exception {
        for (var field : COMPAT.keySet()) {
            assertThatThrownBy(() -> compatible(Map.of(field, "private-value"), ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("private-value");
        }
        for (var endpoint : List.of("https://bad_host", "https://host:", "https://" + "a".repeat(2048))) {
            var config = new HashMap<>(COMPAT);
            config.put(ENDPOINT, endpoint);
            assertThatThrownBy(() -> compatible(config, ALLOW)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var endpoint : List.of("https://127.0.0.1", "https://127.0.0.1:443")) {
            var config = new HashMap<>(COMPAT);
            config.put(ENDPOINT, endpoint);
            config.remove("CLEVER_LLM_S3_COMPAT_SESSION_TOKEN");
            var upload = compatible(config, ALLOW).request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
            assertThat(upload.target().getRawAuthority()).isEqualTo("127.0.0.1");
            assertThat(upload.headers()).doesNotContainKey("x-amz-security-token");
        }
        for (var setting : Map.of(
                        "CLEVER_LLM_S3_COMPAT_SESSION_TOKEN", "secret invalid", "CLEVER_LLM_S3_COMPAT_BUCKET", "a..b")
                .entrySet()) {
            var config = new HashMap<>(COMPAT);
            config.put(setting.getKey(), setting.getValue());
            assertThatThrownBy(() -> compatible(config, ALLOW)).isInstanceOf(IllegalArgumentException.class);
        }
        var google = new HashMap<>(googleSettings("https://oauth2.googleapis.com/token"));
        assertThatThrownBy(() -> gcs(google, null, URI.create("https://untrusted.example")))
                .isInstanceOf(IllegalArgumentException.class);
        google.put("CLEVER_LLM_GCS_BUCKET", "a..b");
        assertThatThrownBy(() -> gcs(google, null, GCS)).isInstanceOf(IllegalArgumentException.class);
        var azureConfig = new HashMap<>(AZURE);
        azureConfig.put("CLEVER_LLM_AZURE_BLOB_CONTAINER", "a--b");
        assertThatThrownBy(() -> azure(azureConfig, ALLOW)).isInstanceOf(IllegalArgumentException.class);
        for (var field : AZURE.keySet())
            assertThatThrownBy(() -> azure(Map.of(field, AZURE.get(field)), ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(AZURE_KEY);
    }

    @Test
    void azureCustomEndpointRequiresCompleteSettingsAndAnHttpsOrigin() {
        String endpoint = "https://127.0.0.1:9443/";
        assertThatThrownBy(() -> azure(Map.of(AZURE_ENDPOINT, endpoint), ALLOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("127.0.0.1")
                .hasMessageNotContaining(AZURE_KEY)
                .hasNoCause();
        for (String invalid : List.of(
                "http://exampleaccount.blob.core.windows.net",
                "https://private-user:private-pass@exampleaccount.blob.core.windows.net",
                "https://exampleaccount.blob.core.windows.net/prefix",
                "https://exampleaccount.blob.core.windows.net?q=private-query",
                "https://exampleaccount.blob.core.windows.net#private-fragment",
                "https://exampleaccount.blob.core.windows.net:0",
                "https://exampleaccount.blob.core.windows.net:65536",
                "https://exampleaccount.blob.core.windows.net:private-port")) {
            var settings = new HashMap<>(AZURE);
            settings.put(AZURE_ENDPOINT, invalid);
            assertThatThrownBy(() -> azure(settings, ALLOW))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("private-")
                    .hasMessageNotContaining("exampleaccount")
                    .hasMessageNotContaining(AZURE_KEY)
                    .hasNoCause();
        }
    }

    @Test
    void azureCustomEndpointNormalizesDefaultHttpsPortAndKeepsSignatureAndPath() throws Exception {
        for (var endpoint : List.of("https://127.0.0.1:443/", "https://127.0.0.1")) {
            var settings = new HashMap<>(AZURE);
            settings.put(AZURE_ENDPOINT, endpoint);
            var request = azure(settings, ALLOW).request(EVENTS, Long.MAX_VALUE);
            assertThat(request.target().getRawAuthority()).isEqualTo("127.0.0.1");
            assertThat(request.target().getRawPath()).startsWith("/example-container/clever/llm-usage/");
            var date =
                    DateTimeFormatter.RFC_1123_DATE_TIME.parse(request.headers().get("x-ms-date"), Instant::from);
            assertThat(request.headers())
                    .isEqualTo(azureHeaders(request.target(), request.body(), ACCOUNT, SIGNER, date));
        }
    }

    @Test
    void rejectsUnlistedAzureOriginBeforeSigning() {
        String endpoint = "https://127.0.0.1:9443/";
        var settings = new HashMap<>(AZURE);
        settings.put(AZURE_ENDPOINT, endpoint);
        assertThatThrownBy(() -> azure(settings, new UpstreamTargetPolicy(Set.of(), false))
                        .request(EVENTS, Long.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("private-host allowlist")
                .hasMessageNotContaining(AZURE_KEY);
    }

    @Test
    void defaultsToTheAzurePublicCloud() throws Exception {
        assertThat(azure(AZURE, ALLOW)
                        .request(EVENTS, System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                        .target()
                        .getAuthority())
                .isEqualTo("exampleaccount.blob.core.windows.net");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sendsSettledRedactedBatchesIndependentlyAndNeverFollowsRedirects(boolean customOrigins) throws Exception {
        exerciseStorage(customOrigins, true);
    }

    @Test
    void uploadsUncompressedRedactedObjectsWithCustomPrefixesThroughAllFourWireFormats() throws Exception {
        exerciseStorage(true, false);
    }

    private void exerciseStorage(boolean customOrigins, boolean gzip) throws Exception {
        var azureSettings = new HashMap<>(AZURE);
        String azureOrigin = customOrigins ? "https://127.0.0.1:9443" : "https://exampleaccount.blob.core.windows.net";
        if (customOrigins) azureSettings.put(AZURE_ENDPOINT, azureOrigin + "/");
        var receipts = new LinkedBlockingQueue<Delivery>();
        var tokens = new LinkedBlockingQueue<Delivery>();
        var azurePuts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                var delivery = new Delivery(
                        exchange.getRequestMethod(),
                        path,
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes());
                if (path.equals("/token")) {
                    tokens.add(delivery);
                    byte[] token = "{\"access_token\":\"private-oauth\",\"token_type\":\"Bearer\",\"expires_in\":3600}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, token.length);
                    exchange.getResponseBody().write(token);
                } else {
                    receipts.add(delivery);
                    if (path.startsWith("/example-container/")) {
                        exchange.getResponseHeaders().set("Location", origin + "/redirect");
                        exchange.sendResponseHeaders(azurePuts.incrementAndGet() == 1 ? 401 : 307, -1);
                    } else exchange.sendResponseHeaders(200, -1);
                }
            }
        });
        server.start();
        try (var http = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(LlmSlsUsageExporterTest.database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model =
                    LlmSlsUsageExporterTest.registerModel(db, "private-alias", "safe-model", "private-provider-key");
            var metrics = new PlatformRuntimeMetrics();
            var settings = new HashMap<>(googleSettings(origin + "/token"));
            var compatibleSettings = new HashMap<>(COMPAT);
            var regionalSettings = new HashMap<>(Map.of(
                    "CLEVER_LLM_S3_BUCKET",
                    "fixture-bucket",
                    "CLEVER_LLM_S3_REGION",
                    "us-east-1",
                    "CLEVER_LLM_S3_AUTH_MODE",
                    "cloud_identity",
                    "AWS_ACCESS_KEY_ID",
                    "ASIAEXAMPLE123456789",
                    "AWS_SECRET_ACCESS_KEY",
                    "s".repeat(40),
                    "AWS_SESSION_TOKEN",
                    "fixture-session"));
            if (!gzip) {
                for (var e : Map.of(
                                "S3",
                                regionalSettings,
                                "S3_COMPAT",
                                compatibleSettings,
                                "GCS",
                                settings,
                                "AZURE_BLOB",
                                azureSettings)
                        .entrySet()) {
                    String sink = e.getKey();
                    e.getValue().put("CLEVER_LLM_" + sink + "_COMPRESSION", "none");
                    e.getValue()
                            .put("CLEVER_LLM_" + sink + "_PREFIX", sink.equals("S3") ? "native/data/v2" : "data/v2");
                }
            }
            if (customOrigins) settings.put(GCS_ENDPOINT, "https://127.0.0.1:443/");
            var google = gcs(settings, http, origin, ALLOW);
            if (customOrigins) google = loopback(google, origin, "https://127.0.0.1");
            try (var s3 = start(
                            "compatible",
                            http,
                            usage,
                            loopback(compatible(compatibleSettings, ALLOW), origin, "https://127.0.0.1:9443"),
                            metrics.compatibleS3Export());
                    var regional = gzip
                            ? null
                            : start(
                                    "Amazon S3",
                                    http,
                                    usage,
                                    LlmS3UsageExporter.wire(regionalSettings, http, origin),
                                    metrics.s3Export());
                    var gcs = start("gcs", http, usage, google, metrics.gcsExport());
                    var azure = start(
                            "azure",
                            http,
                            usage,
                            loopback(azure(azureSettings, ALLOW), origin, azureOrigin),
                            metrics.azureBlobExport())) {
                for (int n = 0; n < 2; n++) {
                    var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    assertThat(usage.begin(key, "private-caller", model, false, System.currentTimeMillis()))
                            .isTrue();
                    var counts = new LlmUsageStore.Counts(5, 3, 1L, 13, 2L);
                    assertThat(usage.finish(key, SUCCESS, counts, 19, 7L)).isTrue();
                    assertThat(usage.finish(key, SUCCESS, counts, 20, 8L)).isFalse();
                    var destinations = new java.util.HashSet<String>();
                    for (int index = 0; index < (gzip ? 3 : 4); index++) {
                        var delivery = receipts.poll(4, TimeUnit.SECONDS);
                        assertThat(delivery).isNotNull();
                        checkDelivery(delivery, key.requestId(), gzip);
                        destinations.add(delivery.path().split("/")[1]);
                    }
                    if (!gzip) assertThat(destinations.remove("native")).isTrue();
                    assertThat(destinations)
                            .containsExactlyInAnyOrder("example-container", "example-bucket", "google-usage");
                }
            }
            assertThat(receipts).isEmpty();
            assertThat(azurePuts.get()).isEqualTo(2);
            assertThat(tokens).hasSize(1);
            verifyTokenRequest(tokens.remove(), origin);
            assertThat(usage.aggregate(LlmRegistry.PLATFORM, "private-caller", null, null)
                            .attempts())
                    .isEqualTo(2);
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_delivered_total{destination=\"s3_compatible\"} 2",
                            "clever_llm_usage_export_delivered_total{destination=\"gcs\"} 2",
                            "clever_llm_usage_export_failures_total{destination=\"azure_blob\"} 2",
                            "clever_llm_usage_export_delivered_total{destination=\"azure_blob\"} 0",
                            "clever_llm_usage_export_delivered_total{destination=\"aws_s3\"} " + (gzip ? 0 : 2))
                    .doesNotContain("private-", "fixture", "exampleaccount", AZURE_KEY);
        } finally {
            server.stop(0);
        }
    }

    // The wire is assembled for the real HTTPS origin. Only the test transport address changes.
    private static TimedWire loopback(TimedWire wire, URI origin, String expected) {
        return (events, deadline) -> {
            var request = wire.request(events, deadline);
            assertThat(request.target().resolve("/")).isEqualTo(URI.create(expected + "/"));
            return new ApacheLlmTransport.Request(
                    origin.resolve(request.target().getRawPath()),
                    request.headers(),
                    request.body(),
                    request.contentType(),
                    request.method());
        };
    }

    private static void checkDelivery(Delivery delivery, String requestId, boolean compressed) throws Exception {
        assertThat(delivery.method()).isEqualTo("PUT");
        assertThat(delivery.path())
                .matches("/[a-z-]+/" + (compressed ? "clever/llm-usage" : "data/v2")
                        + "/dt%3D[0-9-]{10}/hh%3D[0-9]{2}/[a-f0-9-]{36}\\.ndjson" + (compressed ? "\\.gz" : ""));
        var headers = delivery.headers();
        assertThat(headers.getFirst("Content-Type")).isEqualTo("application/x-ndjson");
        assertThat(headers.getFirst("Content-Encoding")).isEqualTo(compressed ? "gzip" : null);
        assertThat(headers.getFirst("Content-Length")).isEqualTo(String.valueOf(delivery.body().length));
        var input = new ByteArrayInputStream(delivery.body());
        try (var gzip = compressed ? new GZIPInputStream(input) : input) {
            String line = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(line)
                    .endsWith("\n")
                    .doesNotContain("private-", "fixture", "exampleaccount", AZURE_KEY, requestId);
            assertThat(line.lines().count()).isEqualTo(1);
            var event = JSON.readTree(line);
            assertThat(event.path("model_id").asText()).isEqualTo("safe-model");
            assertThat(event.path("total_tokens").isIntegralNumber()).isTrue();
            assertThat(event.path("total_tokens").longValue()).isEqualTo(13);
            assertThat(event.has("estimated_total_tokens")).isFalse();
        }
        if (delivery.path().startsWith("/native/")) {
            assertThat(headers.getFirst("Authorization"))
                    .contains("ASIAEXAMPLE123456789/")
                    .doesNotContain("content-encoding");
            assertThat(headers.getFirst("x-amz-security-token")).isEqualTo("fixture-session");
            assertThat(headers.getFirst("If-None-Match")).isEqualTo("*");
        } else if (delivery.path().startsWith("/example-bucket/")) {
            var date = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssX", Locale.ROOT)
                    .parse(headers.getFirst("x-amz-date"), Instant::from);
            var signed = LlmS3UsageExporter.signedHeaders(
                    URI.create("https://127.0.0.1:9443" + delivery.path()),
                    delivery.body(),
                    "auto",
                    "fixtureKey",
                    "fixtureSecret",
                    "fixtureSession",
                    date,
                    compressed);
            signed.forEach((name, value) -> assertThat(headers.get(name)).containsExactly(value));
        } else if (delivery.path().startsWith("/example-container/")) {
            var date = DateTimeFormatter.RFC_1123_DATE_TIME.parse(headers.getFirst("x-ms-date"), Instant::from);
            var signed = azureHeaders(URI.create(delivery.path()), delivery.body(), ACCOUNT, SIGNER, date, compressed);
            signed.forEach((name, value) -> assertThat(headers.get(name)).containsExactly(value));
            assertThat(headers.getFirst("x-amz-security-token")).isNull();
        } else {
            assertThat(headers.getFirst("Authorization")).isEqualTo("Bearer private-oauth");
            assertThat(headers.getFirst("x-goog-if-generation-match")).isEqualTo("0");
            assertThat(headers.getFirst("x-amz-security-token")).isNull();
        }
    }

    private static Map<String, String> googleSettings(String tokenUri) {
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(rsa.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
        var credential = JSON.createObjectNode()
                .put("type", "service_account")
                .put("client_email", "private-fixture@example.iam.gserviceaccount.com")
                .put("private_key", pem)
                .put("token_uri", tokenUri);
        return Map.of(
                "CLEVER_LLM_GCS_BUCKET", "google-usage", "CLEVER_LLM_GCS_SERVICE_ACCOUNT_JSON", credential.toString());
    }

    private static void verifyTokenRequest(Delivery request, URI origin) throws Exception {
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.headers().getFirst("Authorization")).isNull();
        var jwt = new String(request.body(), StandardCharsets.US_ASCII).split("&assertion=")[1].split("\\.");
        var decoder = Base64.getUrlDecoder();
        var claims = JSON.readTree(decoder.decode(jwt[1]));
        assertThat(claims.path("scope").asText()).isEqualTo("https://www.googleapis.com/auth/devstorage.read_write");
        assertThat(claims.path("aud").asText()).isEqualTo(origin + "/token");
        var verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(rsa.getPublic());
        verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(decoder.decode(jwt[2]))).isTrue();
    }

    private record Delivery(String method, String path, Headers headers, byte[] body) {}
}
