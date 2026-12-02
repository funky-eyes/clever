package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmDatadogUsageExporterTest {
    private static final String DD_KEY = "fixtureDatadogApiKey123456789012";
    private static final String PROVIDER_KEY = "private-provider-key";
    private static final String CALLER_ID = "private-caller-id";
    private static final String WILDCARD_CAPTURE = "private-captured-model";
    private static final String INTAKE = "/api/v2/logs";

    @Test
    void exportsOnlyCommittedUsageAndSeparatesProviderCountsFromEstimates() throws Exception {
        try (var db = database();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(1));
                var intake = new Intake(false)) {
            var registry = registry(db);
            var usage = new JdbcLlmUsageStore(db);
            var literal = model(registry, "literal", "configured-model");
            var wildcard = model(registry, "target-*", "model-*");
            var concrete = new LlmRegistry.Model(
                    wildcard.id(),
                    wildcard.teamId(),
                    "target-" + WILDCARD_CAPTURE,
                    wildcard.providerId(),
                    "model-" + WILDCARD_CAPTURE,
                    true,
                    0);
            var observed = new ArrayList<JsonNode>();
            try (var exporter = new LlmDatadogUsageExporter(transport, usage, intake.uri(), DD_KEY, "gateway", 16)) {
                var key = begin(usage, literal, LlmRoutingSignal.Kind.CHAT);
                assertThat(intake.receipts.poll(300, TimeUnit.MILLISECONDS)).isNull();
                assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(5, 3, 2L, 8, 1L), 31, 11L))
                        .isTrue();
                assertThat(usage.finish(key, SUCCESS, new LlmUsageStore.Counts(50, 30, null, 80), 50, null))
                        .isFalse();

                new JdbcLlmQuotaStore(db)
                        .replace(
                                LlmRegistry.PLATFORM,
                                LlmQuotaStore.Scope.MODEL,
                                wildcard.id(),
                                0,
                                new LlmQuotaStore.Limits(null, null, null, 100L));
                var estimate = begin(usage, concrete, LlmRoutingSignal.Kind.CHAT);
                assertThat(usage.finish(
                                estimate,
                                CLIENT_CLOSED,
                                new LlmUsageStore.Counts(6, 4, null, 10, null, true),
                                41,
                                null))
                        .isTrue();
                var audio = begin(usage, literal, LlmRoutingSignal.Kind.FUN_ASR);
                assertThat(usage.finishAudio(audio, CLIENT_CLOSED, 240L, 51, null, false))
                        .isTrue();

                while (observed.size() < 3) {
                    var delivery = intake.next();
                    assertThat(delivery.method()).isEqualTo("POST");
                    assertThat(delivery.path()).isEqualTo(INTAKE);
                    assertThat(delivery.contentType()).isEqualTo("application/json");
                    assertThat(delivery.encoding()).isEqualTo("gzip");
                    assertThat(delivery.apiKey()).isEqualTo(DD_KEY);
                    assertThat(delivery.raw())
                            .doesNotContain(
                                    DD_KEY,
                                    PROVIDER_KEY,
                                    CALLER_ID,
                                    WILDCARD_CAPTURE,
                                    key.requestId(),
                                    estimate.requestId(),
                                    audio.requestId(),
                                    "gen_ai.input.messages",
                                    "gen_ai.output.messages");
                    assertThat(delivery.body().isArray()).isTrue();
                    delivery.body().forEach(observed::add);
                }
            }
            assertThat(intake.receipts).isEmpty();
            assertThat(observed).hasSize(3);
            var chat = observed.stream()
                    .filter(event -> "provider_reported"
                            .equals(event.path("clever.llm.usage_state").asText()))
                    .findFirst()
                    .orElseThrow();
            assertThat(chat.path("service").textValue()).isEqualTo("gateway");
            assertThat(chat.path("ddsource").textValue()).isEqualTo("clever");
            assertThat(chat.path("gen_ai.operation.name").textValue()).isEqualTo("chat");
            assertThat(chat.path("gen_ai.provider.name").textValue()).isEqualTo("openai");
            assertThat(chat.path("gen_ai.request.model").textValue()).isEqualTo("configured-model");
            assertThat(chat.path("gen_ai.usage.input_tokens").longValue()).isEqualTo(5);
            assertThat(chat.path("gen_ai.usage.output_tokens").longValue()).isEqualTo(3);
            assertThat(chat.path("clever.llm.first_content_ns").longValue()).isEqualTo(11);
            var estimate = observed.stream()
                    .filter(event -> event.has("clever.llm.estimated_input_tokens"))
                    .findFirst()
                    .orElseThrow();
            assertThat(estimate.has("gen_ai.request.model")).isFalse();
            assertThat(estimate.has("gen_ai.usage.input_tokens")).isFalse();
            assertThat(estimate.path("clever.llm.estimated_input_tokens").longValue())
                    .isEqualTo(6);
            var audio = observed.stream()
                    .filter(event -> event.has("clever.llm.audio_duration_ms"))
                    .findFirst()
                    .orElseThrow();
            assertThat(audio.path("clever.llm.audio_duration_ms").longValue()).isEqualTo(240);
            assertThat(audio.has("gen_ai.usage.output_tokens")).isFalse();
        }
    }

    @Test
    void aBlockedIntakeCannotBlockSettlementAndRedirectsCannotForwardTheKey() throws Exception {
        try (var db = database();
                var transport = new ApacheLlmTransport(2, Duration.ofSeconds(1));
                var intake = new Intake(true);
                var closer = Executors.newVirtualThreadPerTaskExecutor()) {
            var usage = new JdbcLlmUsageStore(db);
            var model = model(registry(db), "literal", "configured-model");
            try (var exporter = new LlmDatadogUsageExporter(transport, usage, intake.uri(), DD_KEY, "gateway", 1)) {
                var first = begin(usage, model, LlmRoutingSignal.Kind.CHAT);
                assertThat(usage.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 1, null, 2), 10, null))
                        .isTrue();
                assertThat(intake.next().path()).isEqualTo(INTAKE);
                var second = begin(usage, model, LlmRoutingSignal.Kind.CHAT);
                var third = begin(usage, model, LlmRoutingSignal.Kind.CHAT);
                var settlement = closer.submit(() -> {
                    var counts = new LlmUsageStore.Counts(2, 1, null, 3);
                    return usage.finish(second, SUCCESS, counts, 10, null)
                            && usage.finish(third, SUCCESS, counts, 10, null);
                });
                assertThat(settlement.get(1, TimeUnit.SECONDS)).isTrue();
                intake.release.countDown();
                assertThat(intake.next().path()).isEqualTo(INTAKE);
            }
            assertThat(intake.receipts).isEmpty();
            assertThat(usage.aggregate(LlmRegistry.PLATFORM, CALLER_ID, null, null)
                            .attempts())
                    .isEqualTo(3);
        }
    }

    @Test
    void productionTargetsAreFixedHttpsLogsIntakes() {
        assertThat(LlmDatadogUsageExporter.endpoint("datadoghq.eu"))
                .isEqualTo(URI.create("https://http-intake.logs.datadoghq.eu/api/v2/logs"));
        assertThatThrownBy(() -> LlmDatadogUsageExporter.endpoint("localhost:443"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmDatadogUsageExporter.endpoint("datadoghq.com@elsewhere.test"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static HikariDataSource database() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var db = new HikariDataSource(config);
        try {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            return db;
        } catch (Exception invalid) {
            db.close();
            throw invalid;
        }
    }

    private static JdbcLlmRegistry registry(HikariDataSource db) {
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        return new JdbcLlmRegistry(db, cipher);
    }

    private static LlmRegistry.Model model(JdbcLlmRegistry registry, String alias, String upstream) throws Exception {
        var provider = new LlmRegistry.Provider(
                id(), LlmRegistry.PLATFORM, alias, "https://example.test", "openai", true, true, 0);
        registry.createProvider(provider, PROVIDER_KEY);
        var model = new LlmRegistry.Model(id(), LlmRegistry.PLATFORM, alias, provider.id(), upstream, true, 0);
        registry.createModel(model);
        return model;
    }

    private static LlmUsageStore.Key begin(JdbcLlmUsageStore usage, LlmRegistry.Model model, LlmRoutingSignal.Kind kind)
            throws Exception {
        var key = new LlmUsageStore.Key(id(), 1);
        var route = new LlmRoutingSignal.Attempt(kind, 0, 60_000, null, false);
        assertThat(usage.beginRouted(key, CALLER_ID, model, true, System.currentTimeMillis(), 60_000, false, route))
                .isTrue();
        return key;
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private record Delivery(
            String method, String path, String contentType, String encoding, String apiKey, String raw) {
        JsonNode body() {
            return JSON.readTree(raw);
        }
    }

    private static final class Intake implements AutoCloseable {
        private final HttpServer server;
        private final BlockingQueue<Delivery> receipts = new LinkedBlockingQueue<>();
        private final CountDownLatch release = new CountDownLatch(1);

        Intake(boolean redirect) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    var path = exchange.getRequestURI().getPath();
                    var encoding = headers.getFirst("Content-Encoding");
                    String raw = "";
                    if ("gzip".equals(encoding)) {
                        try (var input = new GZIPInputStream(exchange.getRequestBody())) {
                            raw = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                        }
                    }
                    receipts.add(new Delivery(
                            exchange.getRequestMethod(),
                            path,
                            headers.getFirst("Content-Type"),
                            encoding,
                            headers.getFirst("DD-API-KEY"),
                            raw));
                    if (redirect && INTAKE.equals(path)) {
                        try {
                            release.await(4, TimeUnit.SECONDS);
                        } catch (InterruptedException stopping) {
                            Thread.currentThread().interrupt();
                        }
                        exchange.getResponseHeaders()
                                .set("Location", uri().resolve("/untrusted").toString());
                        exchange.sendResponseHeaders(307, -1);
                    } else {
                        exchange.sendResponseHeaders(202, -1);
                    }
                }
            });
            server.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + INTAKE);
        }

        Delivery next() throws InterruptedException {
            var delivery = receipts.poll(4, TimeUnit.SECONDS);
            assertThat(delivery).isNotNull();
            return delivery;
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }
}
