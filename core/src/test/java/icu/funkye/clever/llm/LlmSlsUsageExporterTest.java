package icu.funkye.clever.llm;

import com.google.protobuf.CodedInputStream;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmSlsUsageExporterTest {
    private static final String ACCESS_KEY = "fixtureKey";
    private static final String SECRET = "fixtureSecret";
    private static final String TOKEN = "fixture-session";
    private static final String DD_KEY = "fixtureDatadogApiKey123456789012";
    private static final String PATH = "/logstores/gateway-test/shards/lb";

    @Test
    void signsTheCompressedEntityUsingTheCanonicalPutLogsFormat() {
        var endpoint = LlmSlsUsageExporter.endpoint("cn-hangzhou", "gateway-project", "gateway-test");
        assertThat(endpoint).isEqualTo(URI.create("https://gateway-project.cn-hangzhou.log.aliyuncs.com" + PATH));
        var headers = LlmSlsUsageExporter.signedHeaders(
                endpoint,
                12,
                new byte[] {10, 16, (byte) 255},
                ACCESS_KEY,
                SECRET,
                TOKEN,
                Instant.parse("2026-10-05T11:12:13Z"));
        assertThat(headers)
                .containsEntry("Content-MD5", "B10B24629DF4EE0D6D52396BC51A99E1")
                .containsEntry("Date", "Mon, 05 Oct 2026 11:12:13 GMT")
                .containsEntry("Authorization", "LOG fixtureKey:lId5hGiZT5qIQRaKU1ZKg29ogZQ=")
                .containsEntry("x-acs-security-token", TOKEN);
        assertThat(headers.toString()).doesNotContain(SECRET);
    }

    @Test
    void rejectsUnregisteredRegionsAndDestinationInjection() {
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("127.0.0.1", "example", "gateway-test"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", "example.other", "gateway-test"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", "example", "other%2Flog"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exportsCommittedProtobufAlongsideDatadogEvenWhenTheSlsIntakeFails() throws Exception {
        var intake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var sls = new LinkedBlockingQueue<Delivery>();
        var datadog = new LinkedBlockingQueue<Delivery>();
        intake.createContext(PATH, exchange -> {
            try (exchange) {
                sls.add(new Delivery(
                        exchange.getRequestMethod(),
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(503, -1);
            }
        });
        intake.createContext("/api/v2/logs", exchange -> {
            try (exchange) {
                datadog.add(new Delivery(
                        exchange.getRequestMethod(),
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(202, -1);
            }
        });
        intake.start();
        try (var transport = new ApacheLlmTransport(2, Duration.ofSeconds(1));
                var db = new HikariDataSource(database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String provider = UUID.randomUUID().toString();
            String caller = "private-caller-id";
            String providerSecret = "private-provider-secret";
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            LlmRegistry.PLATFORM,
                            "provider",
                            "https://example.test",
                            "openai",
                            true,
                            true,
                            0),
                    providerSecret);
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    LlmRegistry.PLATFORM,
                    "private-public-alias",
                    provider,
                    "configured-model",
                    true,
                    0);
            registry.createModel(model);
            var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
            var attempt = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            try (var dd = new LlmDatadogUsageExporter(
                            transport, usage, base.resolve("/api/v2/logs"), DD_KEY, "gateway", 16);
                    var exporter =
                            new LlmSlsUsageExporter(transport, usage, base.resolve(PATH), ACCESS_KEY, SECRET, TOKEN)) {
                assertThat(usage.beginRouted(
                                attempt,
                                caller,
                                model,
                                false,
                                System.currentTimeMillis(),
                                60000,
                                false,
                                new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 0, 60000, null)))
                        .isTrue();
                assertThat(sls.poll(300, TimeUnit.MILLISECONDS)).isNull();
                assertThat(datadog).isEmpty();
                var counts = new LlmUsageStore.Counts(5, 3, 1L, 8);
                assertThat(usage.finish(attempt, SUCCESS, counts, 191, 17L)).isTrue();
                assertThat(usage.finish(attempt, SUCCESS, counts, 200, 20L)).isFalse();

                var wire = sls.poll(4, TimeUnit.SECONDS);
                assertThat(wire).isNotNull();
                assertThat(wire.method()).isEqualTo("POST");
                assertThat(wire.headers().getFirst("Content-Type")).isEqualTo("application/x-protobuf");
                var raw = gunzip(wire.body());
                assertThat(wire.headers().getFirst("x-log-bodyrawsize")).isEqualTo(Integer.toString(raw.length));
                assertThat(wire.headers().getFirst("x-log-compresstype")).isEqualTo("gzip");
                String date = wire.headers().getFirst("Date");
                var expected = LlmSlsUsageExporter.signedHeaders(
                        base.resolve(PATH),
                        raw.length,
                        wire.body(),
                        ACCESS_KEY,
                        SECRET,
                        TOKEN,
                        ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant());
                expected.forEach((name, value) ->
                        assertThat(wire.headers().getFirst(name)).isEqualTo(value));
                assertThat(wire.headers().toString()).doesNotContain(SECRET, caller, providerSecret, DD_KEY);
                assertThat(new String(raw, StandardCharsets.UTF_8))
                        .doesNotContain(
                                ACCESS_KEY,
                                SECRET,
                                TOKEN,
                                DD_KEY,
                                caller,
                                providerSecret,
                                model.name(),
                                attempt.requestId());
                assertThat(logContents(raw))
                        .containsEntry("schema_version", "1.0")
                        .containsEntry("model_id", "configured-model")
                        .containsEntry("operation", "chat")
                        .containsEntry("outcome", "success")
                        .containsEntry("prompt_tokens", "5")
                        .containsEntry("completion_tokens", "3")
                        .containsEntry("first_content_ns", "17")
                        .doesNotContainKeys("prompt", "response", "request_headers", "request_id");
                var ddWire = datadog.poll(4, TimeUnit.SECONDS);
                assertThat(ddWire).isNotNull();
                assertThat(ddWire.headers().getFirst("DD-API-KEY")).isEqualTo(DD_KEY);
                assertThat(JSON.readTree(gunzip(ddWire.body()))
                                .path(0)
                                .path("gen_ai.usage.input_tokens")
                                .longValue())
                        .isEqualTo(5);
                assertThat(usage.aggregate(LlmRegistry.PLATFORM, caller, null, null)
                                .attempts())
                        .isEqualTo(1);
            }
            assertThat(sls).isEmpty();
            assertThat(datadog).isEmpty();
        } finally {
            intake.stop(0);
        }
    }

    private record Delivery(String method, com.sun.net.httpserver.Headers headers, byte[] body) {}

    private static byte[] gunzip(byte[] body) throws IOException {
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return gzip.readAllBytes();
        }
    }

    private static Map<String, String> logContents(byte[] raw) throws IOException {
        var group = CodedInputStream.newInstance(raw);
        assertThat(group.readTag()).isEqualTo(10);
        var log = CodedInputStream.newInstance(group.readByteArray());
        assertThat(group.isAtEnd()).isTrue();
        assertThat(log.readTag()).isEqualTo(8);
        assertThat(Integer.toUnsignedLong(log.readUInt32())).isPositive();
        var contents = new HashMap<String, String>();
        while (!log.isAtEnd()) {
            assertThat(log.readTag()).isEqualTo(18);
            var pair = CodedInputStream.newInstance(log.readByteArray());
            assertThat(pair.readTag()).isEqualTo(10);
            String key = pair.readStringRequireUtf8();
            assertThat(pair.readTag()).isEqualTo(18);
            contents.put(key, pair.readStringRequireUtf8());
            assertThat(pair.isAtEnd()).isTrue();
        }
        return contents;
    }

    private static HikariConfig database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return config;
    }
}
