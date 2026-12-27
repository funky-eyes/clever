package icu.funkye.clever.llm;

import com.google.protobuf.CodedInputStream;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.DEPLOYMENT;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.MULTIPART;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.bytes;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.file;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.form;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.json;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.reply;
import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.text;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED;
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
        var permanent = LlmSlsUsageExporter.signedHeaders(
                endpoint,
                12,
                new byte[] {10, 16, (byte) 255},
                ACCESS_KEY,
                SECRET,
                null,
                Instant.parse("2026-10-05T11:12:13Z"));
        assertThat(permanent)
                .doesNotContainKey("x-acs-security-token")
                .containsEntry("x-log-apiversion", "0.6.0")
                .containsEntry("x-log-signaturemethod", "hmac-sha1")
                .containsEntry("Authorization", "LOG fixtureKey:m21OJFSuketkSxfm9fhwf/SsWC8=");
    }

    @Test
    void rejectsUnregisteredRegionsAndDestinationInjection() {
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("127.0.0.1", "example", "gateway-test"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", "example.other", "gateway-test"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", "example", "other%2Flog"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(LlmSlsUsageExporter.endpoint("us-west-1", "a-b", "a0").getHost())
                .isEqualTo("a-b.us-west-1.log.aliyuncs.com");
        assertThat(LlmSlsUsageExporter.endpoint("cn-shanghai", "x".repeat(63), "a" + "_".repeat(62) + "z")
                        .getRawPath())
                .isEqualTo("/logstores/a" + "_".repeat(62) + "z/shards/lb");
        for (String project : List.of("ab", "-ab", "ab-", "x".repeat(64))) {
            assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", project, "gateway-test"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String store : List.of("x", "_test", "test_", "x".repeat(65))) {
            assertThatThrownBy(() -> LlmSlsUsageExporter.endpoint("cn-hangzhou", "example", store))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void disablesEmptyConfigurationAndRejectsIncompleteOrUnsafeSettingsWithoutLeakingCredentials() throws Exception {
        var required = Map.of(
                "CLEVER_LLM_SLS_REGION", "cn-hangzhou",
                "CLEVER_LLM_SLS_PROJECT", "gateway-project",
                "CLEVER_LLM_SLS_LOGSTORE", "gateway-test",
                "CLEVER_LLM_SLS_ACCESS_KEY_ID", ACCESS_KEY,
                "CLEVER_LLM_SLS_ACCESS_KEY_SECRET", SECRET);
        String securityToken = "CLEVER_LLM_SLS_SECURITY_TOKEN";
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(database())) {
            var usage = new JdbcLlmUsageStore(db);
            assertThat(LlmSlsUsageExporter.from(Map.of(), transport, usage)).isNull();
            var empty = new HashMap<>(required);
            empty.put(securityToken, TOKEN);
            empty.replaceAll((key, value) -> "");
            assertThat(LlmSlsUsageExporter.from(empty, transport, usage)).isNull();
            for (String key : required.keySet()) {
                var incomplete = new HashMap<>(required);
                incomplete.put(securityToken, TOKEN);
                incomplete.remove(key);
                assertInvalid(incomplete, transport, usage);
            }
            assertInvalid(Map.of(securityToken, TOKEN), transport, usage);
            for (String value : List.of("short", "x".repeat(129), "private-key:other")) {
                var invalid = new HashMap<>(required);
                invalid.put("CLEVER_LLM_SLS_ACCESS_KEY_ID", value);
                assertInvalid(invalid, transport, usage);
            }
            for (String value : List.of("short", "x".repeat(129), SECRET + " ", SECRET + "\r\n", SECRET + "é")) {
                var invalid = new HashMap<>(required);
                invalid.put("CLEVER_LLM_SLS_ACCESS_KEY_SECRET", value);
                assertInvalid(invalid, transport, usage);
            }
            for (String value : List.of(TOKEN + "\r\nInjected: true", TOKEN + "\u007f", "x".repeat(4097))) {
                var invalid = new HashMap<>(required);
                invalid.put(securityToken, value);
                assertInvalid(invalid, transport, usage);
            }
            // No usage is settled here. Valid configurations never contact their production intake.
            var temporary = new HashMap<>(required);
            temporary.put(securityToken, "x".repeat(4096));
            try (var permanent = LlmSlsUsageExporter.from(required, transport, usage);
                    var session = LlmSlsUsageExporter.from(temporary, transport, usage)) {
                assertThat(permanent).isNotNull();
                assertThat(session).isNotNull();
            }
        }
    }

    private static void assertInvalid(
            Map<String, String> settings, ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        assertThatThrownBy(() -> {
                    try (var ignored = LlmSlsUsageExporter.from(settings, transport, usage)) {
                        // Close the worker even if an invalid credential is accidentally accepted.
                    }
                })
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(SECRET)
                .hasMessageNotContaining(ACCESS_KEY)
                .hasMessageNotContaining(TOKEN);
    }

    private static HttpServer intake(LinkedBlockingQueue<Delivery> sls, LinkedBlockingQueue<Delivery> datadog)
            throws IOException {
        var intake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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
        return intake;
    }

    @Test
    void keepsDeniedUploadsFailedAudioAndMaskedChatOutOfCollectedContent() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"mask","local":{"mode":"enforce","rules":[
                  {"direction":"both","action":"redact","literal":"hidden-fragment"}]}}],
                 "bindings":[{"guardrail_id":"mask","scope":"deployment","surface":"chat"}]}
                """);
        var sls = new LinkedBlockingQueue<Delivery>();
        var datadog = new LinkedBlockingQueue<Delivery>();
        var intake = intake(sls, datadog);
        var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
        var metrics = new PlatformRuntimeMetrics();
        try (var f = new AzureOpenAiMediaContractTest.Fixture(new LlmChatGuardrails(null, bindings), Map.of(), true)) {
            var provider = f.provider("v1", "fixture-key");
            var audio = f.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            var chat = f.alias(provider, LlmRegistry.Capability.CHAT);
            var caller = f.caller(audio, chat);
            var limited = f.caller(chat);
            var path = "/v1/audio/transcriptions";
            var binary = bytes("RIFF\0\0\0\0WAVE\0fixture-binary\0");
            var upload = file("file", "fixture-private.wav", "audio/wav", binary);
            var prompt = text("prompt", "fixture-audio-prompt");
            var body = form(text("model", audio), upload, prompt);
            String[] omitted = {
                caller,
                limited,
                "invalid-caller",
                "fixture-key",
                "fixture-private.wav",
                "fixture-binary",
                Base64.getEncoder().encodeToString(binary),
                "fixture-audio-prompt",
                "fixture-transcript",
                "fixture-error",
                "fixture-question",
                "fixture-answer",
                "hidden-fragment",
                "[REDACTED]",
                ACCESS_KEY,
                SECRET,
                TOKEN,
                DD_KEY,
                f.team,
                audio,
                chat
            };
            String rejected;
            String denied;
            try (var dd = new LlmDatadogUsageExporter(
                            f.transport,
                            f.usage,
                            base.resolve("/api/v2/logs"),
                            DD_KEY,
                            "gateway",
                            16,
                            metrics.datadogExport());
                    var exporter = new LlmSlsUsageExporter(
                            f.transport, f.usage, base.resolve(PATH), ACCESS_KEY, SECRET, TOKEN, metrics.slsExport())) {
                var invalid = f.gateway.postBytes(path, "invalid-caller", MULTIPART, body);
                assertThat(invalid.statusCode()).isEqualTo(401);
                rejected = invalid.headers().firstValue("x-clever-request-id").orElseThrow();
                var forbidden = f.gateway.postBytes(path, limited, MULTIPART, body);
                assertThat(forbidden.statusCode()).isEqualTo(403);
                denied = forbidden.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(f.observed).isEmpty();
                assertThat(f.usage.aggregate(f.team, null, null).attempts()).isZero();

                f.onResource.set((exchange, route, request) -> {
                    reply(
                            exchange,
                            200,
                            "application/json",
                            bytes(
                                    """
                            {"text":"fixture-transcript","error":{"message":"fixture-error"},
                             "usage":{"type":"tokens","input_tokens":77,"output_tokens":11,"total_tokens":88}}
                            """));
                    return true;
                });
                var failed = f.gateway.postBytes(path, caller, MULTIPART, body);
                assertThat(failed.statusCode()).isEqualTo(502);
                assertThat(new String(failed.body(), StandardCharsets.UTF_8)).doesNotContain(omitted);
                assertThat(f.wire("audio/transcriptions", "v1", "").body())
                        .isEqualTo(form(text("model", DEPLOYMENT), upload, prompt));
                var error = assertDelivery(sls, datadog, "transcription", "upstream_error", "incomplete", omitted);
                assertThat(error.sls())
                        .doesNotContainKeys(
                                "prompt_tokens",
                                "completion_tokens",
                                "total_tokens",
                                "estimated_total_tokens",
                                "audio_duration_ms");
                assertThat(error.datadog().propertyNames())
                        .doesNotContain(
                                "gen_ai.usage.input_tokens",
                                "gen_ai.usage.output_tokens",
                                "clever.llm.total_tokens",
                                "clever.llm.estimated_total_tokens",
                                "clever.llm.audio_duration_ms");

                assertMaskedChat(f, chat, caller, sls, datadog, omitted);
            }
            assertDenialAudit(f, rejected, denied, omitted);
            var ledger = f.usage.aggregate(f.team, null, null);
            assertThat(ledger.requests()).isEqualTo(2);
            assertThat(ledger.attempts()).isEqualTo(2);
            assertThat(ledger.pending()).isZero();
            assertThat(ledger.upstreamErrors()).isOne();
            assertThat(ledger.succeeded()).isOne();
            assertThat(ledger.reported()).isOne();
            assertThat(ledger.incomplete()).isOne();
            assertThat(ledger.estimates().attempts()).isZero();
            assertThat(ledger.total()).isEqualByComparingTo("8");
            assertThat(f.observed).isEmpty();
            assertThat(sls).isEmpty();
            assertThat(datadog).isEmpty();
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"aliyun_sls\"} 2",
                            "clever_llm_usage_export_delivered_total{destination=\"aliyun_sls\"} 0",
                            "clever_llm_usage_export_delivered_total{destination=\"datadog\"} 2",
                            "clever_llm_usage_export_failures_total{destination=\"datadog\"} 0")
                    .doesNotContain(omitted);
        } finally {
            intake.stop(0);
        }
    }

    private static void assertDenialAudit(
            AzureOpenAiMediaContractTest.Fixture f, String rejected, String denied, String[] omitted) throws Exception {
        f.securityQueue.close();
        var audit = new JdbcAuditTrailStore(f.db)
                .search(AuditQuery.latest(20)).stream()
                        .filter(record -> "security_event".equals(record.resourceType()))
                        .toList();
        assertThat(audit).extracting(AuditRecord::correlationId).containsExactlyInAnyOrder(rejected, denied);
        for (var event : audit) {
            assertThat(event.resourceName()).isEqualTo("llm");
            assertThat(event.toString()).doesNotContain(omitted);
            var context = JSON.readTree(event.contextJson());
            assertThat(context.propertyNames()).containsExactlyInAnyOrder("category", "reason", "http_status");
            var invalid = rejected.equals(event.correlationId());
            assertThat(context.path("http_status").intValue()).isEqualTo(invalid ? 401 : 403);
            assertThat(context.path("reason").asText()).isEqualTo(invalid ? "credential_rejected" : "access_denied");
            if (invalid) assertThat(event.userId()).isNull();
            else assertThat(event.userId()).isNotBlank();
        }
    }

    private static void assertMaskedChat(
            AzureOpenAiMediaContractTest.Fixture f,
            String chat,
            String caller,
            LinkedBlockingQueue<Delivery> sls,
            LinkedBlockingQueue<Delivery> datadog,
            String[] omitted)
            throws Exception {
        f.onResource.set((exchange, route, request) -> {
            reply(
                    exchange,
                    200,
                    "application/json",
                    bytes(
                            """
                    {"id":"chatcmpl-example","object":"chat.completion","created":100,"model":"media.deploy",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"fixture-answer hidden-fragment"},
                     "finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
                    """));
            return true;
        });
        var chatResponse = json(
                f.gateway.post(
                        "/v1/chat/completions",
                        caller,
                        """
                {"model":"%s","messages":[{"role":"user","content":"fixture-question hidden-fragment"}]}
                """
                                .formatted(chat)),
                200);
        assertThat(chatResponse.at("/choices/0/message/content").asText()).isEqualTo("fixture-answer [REDACTED]");
        assertThat(JSON.readTree(f.wire("chat/completions", "v1", "").body())
                        .at("/messages/0/content")
                        .asText())
                .isEqualTo("fixture-question [REDACTED]");
        var success = assertDelivery(sls, datadog, "chat", "success", "provider_reported", omitted);
        assertThat(success.sls())
                .containsEntry("prompt_tokens", "5")
                .containsEntry("completion_tokens", "3")
                .containsEntry("total_tokens", "8");
        assertThat(success.datadog().path("clever.llm.total_tokens").longValue())
                .isEqualTo(8);
    }

    private record UsagePair(Map<String, String> sls, JsonNode datadog) {}

    private static UsagePair assertDelivery(
            LinkedBlockingQueue<Delivery> sls,
            LinkedBlockingQueue<Delivery> datadog,
            String operation,
            String outcome,
            String state,
            String[] omitted)
            throws Exception {
        var event = sls.poll(5, TimeUnit.SECONDS);
        var log = datadog.poll(5, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        assertThat(log).isNotNull();
        byte[] protobuf = gunzip(event.body());
        assertThat(event.headers().getFirst("x-log-bodyrawsize")).isEqualTo(Integer.toString(protobuf.length));
        assertThat(event.headers().getFirst("DD-API-KEY")).isNull();
        assertThat(log.headers().getFirst("Authorization")).isNull();
        assertThat(log.headers().getFirst("x-acs-security-token")).isNull();
        assertThat(new String(protobuf, StandardCharsets.UTF_8)).doesNotContain(omitted);
        var fields = logContents(protobuf);
        assertThat(fields.keySet())
                .isSubsetOf(
                        "schema_version",
                        "occurred_at",
                        "outcome",
                        "usage_state",
                        "stream",
                        "duration_ns",
                        "operation",
                        "provider",
                        "model_id",
                        "fallback",
                        "first_content_ns",
                        "prompt_tokens",
                        "completion_tokens",
                        "total_tokens");
        assertThat(fields)
                .containsEntry("operation", operation)
                .containsEntry("outcome", outcome)
                .containsEntry("usage_state", state);
        byte[] json = gunzip(log.body());
        assertThat(new String(json, StandardCharsets.UTF_8)).doesNotContain(omitted);
        var records = JSON.readTree(json);
        assertThat(records.isArray()).isTrue();
        assertThat(records.size()).isOne();
        var entry = records.path(0);
        assertThat(entry.path("gen_ai.operation.name").asText()).isEqualTo(operation);
        assertThat(entry.path("clever.llm.outcome").asText()).isEqualTo(outcome);
        assertThat(entry.path("clever.llm.usage_state").asText()).isEqualTo(state);
        assertThat(entry.propertyNames())
                .isSubsetOf(
                        "service",
                        "ddsource",
                        "message",
                        "timestamp",
                        "clever.llm.outcome",
                        "clever.llm.usage_state",
                        "gen_ai.request.stream",
                        "clever.llm.duration_ns",
                        "gen_ai.operation.name",
                        "gen_ai.provider.name",
                        "gen_ai.request.model",
                        "clever.llm.fallback",
                        "clever.llm.first_content_ns",
                        "gen_ai.usage.input_tokens",
                        "gen_ai.usage.output_tokens",
                        "clever.llm.total_tokens");
        return new UsagePair(fields, entry);
    }

    @Test
    void exportsCommittedProtobufAlongsideDatadogEvenWhenTheSlsIntakeFails() throws Exception {
        var sls = new LinkedBlockingQueue<Delivery>();
        var datadog = new LinkedBlockingQueue<Delivery>();
        var intake = intake(sls, datadog);
        try (var transport = new ApacheLlmTransport(2, Duration.ofSeconds(1));
                var db = new HikariDataSource(database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            String caller = "private-caller-id";
            String providerSecret = "private-provider-secret";
            var model = registerModel(db, "private-public-alias", "configured-model", providerSecret);
            var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
            var attempt = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var metrics = new PlatformRuntimeMetrics();
            try (var dd = new LlmDatadogUsageExporter(
                            transport,
                            usage,
                            base.resolve("/api/v2/logs"),
                            DD_KEY,
                            "gateway",
                            16,
                            metrics.datadogExport());
                    var exporter = new LlmSlsUsageExporter(
                            transport, usage, base.resolve(PATH), ACCESS_KEY, SECRET, TOKEN, metrics.slsExport())) {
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
                var counts = new LlmUsageStore.Counts(5, 3, 1L, 13, 2L);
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
                assertThat(wire.headers().getFirst("DD-API-KEY")).isNull();
                assertThat(wire.headers().values().toString()).doesNotContain(SECRET, caller, providerSecret, DD_KEY);
                assertThat(new String(raw, StandardCharsets.UTF_8))
                        .doesNotContain(
                                ACCESS_KEY,
                                SECRET,
                                TOKEN,
                                DD_KEY,
                                caller,
                                providerSecret,
                                model.providerId(),
                                model.id(),
                                model.name(),
                                attempt.requestId());
                assertThat(logContents(raw))
                        .containsEntry("schema_version", "1.0")
                        .containsEntry("provider", "openai")
                        .containsEntry("model_id", "configured-model")
                        .containsEntry("operation", "chat")
                        .containsEntry("outcome", "success")
                        .containsEntry("usage_state", "provider_reported")
                        .containsEntry("stream", "false")
                        .containsEntry("duration_ns", "191")
                        .containsEntry("prompt_tokens", "5")
                        .containsEntry("completion_tokens", "3")
                        .containsEntry("total_tokens", "13")
                        .containsEntry("cache_read_tokens", "1")
                        .containsEntry("cache_creation_tokens", "2")
                        .containsEntry("first_content_ns", "17")
                        .doesNotContainKeys(
                                "prompt",
                                "response",
                                "request_headers",
                                "request_id",
                                "estimated_input_tokens",
                                "estimated_output_tokens",
                                "estimated_total_tokens",
                                "audio_duration_ms");
                var ddWire = datadog.poll(4, TimeUnit.SECONDS);
                assertThat(ddWire).isNotNull();
                assertThat(ddWire.headers().getFirst("DD-API-KEY")).isEqualTo(DD_KEY);
                assertThat(ddWire.headers().getFirst("Authorization")).isNull();
                assertThat(ddWire.headers().getFirst("x-acs-security-token")).isNull();
                assertThat(ddWire.headers().values().toString())
                        .doesNotContain(ACCESS_KEY, SECRET, TOKEN, providerSecret);
                var ddRaw = gunzip(ddWire.body());
                assertThat(new String(ddRaw, StandardCharsets.UTF_8))
                        .doesNotContain(
                                ACCESS_KEY,
                                SECRET,
                                TOKEN,
                                DD_KEY,
                                caller,
                                providerSecret,
                                model.name(),
                                attempt.requestId());
                assertThat(JSON.readTree(ddRaw)
                                .path(0)
                                .path("gen_ai.usage.input_tokens")
                                .longValue())
                        .isEqualTo(5);
                assertThat(usage.aggregate(LlmRegistry.PLATFORM, caller, null, null)
                                .attempts())
                        .isEqualTo(1);
            }
            assertThat(metrics.prometheus())
                    .contains(
                            "clever_llm_usage_export_failures_total{destination=\"aliyun_sls\"} 1",
                            "clever_llm_usage_export_delivered_total{destination=\"aliyun_sls\"} 0",
                            "clever_llm_usage_export_delivered_total{destination=\"datadog\"} 1",
                            "clever_llm_usage_export_failures_total{destination=\"datadog\"} 0")
                    .doesNotContain(ACCESS_KEY, SECRET, TOKEN, DD_KEY, caller, providerSecret, attempt.requestId());
            assertThat(sls).isEmpty();
            assertThat(datadog).isEmpty();
        } finally {
            intake.stop(0);
        }
    }

    @Test
    void keepsEstimatesAndAudioSeparateAndDoesNotForwardCredentialsOnRedirect() throws Exception {
        var intake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var base = URI.create("http://127.0.0.1:" + intake.getAddress().getPort());
        var receipts = new LinkedBlockingQueue<Delivery>();
        var deliveries = new AtomicInteger();
        var redirects = new AtomicInteger();
        intake.createContext(PATH, exchange -> {
            try (exchange) {
                receipts.add(new Delivery(
                        exchange.getRequestMethod(),
                        exchange.getRequestHeaders(),
                        exchange.getRequestBody().readAllBytes()));
                if (deliveries.incrementAndGet() == 1) {
                    exchange.getResponseHeaders()
                            .set("Location", base.resolve("/redirect").toString());
                    exchange.sendResponseHeaders(307, -1);
                } else {
                    exchange.sendResponseHeaders(200, -1);
                }
            }
        });
        intake.createContext("/redirect", exchange -> {
            try (exchange) {
                redirects.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        intake.start();
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(1));
                var db = new HikariDataSource(database())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var wildcard = registerModel(db, "target-*", "model-*", "private-provider-secret");
            var concrete = new LlmRegistry.Model(
                    wildcard.id(),
                    wildcard.teamId(),
                    "target-private-capture",
                    wildcard.providerId(),
                    "model-private-capture",
                    true,
                    0);
            var estimate = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var audio = new LlmUsageStore.Key(UUID.randomUUID().toString(), 2);
            try (var exporter =
                    new LlmSlsUsageExporter(transport, usage, base.resolve(PATH), ACCESS_KEY, SECRET, null)) {
                assertThat(usage.begin(estimate, "private-caller", concrete, true, System.currentTimeMillis()))
                        .isTrue();
                assertThat(usage.finish(
                                estimate,
                                CLIENT_CLOSED,
                                new LlmUsageStore.Counts(6, 4, null, 10, null, true),
                                41,
                                null))
                        .isTrue();
                var wire = receipts.poll(4, TimeUnit.SECONDS);
                assertThat(wire).isNotNull();
                assertThat(wire.headers().getFirst("x-acs-security-token")).isNull();
                assertThat(wire.headers().getFirst("Authorization")).startsWith("LOG " + ACCESS_KEY + ":");
                var raw = gunzip(wire.body());
                assertThat(new String(raw, StandardCharsets.UTF_8)).doesNotContain("private-", estimate.requestId());
                var estimated = logContents(raw);
                assertThat(estimated)
                        .containsEntry("usage_state", "estimated_incomplete")
                        .containsEntry("outcome", "client_closed")
                        .containsEntry("stream", "true")
                        .containsEntry("estimated_input_tokens", "6")
                        .containsEntry("estimated_output_tokens", "4")
                        .containsEntry("estimated_total_tokens", "10")
                        .doesNotContainKeys(
                                "total_tokens",
                                "prompt_tokens",
                                "completion_tokens",
                                "cache_read_tokens",
                                "cache_creation_tokens",
                                "operation",
                                "model_id",
                                "fallback",
                                "first_content_ns");
                assertThat(Instant.parse(estimated.get("occurred_at"))).isAfter(Instant.EPOCH);

                var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.FUN_ASR, 0, 60000, null, true);
                assertThat(usage.beginRouted(
                                audio,
                                "private-caller",
                                concrete,
                                true,
                                System.currentTimeMillis(),
                                60000,
                                false,
                                route))
                        .isTrue();
                assertThat(usage.finishAudio(audio, SUCCESS, 240L, 51, null, false))
                        .isTrue();
                var audioWire = receipts.poll(4, TimeUnit.SECONDS);
                assertThat(audioWire).isNotNull();
                assertThat(logContents(gunzip(audioWire.body())))
                        .containsEntry("operation", "fun_asr")
                        .containsEntry("fallback", "true")
                        .containsEntry("usage_state", "provider_reported")
                        .containsEntry("audio_duration_ms", "240")
                        .doesNotContainKeys(
                                "total_tokens",
                                "prompt_tokens",
                                "completion_tokens",
                                "estimated_input_tokens",
                                "estimated_output_tokens",
                                "estimated_total_tokens",
                                "model_id");
            }
            assertThat(deliveries.get()).isEqualTo(2);
            assertThat(redirects.get()).isZero();
            assertThat(receipts).isEmpty();
        } finally {
            intake.stop(0);
        }
    }

    static LlmRegistry.Model registerModel(HikariDataSource db, String alias, String upstream, String providerSecret)
            throws Exception {
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var registry = new JdbcLlmRegistry(db, cipher);
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, LlmRegistry.PLATFORM, "provider", "https://example.test", "openai", true, true, 0),
                providerSecret);
        var model = new LlmRegistry.Model(
                UUID.randomUUID().toString(), LlmRegistry.PLATFORM, alias, provider, upstream, true, 0);
        registry.createModel(model);
        return model;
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
            assertThat(contents.put(key, pair.readStringRequireUtf8()))
                    .as("duplicate SLS field %s", key)
                    .isNull();
            assertThat(pair.isAtEnd()).isTrue();
        }
        return contents;
    }

    static HikariConfig database() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return config;
    }
}
