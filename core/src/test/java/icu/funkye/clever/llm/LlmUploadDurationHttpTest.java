package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.AzureOpenAiMediaContractTest.*;
import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class LlmUploadDurationHttpTest {
    private static final String SETTING = "CLEVER_LLM_AUDIO_REPORTED_DURATION";
    private static final String TRANSCRIBE = "/v1/audio/transcriptions";
    private static final String TRANSLATE = "/v1/audio/translations";
    private static final String TYPED = "\"usage\":{\"type\":\"duration\",\"seconds\":2.75}";
    private static final String DELTA = "data: {\"type\":\"transcript.text.delta\",\"delta\":\"sample\"}\n\n";
    private static final String EVENT =
            "data: {\"type\":\"transcript.text.done\",\"text\":\"sample\"," + TYPED + "}\n\n";

    @Test
    void refusesUnknownPricingSettingsWithoutEchoingOperatorInput() throws Exception {
        var deadline = Duration.ofSeconds(3);
        try (var transport = new ApacheLlmTransport(1, deadline)) {
            for (String invalid : List.of("", "TRUE", "off", " private-value ")) {
                assertThatThrownBy(() -> {
                            try (var adapter = new OpenAiChatAdapter(
                                    transport,
                                    deadline,
                                    8192,
                                    8192,
                                    PlatformRuntimeMetrics.disabled(),
                                    null,
                                    new AzureOpenAi(transport),
                                    Map.of(SETTING, invalid))) {
                                assertThat(adapter.usageStore()).isNull();
                            }
                        })
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(SETTING + " must be true or false");
            }
        }
    }

    enum Reply {
        TYPED_JSON,
        TRANSLATED,
        VERBOSE,
        MATCHED,
        CONFLICT,
        UNTYPED,
        MISSING,
        ZERO,
        SUB_MILLISECOND,
        HIDDEN_FRACTION,
        EXCESS_FIELDS,
        UNTYPED_JSON,
        MINIMUM,
        MAXIMUM,
        SCIENTIFIC,
        STREAM_SUB_MS,
        STREAM_COLLISION,
        OUTSIDE,
        TOKENS,
        TEXT,
        ERROR,
        STREAM,
        STREAM_EOF,
        STREAM_MIXED,
        STREAM_ERROR;

        boolean stream() {
            return name().startsWith("STREAM");
        }

        String format() {
            return switch (this) {
                case VERBOSE, MATCHED, CONFLICT, TOKENS -> "verbose_json";
                case TEXT -> "text";
                default -> "json";
            };
        }

        String content() {
            if (this == TEXT) return "sample";
            if (stream())
                return DELTA
                        + switch (this) {
                            case STREAM -> EVENT;
                            case STREAM_SUB_MS -> EVENT.replace("2.75", "2.75000000000000001");
                            case STREAM_COLLISION -> EVENT.replace("\"text\":", "\"duration\":7,\"text\":");
                            case STREAM_EOF -> "";
                            case STREAM_MIXED ->
                                EVENT.replace("\"text\":", "\"error\":{\"message\":\"private\"},\"text\":");
                            case STREAM_ERROR ->
                                EVENT + "data: {\"type\":\"error\",\"error\":{\"message\":\"private\"}}\n\n";
                            default -> throw new AssertionError();
                        };
            String fields =
                    switch (this) {
                        case TYPED_JSON -> TYPED;
                        case TRANSLATED -> TYPED.replace("2.75", "1.75");
                        case VERBOSE -> "\"duration\":4.25";
                        case MATCHED -> TYPED + ",\"duration\":2.750";
                        case CONFLICT -> TYPED.replace("2.75", "1.75") + ",\"duration\":4.25";
                        case UNTYPED -> "\"usage\":{\"seconds\":2.75}";
                        case MISSING -> "\"language\":\"en\"";
                        case ZERO -> TYPED.replace("2.75", "0");
                        case SUB_MILLISECOND -> TYPED.replace("2.75", "0.0001");
                        case HIDDEN_FRACTION -> TYPED.replace("2.75", "2.75000000000000001");
                        case EXCESS_FIELDS -> TYPED.replace("2.75", "2.75,\"input_tokens\":2");
                        case UNTYPED_JSON -> "\"duration\":2.75";
                        case MINIMUM -> TYPED.replace("2.75", "0.001");
                        case MAXIMUM -> TYPED.replace("2.75", "999999999.999");
                        case SCIENTIFIC -> TYPED.replace("2.75", "2750e-3");
                        case OUTSIDE -> TYPED.replace("2.75", "1000000000");
                        case TOKENS ->
                            "\"duration\":2.75,\"usage\":{\"type\":\"tokens\",\"input_tokens\":7,\"output_tokens\":3,\"total_tokens\":10}";
                        case ERROR -> TYPED + ",\"error\":{\"message\":\"private\"}";
                        default -> throw new AssertionError();
                    };
            return "{\"text\":\"sample\"," + fields + "}";
        }

        boolean failed() {
            return this == ERROR || this == STREAM_EOF || this == STREAM_MIXED || this == STREAM_ERROR;
        }
    }

    // Each upload contains exactly one second of PCM. Even a valid caller-controlled container is not a price source.
    private static byte[] wav() {
        var data = ByteBuffer.allocate(16_044).order(ByteOrder.LITTLE_ENDIAN);
        data.put(bytes("RIFF")).putInt(16_036).put(bytes("WAVEfmt ")).putInt(16);
        data.putShort((short) 1)
                .putShort((short) 1)
                .putInt(8000)
                .putInt(16000)
                .putShort((short) 2)
                .putShort((short) 16);
        data.put(bytes("data")).putInt(16_000);
        return data.array();
    }

    private static byte[] upload(String alias, Reply kind) throws IOException {
        var audio = file("file", "audio.wav", "audio/wav", wav());
        var format = text("response_format", kind.format());
        var model = text("model", alias);
        return kind.stream() ? form(model, audio, format, text("stream", "true")) : form(model, audio, format);
    }

    private static LlmRegistry.Provider provider(Fixture fixture) throws Exception {
        var provider = new LlmRegistry.Provider(
                UUID.randomUUID().toString(),
                fixture.team,
                "compatible",
                fixture.origin + "/v1",
                "openai",
                true,
                true,
                0);
        fixture.registry.createProvider(provider, "fixture-key");
        return provider;
    }

    private static void pricing(Fixture fixture, String provider, BigDecimal perSecond) throws Exception {
        var spend = fixture.usage.spend();
        spend.replacePricing(
                provider,
                DEPLOYMENT,
                0,
                new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.TEN, perSecond));
        spend.replaceBudget(fixture.team, new LlmSpendStore.Budget(0, USD, BigDecimal.TEN));
    }

    @ParameterizedTest
    @CsvSource({
        "default,false,false,TYPED_JSON,2,,",
        "false,false,true,VERBOSE,2,,",
        "false,false,false,STREAM,2,,",
        "true,false,false,TYPED_JSON,2,2750,5.50",
        "true,false,true,TRANSLATED,2,1750,3.50",
        "true,true,true,VERBOSE,2,4250,8.50",
        "true,true,false,STREAM,2,2750,5.50",
        "true,false,false,VERBOSE,2,4250,8.50",
        "true,false,false,MATCHED,2,2750,5.50",
        "true,false,false,CONFLICT,2,,",
        "true,false,false,UNTYPED,2,,",
        "true,false,false,MISSING,2,,",
        "true,false,false,ZERO,2,,",
        "true,false,false,SUB_MILLISECOND,2,,",
        "true,false,false,HIDDEN_FRACTION,2,,",
        "true,false,false,EXCESS_FIELDS,2,,",
        "true,false,false,UNTYPED_JSON,2,,",
        "true,false,false,MINIMUM,2,1,0.002",
        "true,false,false,MAXIMUM,2,999999999999,1999999999.998",
        "true,false,false,SCIENTIFIC,2,2750,5.50",
        "true,false,false,STREAM_SUB_MS,2,,",
        "true,false,false,STREAM_COLLISION,2,,",
        "true,false,false,OUTSIDE,2,,",
        "true,false,false,TOKENS,2,,",
        "true,false,true,TEXT,2,,",
        "true,false,false,ERROR,2,,",
        "true,false,false,STREAM,2,2750,5.50",
        "true,false,false,STREAM_EOF,2,,",
        "true,false,false,STREAM_MIXED,2,,",
        "true,false,false,STREAM_ERROR,2,,",
        "true,false,false,TYPED_JSON,,2750,",
        "true,false,false,TYPED_JSON,0,2750,0"
    })
    void chargesOnlyConfirmedProviderTimeOnce(
            String setting,
            boolean azure,
            boolean translation,
            Reply kind,
            BigDecimal rate,
            Long millis,
            BigDecimal cost)
            throws Exception {
        try (var fixture = new Fixture("default".equals(setting) ? Map.of() : Map.of(SETTING, setting))) {
            var provider = azure ? fixture.provider("v1", "fixture-key") : provider(fixture);
            var capability =
                    translation ? LlmRegistry.Capability.AUDIO_TRANSLATION : LlmRegistry.Capability.AUDIO_TRANSCRIPTION;
            var alias = fixture.alias(provider, capability);
            var path = translation ? TRANSLATE : TRANSCRIBE;
            var caller = fixture.caller(alias);
            var model = fixture.modelIds.get(alias);
            var usage = fixture.usage;
            pricing(fixture, provider.id(), rate);
            new JdbcLlmQuotaStore(fixture.db)
                    .replace(
                            fixture.team,
                            LlmQuotaStore.Scope.MODEL,
                            model,
                            0,
                            new LlmQuotaStore.Limits(null, 1L, null, 100L));
            var notices = new LinkedBlockingQueue<LlmUsageStore.Key>();
            usage.observeSettledUsage(notices::add);
            fixture.onResource.set((exchange, url, request) -> {
                var type = kind.stream() ? "text/event-stream" : kind == Reply.TEXT ? "text/plain" : "application/json";
                reply(exchange, 200, type, bytes(kind.content()));
                return true;
            });
            byte[] request = upload(alias, kind);
            if ("default".equals(setting) || translation) {
                assertThat(fixture.gateway
                                .postBytes(path, "invalid", MULTIPART, request)
                                .statusCode())
                        .isEqualTo(401);
                if (translation) {
                    var unsupported = form(
                            text("model", alias), file("file", "a.wav", "audio/wav", wav()), text("language", "en"));
                    assertThat(fixture.gateway
                                    .postBytes(path, caller, MULTIPART, unsupported)
                                    .statusCode())
                            .isEqualTo(400);
                }
                assertThat(fixture.observed).isEmpty();
                assertThat(usage.aggregate(fixture.team, null, model).requests())
                        .isZero();
            }
            var result = fixture.gateway.postBytes(path, caller, MULTIPART, request);
            var body = new String(result.body(), StandardCharsets.UTF_8);
            assertThat(result.statusCode()).as(body).isEqualTo(kind == Reply.ERROR ? 502 : 200);
            assertThat(body).doesNotContain("private", "fixture-key");
            if (kind.failed()) assertThat(body).contains("upstream_error").doesNotContain("[DONE]");
            else assertThat(body).contains("sample");
            if (kind == Reply.TYPED_JSON || kind == Reply.STREAM)
                assertThat(body).contains("\"seconds\":2.75");
            if (kind == Reply.TRANSLATED) assertThat(body).contains("\"seconds\":1.75");
            if (kind == Reply.VERBOSE) assertThat(body).contains("\"duration\":4.25");
            if (kind == Reply.TOKENS) assertThat(body).contains("\"total_tokens\":10");
            String requestId =
                    result.headers().firstValue("x-clever-request-id").orElseThrow();
            var key = new LlmUsageStore.Key(requestId, 1);
            assertThat(notices.poll(5, TimeUnit.SECONDS)).isEqualTo(key);
            assertThat(fixture.observed).singleElement().satisfies(wire -> {
                assertThat(wire.path()).isEqualTo(azure ? "/openai" + path : path);
                assertThat(wire.contentType()).isEqualTo(MULTIPART);
                assertThat(wire.body()).isEqualTo(upload(DEPLOYMENT, kind));
            });
            assertThat(usage.finishAudio(key, SUCCESS, 1000L, 1L, null, false)).isFalse();
            assertThat(usage.diagnostics(fixture.team, requestId))
                    .singleElement()
                    .satisfies(attempt -> {
                        assertThat(attempt.outcome()).isEqualTo(kind.failed() ? "UPSTREAM_ERROR" : "SUCCESS");
                        assertThat(attempt.usageState())
                                .isEqualTo(
                                        kind.failed()
                                                ? "incomplete"
                                                : millis != null || kind == Reply.TOKENS
                                                        ? "provider_reported"
                                                        : "unavailable");
                        assertThat(attempt.audioDurationMillis()).isEqualTo(millis);
                        assertThat(attempt.totalTokens()).isEqualTo(kind == Reply.TOKENS ? 10L : null);
                    });
            assertThat(usage.settledUsage(List.of(key))).singleElement().satisfies(event -> {
                assertThat(event.audioDurationMillis()).isEqualTo(millis);
                assertThat(event.totalTokens()).isEqualTo(kind == Reply.TOKENS ? 10L : null);
            });
            assertThat(usage.spend().totals(fixture.team, null, null, provider.id()))
                    .singleElement()
                    .satisfies(totals -> {
                        assertThat(totals.estimated()).isEqualByComparingTo(cost == null ? BigDecimal.ZERO : cost);
                        assertThat(totals.uncertain()).isEqualByComparingTo(cost == null ? "10" : "0");
                        assertThat(totals.held()).isZero();
                    });
            if (cost == null || cost.signum() > 0) {
                var denied = fixture.gateway.postBytes(path, caller, MULTIPART, request);
                assertThat(denied.statusCode()).isEqualTo(429);
                assertThat(new String(denied.body(), StandardCharsets.UTF_8)).contains("budget_exceeded");
            }
            assertThat(usage.aggregate(fixture.team, null, model).attempts()).isOne();
            assertThat(fixture.observed).hasSize(1);
            assertThat(notices).isEmpty();
            try (var c = fixture.db.getConnection();
                    var query = c.createStatement();
                    var row = query.executeQuery("SELECT day_used FROM clever_llm_quota WHERE scope_kind='MODEL'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBigDecimal(1)).isEqualByComparingTo(kind == Reply.TOKENS ? "10" : "1");
                assertThat(row.next()).isFalse();
            }
        }
    }

    @Test
    void aMissingPriceWithABlockingBudgetStillDeniesBeforeDispatch() throws Exception {
        try (var fixture = new Fixture(Map.of(SETTING, "true"))) {
            var alias = fixture.alias(provider(fixture), LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            var caller = fixture.caller(alias);
            fixture.usage.spend().replaceBudget(fixture.team, new LlmSpendStore.Budget(0, USD, BigDecimal.TEN));
            var result = fixture.gateway.postBytes(TRANSCRIBE, caller, MULTIPART, upload(alias, Reply.TYPED_JSON));
            assertThat(result.statusCode()).isEqualTo(503);
            assertThat(new String(result.body(), StandardCharsets.UTF_8)).contains("budget_price_unavailable");
            assertThat(fixture.observed).isEmpty();
            assertThat(fixture.usage.aggregate(fixture.team, null, null).attempts())
                    .isZero();
        }
    }

    @Test
    void clientCloseAfterTheReportedTranscriptButBeforeEndKeepsTheHold() throws Exception {
        try (var fixture = new Fixture(Map.of(SETTING, "true"))) {
            var provider = provider(fixture);
            var alias = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            var release = new CountDownLatch(1);
            var notices = new LinkedBlockingQueue<LlmUsageStore.Key>();
            fixture.usage.observeSettledUsage(notices::add);
            pricing(fixture, provider.id(), BigDecimal.valueOf(2));
            fixture.onResource.set((exchange, url, body) -> {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(bytes(DELTA + EVENT));
                exchange.getResponseBody().flush();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return true;
            });
            try {
                var result = fixture.gateway.postBytes(
                        TRANSCRIBE,
                        fixture.caller(alias),
                        MULTIPART,
                        upload(alias, Reply.STREAM),
                        HttpResponse.BodyHandlers.ofInputStream());
                String request =
                        result.headers().firstValue("x-clever-request-id").orElseThrow();
                try (var stream = result.body();
                        var reader = new java.io.BufferedReader(
                                new java.io.InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    assertThat(result.statusCode()).isEqualTo(200);
                    assertThat(reader.readLine()).contains("transcript.text.delta");
                    assertThat(reader.readLine()).isEmpty();
                    assertThat(reader.readLine()).contains("transcript.text.done", "\"seconds\":2.75");
                }
                assertThat(notices.poll(4, TimeUnit.SECONDS)).isEqualTo(new LlmUsageStore.Key(request, 1));
                assertThat(fixture.usage.diagnostics(fixture.team, request))
                        .singleElement()
                        .satisfies(attempt -> {
                            assertThat(attempt.outcome()).isEqualTo("CLIENT_CLOSED");
                            assertThat(attempt.audioDurationMillis()).isNull();
                        });
                assertThat(fixture.usage.spend().budget(fixture.team).totals().uncertain())
                        .isEqualByComparingTo("10");
                assertThat(notices).isEmpty();
            } finally {
                release.countDown();
            }
        }
    }
}
