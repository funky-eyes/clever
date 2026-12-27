package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmFileStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmJobStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AzureOpenAiMediaContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 65536;
    private static final String BOUNDARY = "azure-media-fixture";
    static final String MULTIPART = "multipart/form-data; boundary=" + BOUNDARY;
    static final String DEPLOYMENT = "media.deploy";
    private static final String PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1ZkAAAAASUVORK5CYII=";
    static final String ENTRA =
            """
            {"tenant_id":"11111111-1111-1111-1111-111111111111","client_id":"22222222-2222-2222-2222-222222222222","client_secret":"fixture-only"}
            """
                    .trim();
    private static final byte[] AUDIO = {0x49, 0x44, 0x33, 0x00, (byte) 0xff};
    private static final byte[] WAV = bytes("RIFF\0\0\0\0WAVE\0\1聲\r\n\0");
    private static final String FILE_CONTENT = "{\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}\n";
    private static final String NATIVE_FILE = "file-azure-native";

    @Test
    void rejectsMixedAudioError() throws Exception {
        try (var fixture = new Fixture()) {
            var provider = fixture.provider("v1", "fixture-key");
            String alias = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            String modelId = fixture.modelIds.get(alias);
            String caller = fixture.caller(alias);
            fixture.onResource.set((exchange, url, body) -> {
                reply(
                        exchange,
                        "application/json",
                        bytes(
                                """
                        {"text":"partial","error":{"message":"private"},"usage":{"type":"tokens","input_tokens":7,"output_tokens":3,"total_tokens":10}}
                        """));
                return true;
            });
            var audio = file("file", "input.wav", "audio/wav", WAV);
            // Buffered transcription: no stream field, so the gateway validates one complete JSON document.
            var response = fixture.gateway.postBytes(
                    "/v1/audio/transcriptions", caller, MULTIPART, form(text("model", alias), audio));
            assertThat(response.statusCode())
                    .as(new String(response.body(), StandardCharsets.UTF_8))
                    .isEqualTo(502);
            assertThat(new String(response.body(), StandardCharsets.UTF_8))
                    .contains("upstream_error")
                    .doesNotContain("partial", "private");
            assertThat(fixture.observed).hasSize(1);
            var totals = awaitSettlement(fixture, modelId);
            assertThat(totals.attempts()).isOne();
            assertThat(totals.upstreamErrors()).isOne();
            assertThat(totals.succeeded()).isZero();
            assertThat(totals.reported()).isZero();
            assertThat(totals.total()).isNull();
        }
    }

    @Test
    void textInputPoliciesExcludeGeneratedAssetsAndTheUploadItself() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"input","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"private"}]}}],
                 "bindings":[
                  {"guardrail_id":"input","scope":"deployment","surface":"speech"},
                  {"guardrail_id":"input","scope":"deployment","surface":"image_generation"},
                  {"guardrail_id":"input","scope":"deployment","surface":"image_editing"},
                  {"guardrail_id":"input","scope":"deployment","surface":"embeddings"}]}
                """);
        try (var f = new Fixture(new LlmChatGuardrails(null, bindings))) {
            var provider = f.provider("v1", "fixture-key");
            var speech = f.alias(provider, LlmRegistry.Capability.SPEECH);
            var edit = f.alias(provider, LlmRegistry.Capability.IMAGE_EDITING);
            var generation = f.alias(provider, LlmRegistry.Capability.IMAGE_GENERATION);
            var embedding = f.alias(provider, LlmRegistry.Capability.EMBEDDINGS);
            var caller = f.caller(speech, edit, generation, embedding);
            var image = file(
                    "image", "private.png", "image/png", Base64.getDecoder().decode(PNG));
            for (var prompt : List.of("private", "allowed")) {
                int status = prompt.equals("private") ? 422 : 200;
                var output = f.gateway.postBytes(
                        "/v1/audio/speech",
                        caller,
                        "application/json",
                        bytes("{\"model\":\"" + speech + "\",\"input\":\"" + prompt + "\",\"voice\":\"alloy\"}"));
                assertThat(output.statusCode()).isEqualTo(status);
                if (status == 200) assertThat(output.body()).isEqualTo(AUDIO);
                var generated = json(
                        f.gateway.post(
                                "/v1/images/generations",
                                caller,
                                "{\"model\":\"" + generation + "\",\"prompt\":\"" + prompt + "\"}"),
                        status);
                if (status == 200)
                    assertThat(generated.at("/data/0/b64_json").asText()).isEqualTo(PNG);
                var edited = f.gateway.postBytes(
                        "/v1/images/edits",
                        caller,
                        MULTIPART,
                        form(image, text("model", edit), text("prompt", prompt)));
                assertThat(edited.statusCode()).isEqualTo(status);
                if (status == 422) {
                    json(
                            f.gateway.post(
                                    "/v1/embeddings",
                                    caller,
                                    "{\"model\":\"" + embedding + "\",\"input\":[\"ordinary\",\"private\"]}"),
                            422);
                    assertThat(f.observed).isEmpty();
                } else {
                    assertThat(f.observed).hasSize(3);
                }
            }
        }
    }

    @Test
    void screensThePromptAndTranscriptButNeverTheUploadedAudio() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"filter","local":{"mode":"enforce","rules":[
                  {"direction":"both","action":"block","literal":"private"},
                  {"direction":"input","action":"block","literal":"RIFF"}]}}],
                 "bindings":[
                  {"guardrail_id":"filter","scope":"deployment","surface":"audio_transcription"},
                  {"guardrail_id":"filter","scope":"deployment","surface":"audio_translation"}]}
                """);
        try (var fixture = new Fixture(new LlmChatGuardrails(null, bindings))) {
            var provider = fixture.provider("v1", "fixture-key");
            var audio = file("file", "input.wav", "audio/wav", WAV);
            for (var capability :
                    List.of(LlmRegistry.Capability.AUDIO_TRANSCRIPTION, LlmRegistry.Capability.AUDIO_TRANSLATION)) {
                boolean transcription = capability == LlmRegistry.Capability.AUDIO_TRANSCRIPTION;
                var path = transcription ? "/v1/audio/transcriptions" : "/v1/audio/translations";
                var alias = fixture.alias(provider, capability);
                var caller = fixture.caller(alias);
                var blocked = fixture.gateway.postBytes(
                        path, caller, MULTIPART, form(text("model", alias), audio, text("prompt", "private input")));
                assertThat(blocked.statusCode()).isEqualTo(422);
                assertThat(OpenAiChatJson.object(blocked.body())
                                .at("/error/code")
                                .asText())
                        .isEqualTo("guardrail_blocked");
                assertThat(fixture.observed).isEmpty();
                var allowed = fixture.gateway.postBytes(
                        path, caller, MULTIPART, form(text("model", alias), audio, text("prompt", "public")));
                assertThat(allowed.statusCode()).isEqualTo(200);
                assertThat(fixture.observed.remove().body())
                        .isEqualTo(form(text("model", DEPLOYMENT), audio, text("prompt", "public")));
                for (String format : List.of("text", "json")) {
                    fixture.onResource.set((exchange, resource, body) -> {
                        boolean json = "json".equals(format);
                        reply(
                                exchange,
                                json ? "application/json" : "text/plain",
                                bytes(json ? "{\"text\":\"private answer\"}" : "private answer"));
                        return true;
                    });
                    var denied = fixture.gateway.postBytes(
                            path,
                            caller,
                            MULTIPART,
                            form(text("model", alias), audio, text("response_format", format)));
                    assertThat(denied.statusCode()).isEqualTo(422);
                    assertThat(OpenAiChatJson.object(denied.body())
                                    .at("/error/code")
                                    .asText())
                            .isEqualTo("guardrail_blocked");
                    assertThat(new String(denied.body(), StandardCharsets.UTF_8))
                            .doesNotContain("private answer");
                }
                if (transcription) {
                    fixture.onResource.set((exchange, resource, body) -> {
                        reply(
                                exchange,
                                "text/event-stream",
                                bytes(
                                        """
                                data: {"type":"transcript.text.delta","delta":"pri"}

                                data: {"type":"transcript.text.delta","delta":"vate"}

                                data: {"type":"transcript.text.done","text":"different"}

                                """));
                        return true;
                    });
                    var stream = fixture.gateway.postBytes(
                            path, caller, MULTIPART, form(text("model", alias), audio, text("stream", "true")));
                    assertThat(stream.statusCode()).isEqualTo(422);
                    assertThat(new String(stream.body(), StandardCharsets.UTF_8))
                            .contains("guardrail_blocked")
                            .doesNotContain("transcript.text", "different");
                }
                fixture.onResource.set(null);
                assertThat(fixture.observed).hasSize(transcription ? 3 : 2);
                fixture.observed.clear();
            }
        }
    }

    @Test
    void streamsTranscriptionBeforeUpstreamCompletesOnCompatibleAndAzureTargets() throws Exception {
        try (var fixture = new Fixture()) {
            var compatible = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    fixture.team,
                    "compatible",
                    fixture.origin + "/v1",
                    "openai",
                    true,
                    true,
                    0);
            fixture.registry.createProvider(compatible, "compatible-key");
            var azure = fixture.provider("v1", "fixture-key");
            var audio = file("file", "input.wav", "audio/wav", WAV);
            for (var provider : List.of(compatible, azure)) {
                String alias = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
                String caller = fixture.caller(alias);
                String modelId = fixture.modelIds.get(alias);
                String path = "/v1/audio/transcriptions";
                var denied = fixture.gateway.postBytes(
                        path, caller, MULTIPART, form(text("model", alias), audio, text("stream", "yes")));
                assertThat(denied.statusCode()).isEqualTo(400);
                assertThat(OpenAiChatJson.object(denied.body())
                                .at("/error/param")
                                .asText())
                        .isEqualTo("stream");
                assertThat(fixture.observed).isEmpty();
                assertThat(fixture.usage.aggregate(fixture.team, null, modelId).attempts())
                        .isZero();

                var accepted = fixture.gateway.postBytes(
                        path, caller, MULTIPART, form(text("model", alias), audio, text("stream", "false")));
                assertThat(accepted.statusCode()).isEqualTo(200);
                assertThat(OpenAiChatJson.object(accepted.body()).path("text").asText())
                        .isEqualTo("一杯茶");
                var wire = fixture.observed.remove();
                assertThat(wire.path()).isEqualTo(provider == azure ? "/openai" + path : path);
                assertThat(wire.contentType()).isEqualTo(MULTIPART);
                assertThat(wire.body()).isEqualTo(form(text("model", DEPLOYMENT), audio, text("stream", "false")));
                assertThat(fixture.observed).isEmpty();
                assertThat(fixture.usage.aggregate(fixture.team, null, modelId).attempts())
                        .isOne();

                var release = new CountDownLatch(1);
                var accept = new AtomicReference<String>();
                var delta = bytes("data: {\"type\":\"transcript.text.delta\",\"delta\":\"一杯\"}\n\n");
                String done =
                        """
                        data: {"type":"transcript.text.done","text":"一杯茶","usage":{"type":"tokens","input_tokens":7,"output_tokens":3,"total_tokens":10}}

                        """;
                String tail = provider == azure ? done : done + "data: [DONE]\n\n";
                fixture.onResource.set((exchange, url, body) -> {
                    accept.set(exchange.getRequestHeaders().getFirst("Accept"));
                    sendAndHold(exchange, delta, release);
                    exchange.getResponseBody().write(bytes(tail));
                    return true;
                });
                var streamed = fixture.gateway.postBytes(
                        path,
                        caller,
                        MULTIPART,
                        form(text("model", alias), audio, text("stream", "true")),
                        HttpResponse.BodyHandlers.ofInputStream());
                try (var stream = streamed.body()) {
                    assertThat(streamed.statusCode()).isEqualTo(200);
                    assertThat(streamed.headers().firstValue("content-type").orElseThrow())
                            .startsWith("text/event-stream");
                    assertThat(streamed.headers().firstValue("cache-control")).contains("no-store");
                    assertThat(stream.readNBytes(delta.length)).isEqualTo(delta);
                    release.countDown();
                    assertThat(stream.readAllBytes()).isEqualTo(bytes(tail));
                } finally {
                    release.countDown();
                    fixture.onResource.set(null);
                }
                assertThat(accept.get()).isEqualTo("text/event-stream");
                var sent = fixture.observed.remove();
                assertThat(sent.path()).isEqualTo(wire.path());
                assertThat(sent.contentType()).isEqualTo(MULTIPART);
                assertThat(sent.authorization()).isEqualTo(provider == azure ? null : "Bearer compatible-key");
                assertThat(sent.apiKey()).isEqualTo(provider == azure ? "fixture-key" : null);
                assertThat(sent.body()).isEqualTo(form(text("model", DEPLOYMENT), audio, text("stream", "true")));
                assertThat(fixture.observed).isEmpty();
                var totals = awaitSettlement(fixture, modelId);
                assertThat(totals.attempts()).isEqualTo(2);
                assertThat(totals.succeeded()).isEqualTo(2);
                assertThat(totals.reported()).isOne();
                assertThat(totals.total()).isEqualByComparingTo("10");
                var receipt =
                        streamed.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(fixture.usage.diagnostics(fixture.team, receipt))
                        .singleElement()
                        .satisfies(attempt -> {
                            assertThat(attempt.streaming()).isTrue();
                            assertThat(attempt.firstContentNanos()).isNotNull();
                        });
            }
        }
    }

    @Test
    void refusesInvalidStreamsAndRetriesOnlyBeforeDeliveringTranscriptBytes() throws Exception {
        try (var fixture = new Fixture()) {
            var provider = fixture.provider("v1", "primary-key");
            var backup = fixture.provider("", "backup-key");
            String alias = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            String translation = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSLATION);
            String modelId = fixture.modelIds.get(alias);
            fixture.registry.replaceFallbacks(
                    fixture.team,
                    modelId,
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "backup-native"))));
            String caller = fixture.caller(alias, translation);
            String path = "/v1/audio/transcriptions";
            var audio = file("file", "input.wav", "audio/wav", WAV);
            var request = form(text("model", alias), audio, text("stream", "true"));
            assertThat(fixture.gateway.postBytes(path, null, MULTIPART, request).statusCode())
                    .isEqualTo(401);
            assertThat(fixture.gateway
                            .postBytes(path, fixture.caller(translation), MULTIPART, request)
                            .statusCode())
                    .isEqualTo(403);
            assertThat(fixture.gateway
                            .postBytes(
                                    "/v1/audio/translations",
                                    caller,
                                    MULTIPART,
                                    form(text("model", translation), audio, text("stream", "true")))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(fixture.observed).isEmpty();
            assertThat(fixture.usage.aggregate(fixture.team, null, modelId).attempts())
                    .isZero();

            // A buffered JSON response and an early terminator must both fail before HTTP 200.
            assertThat(fixture.gateway
                            .postBytes(path, caller, MULTIPART, request)
                            .statusCode())
                    .isEqualTo(502);
            fixture.onResource.set((exchange, url, body) -> {
                reply(exchange, "text/event-stream", bytes("data: [DONE]\n\n"));
                return true;
            });
            assertThat(fixture.gateway
                            .postBytes(path, caller, MULTIPART, request)
                            .statusCode())
                    .isEqualTo(502);
            assertThat(fixture.observed).hasSize(2);
            fixture.observed.clear();

            String delta = "data: {\"type\":\"transcript.text.delta\",\"delta\":\"一杯\"}\n\n";
            for (String tail : List.of(
                    "",
                    "data: [DONE]\n\n",
                    "data: {\"error\":\"secret\"}\n\n",
                    "data: " + "x".repeat(LIMIT) + "\n\n")) {
                fixture.onResource.set((exchange, url, body) -> {
                    reply(exchange, "text/event-stream", bytes(delta + tail));
                    return true;
                });
                var response = fixture.gateway.postBytes(path, caller, MULTIPART, request);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(new String(response.body(), StandardCharsets.UTF_8))
                        .startsWith(delta)
                        .contains("upstream_error")
                        .doesNotContain("[DONE]", "secret");
                assertThat(fixture.observed.remove().apiKey()).isEqualTo("primary-key");
                assertThat(fixture.observed).isEmpty();
            }
            var held = new CountDownLatch(1);
            fixture.onResource.set((exchange, url, body) -> {
                sendAndHold(exchange, bytes(delta), held);
                return true;
            });
            try {
                try (var stream = fixture.gateway
                        .postBytes(path, caller, MULTIPART, request, HttpResponse.BodyHandlers.ofInputStream())
                        .body()) {
                    assertThat(stream.readNBytes(bytes(delta).length)).isEqualTo(bytes(delta));
                }
                assertThat(awaitSettlement(fixture, modelId).clientClosed()).isOne();
            } finally {
                held.countDown();
            }
            assertThat(fixture.observed.remove().apiKey()).isEqualTo("primary-key");
            assertThat(fixture.observed).isEmpty();

            fixture.onResource.set((exchange, url, body) -> {
                if (url.startsWith("/openai/v1/")) reply(exchange, 429, "application/json", bytes("{}"));
                else
                    reply(
                            exchange,
                            "text/event-stream",
                            bytes("data: {\"type\":\"transcript.text.done\",\"text\":\"tea\"}\n\n"));
                return true;
            });
            var response = fixture.gateway.postBytes(path, caller, MULTIPART, request);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).contains("transcript.text.done", "tea");
            assertThat(fixture.observed.remove().apiKey()).isEqualTo("primary-key");
            var retried = fixture.observed.remove();
            assertThat(retried.apiKey()).isEqualTo("backup-key");
            assertThat(retried.body()).isEqualTo(form(text("model", "backup-native"), audio, text("stream", "true")));
            assertThat(fixture.observed).isEmpty();
            var totals = awaitSettlement(fixture, modelId);
            assertThat(totals.attempts()).isEqualTo(9);
            assertThat(totals.succeeded()).isOne();
            assertThat(totals.upstreamErrors()).isEqualTo(7);
            assertThat(totals.reported()).isZero();
        }
    }

    @Test
    void appliesTheTargetStreamTimeoutBeforeAndAfterTheFirstTranscript() throws Exception {
        try (var fixture = new Fixture()) {
            var provider = fixture.provider("v1", "primary-key");
            String alias = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
            String modelId = fixture.modelIds.get(alias);
            fixture.registry.replaceFallbacks(
                    fixture.team,
                    modelId,
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            null,
                            0,
                            LlmRoutingTags.EMPTY,
                            new LlmTargetTimeouts.Policy(new LlmTargetTimeouts(0, 750), Map.of())));
            String caller = fixture.caller(alias);
            var request =
                    form(text("model", alias), file("file", "input.wav", "audio/wav", WAV), text("stream", "true"));
            String delta = "data: {\"type\":\"transcript.text.delta\",\"delta\":\"abc\"}\n\n";
            for (String start : List.of(": waiting\n\n", delta)) {
                var held = new CountDownLatch(1);
                fixture.onResource.set((exchange, url, body) -> {
                    sendAndHold(exchange, bytes(start), held);
                    return true;
                });
                try {
                    var response = fixture.gateway.postBytes("/v1/audio/transcriptions", caller, MULTIPART, request);
                    assertThat(response.statusCode()).isEqualTo(start.equals(delta) ? 200 : 504);
                    var body = new String(response.body(), StandardCharsets.UTF_8);
                    assertThat(body).contains("upstream_timeout").doesNotContain("[DONE]");
                    if (start.equals(delta)) assertThat(body).startsWith(delta);
                } finally {
                    held.countDown();
                }
            }
            assertThat(awaitSettlement(fixture, modelId).timedOut()).isEqualTo(2);
            assertThat(fixture.observed).hasSize(2);
        }
    }

    private static void sendAndHold(HttpExchange exchange, byte[] delta, CountDownLatch release) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(delta);
        exchange.getResponseBody().flush();
        try {
            if (!release.await(4, TimeUnit.SECONDS)) throw new IOException("First delta was buffered");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static LlmUsageStore.Aggregate awaitSettlement(Fixture fixture, String modelId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        var totals = fixture.usage.aggregate(fixture.team, null, modelId);
        while (totals.pending() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
            totals = fixture.usage.aggregate(fixture.team, null, modelId);
        }
        assertThat(totals.pending()).isZero();
        return totals;
    }

    @Test
    void forwardsAllFiveMediaRoutesWithAzureAuthVersionAndModelRules() throws Exception {
        try (var fixture = new Fixture()) {
            for (String version : List.of("", "2025-03-01-preview", "v1")) {
                var provider = fixture.provider(version, "fixture-key");
                String generation = fixture.alias(provider, LlmRegistry.Capability.IMAGE_GENERATION);
                String editing = fixture.alias(provider, LlmRegistry.Capability.IMAGE_EDITING);
                String speech = fixture.alias(provider, LlmRegistry.Capability.SPEECH);
                String transcription = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
                String translation = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSLATION);
                var caller = fixture.caller();

                var generated = json(
                        fixture.gateway.post(
                                "/v1/images/generations",
                                caller,
                                "{\"model\":\"" + generation + "\",\"prompt\":\"青\"}"),
                        200);
                assertThat(generated.path("data").path(0).path("b64_json").asText())
                        .isEqualTo(PNG);
                assertThat(generated.path("usage").path("total_tokens").intValue())
                        .isEqualTo(5);
                var generationWire = fixture.wire("images/generations", version, "2025-04-01-preview");
                var generationPayload = OpenAiChatJson.requestObject(generationWire.body());
                assertThat(generationPayload.path("prompt").asText()).isEqualTo("青");
                if ("v1".equals(version)) {
                    assertThat(generationPayload.path("model").asText()).isEqualTo(DEPLOYMENT);
                } else {
                    assertThat(generationPayload.has("model")).isFalse();
                }
                var settled = fixture.usage.aggregate(fixture.team, null, fixture.modelIds.get(generation));
                assertThat(settled.reported()).isOne();
                assertThat(settled.total()).isEqualByComparingTo("5");

                var image = file(
                        "image", "input.png", "image/png", Base64.getDecoder().decode(PNG));
                var prompt = text("prompt", "描く");
                var model = text("model", editing);
                // Verify leading and trailing removal, and replacement between two parts.
                byte[] editBody =
                        switch (version) {
                            case "" -> form(model, image, prompt);
                            case "v1" -> form(image, model, prompt);
                            default -> form(image, prompt, model);
                        };
                var edited = fixture.gateway.postBytes("/v1/images/edits", caller, MULTIPART, editBody);
                assertThat(edited.statusCode()).isEqualTo(200);
                assertThat(OpenAiChatJson.object(edited.body())
                                .path("data")
                                .path(0)
                                .path("b64_json")
                                .asText())
                        .isEqualTo(PNG);
                var editWire = fixture.wire("images/edits", version, "2025-04-01-preview");
                assertThat(editWire.contentType()).isEqualTo(MULTIPART);
                assertThat(editWire.body())
                        .isEqualTo(
                                "v1".equals(version)
                                        ? form(image, text("model", DEPLOYMENT), prompt)
                                        : form(image, prompt));

                var spoken = fixture.gateway.postBytes(
                        "/v1/audio/speech",
                        caller,
                        "application/json",
                        bytes("{\"model\":\"" + speech + "\",\"input\":\"你好\",\"voice\":\"alloy\"}"));
                assertThat(spoken.statusCode()).isEqualTo(200);
                assertThat(spoken.body()).isEqualTo(AUDIO);
                assertThat(OpenAiChatJson.requestObject(fixture.wire("audio/speech", version, "2025-04-01-preview")
                                        .body())
                                .path("model")
                                .asText())
                        .isEqualTo(DEPLOYMENT);

                fixture.assertAudio("transcriptions", transcription, caller, version);
                fixture.assertAudio("translations", translation, caller, version);

                // A granted media alias is still unusable on an unrelated route.
                json(
                        fixture.gateway.post(
                                "/v1/images/generations",
                                caller,
                                "{\"model\":\"" + speech + "\",\"prompt\":\"not an image alias\"}"),
                        403);
                assertThat(fixture.observed).isEmpty();
            }
        }
    }

    @Test
    void rechecksAzureRegistrationAfterEntraExchangeBeforeSendingMedia() throws Exception {
        try (var fixture = new Fixture()) {
            var provider = fixture.provider("v1", ENTRA);
            String model = fixture.alias(provider, LlmRegistry.Capability.IMAGE_GENERATION);
            String caller = fixture.caller();
            String input = "{\"model\":\"" + model + "\",\"prompt\":\"one\"}";

            json(fixture.gateway.post("/v1/images/generations", caller, input), 200);
            var wire = fixture.observed.remove();
            assertThat(wire.path()).isEqualTo("/openai/v1/images/generations");
            assertThat(wire.authorization()).isEqualTo("Bearer fresh-fixture");
            assertThat(wire.apiKey()).isNull();

            fixture.onExchange.set(() -> fixture.registry.updateProvider(provider, true, "rotated-fixture"));
            var rejected = fixture.gateway.post("/v1/images/generations", caller, input);
            assertThat(json(rejected, 403).path("error").path("code").asText()).isEqualTo("model_access_denied");
            assertThat(rejected.body()).doesNotContain("fresh-fixture", "fixture-only", "rotated-fixture");
            assertThat(fixture.observed).isEmpty();

            json(fixture.gateway.post("/v1/images/generations", caller, input), 200);
            assertThat(fixture.observed.remove().apiKey()).isEqualTo("rotated-fixture");
        }
    }

    static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    @Test
    void keepsAzureFileHandlesBoundAcrossUploadListFetchContentAndDeletion() throws Exception {
        try (var fixture = new Fixture()) {
            for (String version : List.of("", "2025-03-01-preview", "v1")) {
                boolean entra = "v1".equals(version);
                var provider = fixture.provider(version, entra ? ENTRA : "fixture-key");
                String alias = fixture.alias(provider, LlmRegistry.Capability.FILES);
                String caller = fixture.caller(alias);
                byte[] input = form(
                        text("purpose", "fine-tune"),
                        file("file", "input.jsonl", "application/octet-stream", bytes(FILE_CONTENT)));
                var uploaded = fixture.gateway.postBytes("/v1/files", caller, MULTIPART, input);
                assertThat(uploaded.statusCode()).isEqualTo(200);
                var item = OpenAiChatJson.object(uploaded.body());
                String id = item.path("id").asText();
                assertThat(OpenAiFilesWire.publicId(id)).isTrue();
                assertThat(id).isNotEqualTo(NATIVE_FILE);
                assertThat(item.path("status").asText()).isEqualTo("uploaded");
                assertThat(item.path("bytes").intValue()).isEqualTo(bytes(FILE_CONTENT).length);
                var uploadWire = fixture.resourceWire("POST", "files", version, entra);
                assertThat(uploadWire.body()).isEqualTo(input);
                assertThat(uploadWire.contentType()).contains("boundary=" + BOUNDARY);

                String path = "/v1/files/" + id;
                var listing = json(fixture.gateway.get("/v1/files", caller), 200);
                assertThat(listing.path("data").path(0).path("id").asText()).isEqualTo(id);
                assertThat(fixture.observed).isEmpty();

                assertThat(json(fixture.gateway.get(path, caller), 200)
                                .path("status")
                                .asText())
                        .isEqualTo("processed");
                fixture.resourceWire("GET", "files/" + NATIVE_FILE, version, entra);
                var content = fixture.gateway.get(path + "/content", caller);
                assertThat(content.statusCode()).isEqualTo(200);
                assertThat(content.body()).isEqualTo(FILE_CONTENT);
                fixture.resourceWire("GET", "files/" + NATIVE_FILE + "/content", version, entra);

                if (entra) {
                    fixture.onExchange.set(() -> fixture.registry.updateProvider(provider, true, "rotated-fixture"));
                    json(fixture.gateway.get(path, caller), 403);
                    assertThat(fixture.observed).isEmpty();
                    assertThat(json(fixture.gateway.get(path, caller), 409)
                                    .path("error")
                                    .path("code")
                                    .asText())
                            .isEqualTo("file_provider_changed");
                } else {
                    assertThat(json(fixture.gateway.delete(path, caller), 200)
                                    .path("id")
                                    .asText())
                            .isEqualTo(id);
                    fixture.resourceWire("DELETE", "files/" + NATIVE_FILE, version, false);
                    json(fixture.gateway.get(path, caller), 404);
                }
                assertThat(fixture.observed).isEmpty();
            }
        }
    }

    static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] text(String name, String value) throws IOException {
        return part("Content-Disposition: form-data; name=\"" + name + "\"", bytes(value));
    }

    static byte[] file(String name, String filename, String type, byte[] data) throws IOException {
        return part(
                "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n"
                        + "Content-Type: " + type,
                data);
    }

    private static byte[] part(String headers, byte[] data) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(bytes("--" + BOUNDARY + "\r\n" + headers + "\r\n\r\n"));
        out.write(data);
        out.write(bytes("\r\n"));
        return out.toByteArray();
    }

    static byte[] form(byte[]... parts) throws IOException {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        out.write(bytes("--" + BOUNDARY + "--\r\n"));
        return out.toByteArray();
    }

    private static void reply(HttpExchange exchange, String mediaType, byte[] body) throws IOException {
        reply(exchange, 200, mediaType, body);
    }

    static void reply(HttpExchange exchange, int status, String mediaType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mediaType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    record Wire(String method, String path, String apiKey, String authorization, String contentType, byte[] body) {}

    @FunctionalInterface
    interface BeforeToken {
        void run() throws Exception;
    }

    @FunctionalInterface
    interface ResourceReply {
        boolean handle(HttpExchange exchange, String path, byte[] body) throws IOException;
    }

    static final class Fixture implements AutoCloseable {
        final ConcurrentLinkedQueue<Wire> observed = new ConcurrentLinkedQueue<>();
        final AtomicReference<BeforeToken> onExchange = new AtomicReference<>();
        final AtomicReference<ResourceReply> onResource = new AtomicReference<>();
        final LinkedHashMap<String, String> modelIds = new LinkedHashMap<>();
        final HttpServer upstream;
        final HikariDataSource db;
        final ApacheLlmTransport transport;
        final OpenAiChatAdapter adapter;
        final NettyHttp1TestServer gateway;
        final JdbcLlmRegistry registry;
        final JdbcLlmUsageStore usage;
        final DataPlaneAuditService securityQueue;
        final String origin;
        final String team;
        final String session;

        Fixture() throws Exception {
            this(new LlmChatGuardrails());
        }

        Fixture(LlmChatGuardrails rules) throws Exception {
            this(rules, icu.funkye.clever.config.RuntimeSettings.getenv());
        }

        Fixture(Map<String, String> settings) throws Exception {
            this(new LlmChatGuardrails(), settings);
        }

        Fixture(LlmChatGuardrails rules, Map<String, String> settings) throws Exception {
            this(rules, settings, false);
        }

        Fixture(LlmChatGuardrails rules, Map<String, String> settings, boolean auditDenials) throws Exception {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext("/", this::handle);
            upstream.start();
            origin = "http://127.0.0.1:" + upstream.getAddress().getPort();

            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            db = new HikariDataSource(config);
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            team = identities.createTeam("media", "", owner.id(), List.of()).id();
            var jwt = new LocalJwtService(Optional.of("fixture-azure-media-signing-key-longer-than-thirty-two"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var tokens = new JdbcApiTokenStore(db);
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            usage = new JdbcLlmUsageStore(db);
            transport = new ApacheLlmTransport(2, TIMEOUT);
            adapter = new OpenAiChatAdapter(
                    transport,
                    TIMEOUT,
                    LIMIT,
                    LIMIT,
                    PlatformRuntimeMetrics.disabled(),
                    usage,
                    new AzureOpenAi(transport, URI.create(origin)),
                    settings);
            var router = new Router();
            new LlmManagementApi(auth, registry, targets, audit).register(router, usage);
            new TokenApi(auth, tokens, jwt, audit, registry).register(router);
            securityQueue = auditDenials ? new DataPlaneAuditService(audit, new DataPlaneAuditSettings(false)) : null;
            new OpenAiApi(
                            new LlmCallerAccess(auth, registry, targets),
                            adapter,
                            LIMIT,
                            LIMIT,
                            null,
                            icu.funkye.clever.observability.TelemetryTracer.disabled(),
                            rules,
                            null,
                            null,
                            auditDenials
                                    ? new SecurityAuditService(securityQueue, true, false)
                                    : SecurityAuditService.disabled())
                    .register(router, new JdbcLlmFileStore(db), new JdbcLlmJobStore(db, usage.objectEvents()));
            gateway = new NettyHttp1TestServer(router);
            long now = Instant.now().getEpochSecond();
            session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (path.endsWith("/oauth2/v2.0/token")) {
                    var mutate = onExchange.getAndSet(null);
                    try {
                        if (mutate != null) mutate.run();
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                    reply(
                            exchange,
                            "application/json",
                            bytes("{\"access_token\":\"fresh-fixture\",\"expires_in\":60,\"token_type\":\"Bearer\"}"));
                    return;
                }
                var headers = exchange.getRequestHeaders();
                observed.add(new Wire(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().toASCIIString(),
                        headers.getFirst("api-key"),
                        headers.getFirst("authorization"),
                        headers.getFirst("content-type"),
                        body));
                var resource = onResource.get();
                if (resource != null && resource.handle(exchange, path, body)) return;
                if (path.contains("/files")) {
                    fileReply(exchange, path);
                } else if (path.endsWith("/audio/speech")) {
                    reply(exchange, "audio/mpeg", AUDIO);
                } else if (path.contains("/audio/")) {
                    reply(exchange, "application/json", bytes("{\"text\":\"一杯茶\"}"));
                } else {
                    reply(
                            exchange,
                            "application/json",
                            bytes(
                                    """
                            {"created":17,"data":[{"b64_json":"%s"}],
                            "usage":{"input_tokens":2,"output_tokens":3,"total_tokens":5}}
                            """
                                            .formatted(PNG)));
                }
            }
        }

        private static void fileReply(HttpExchange exchange, String path) throws IOException {
            if (path.endsWith("/content")) {
                reply(exchange, "application/octet-stream", bytes(FILE_CONTENT));
                return;
            }
            var response =
                    OpenAiChatJson.JSON.createObjectNode().put("object", "file").put("id", NATIVE_FILE);
            if ("DELETE".equals(exchange.getRequestMethod())) {
                response.put("deleted", true);
            } else {
                response.put("filename", "input.jsonl")
                        .put("purpose", "fine-tune")
                        .put("created_at", 17);
                if ("POST".equals(exchange.getRequestMethod())) {
                    response.put("status", "pending");
                } else {
                    response.put("status", "processed").put("bytes", bytes(FILE_CONTENT).length);
                }
            }
            reply(
                    exchange,
                    "POST".equals(exchange.getRequestMethod()) ? 201 : 200,
                    "application/json",
                    bytes(response.toString()));
        }

        LlmRegistry.Provider provider(String version, String secret) throws Exception {
            String base = version.isEmpty() ? origin : origin + "?api-version=" + version;
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "azure-" + (version.isEmpty() ? "default" : version),
                    base,
                    AzureOpenAi.ADAPTER,
                    true,
                    true,
                    0);
            registry.createProvider(provider, secret);
            return provider;
        }

        String alias(LlmRegistry.Provider provider, LlmRegistry.Capability capability) throws Exception {
            String name = "alias-" + provider.name() + "-" + capability.wireName();
            var model = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", name)
                    .put("provider_id", provider.id())
                    .put("provider_model", DEPLOYMENT)
                    .put("capability", capability.wireName());
            modelIds.put(
                    name,
                    json(gateway.post("/teams/" + team + "/llm/models", session, model.toString()), 201)
                            .path("id")
                            .asText());
            return name;
        }

        String caller(String... allowed) throws Exception {
            var request = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "media caller " + UUID.randomUUID())
                    .put("team_id", team);
            request.putArray("permissions").add("llm.invoke");
            var ids = request.putArray("allowed_model_ids");
            if (allowed.length == 0) modelIds.values().forEach(ids::add);
            else for (String alias : allowed) ids.add(modelIds.get(alias));
            return json(gateway.post("/tokens", session, request.toString()), 201)
                    .path("access_token")
                    .asText();
        }

        Wire resourceWire(String method, String operation, String version, boolean entra) {
            var wire = observed.remove();
            assertThat(wire.method()).isEqualTo(method);
            int query = operation.indexOf('?');
            String resourcePath = query < 0 ? operation : operation.substring(0, query);
            String options = query < 0 ? "" : "&" + operation.substring(query + 1);
            assertThat(wire.path())
                    .isEqualTo(
                            "v1".equals(version)
                                    ? "/openai/v1/" + operation
                                    : "/openai/" + resourcePath + "?api-version="
                                            + (version.isEmpty() ? "2024-10-21" : version) + options);
            assertThat(wire.apiKey()).isEqualTo(entra ? null : "fixture-key");
            assertThat(wire.authorization()).isEqualTo(entra ? "Bearer fresh-fixture" : null);
            return wire;
        }

        Wire wire(String operation, String version, String defaultVersion) {
            var wire = observed.remove();
            assertThat(wire.path())
                    .isEqualTo(
                            "v1".equals(version)
                                    ? "/openai/v1/" + operation
                                    : "/openai/deployments/" + DEPLOYMENT + "/" + operation + "?api-version="
                                            + (version.isEmpty() ? defaultVersion : version));
            assertThat(wire.apiKey()).isEqualTo("fixture-key");
            assertThat(wire.authorization()).isNull();
            return wire;
        }

        void assertAudio(String action, String alias, String caller, String version) throws Exception {
            var file = file("file", "input.wav", "audio/wav", WAV);
            var response =
                    gateway.postBytes("/v1/audio/" + action, caller, MULTIPART, form(text("model", alias), file));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(OpenAiChatJson.object(response.body()).path("text").asText())
                    .isEqualTo("一杯茶");
            var audio = wire("audio/" + action, version, "2024-10-21");
            assertThat(audio.contentType()).isEqualTo(MULTIPART);
            assertThat(audio.body()).isEqualTo(form(text("model", DEPLOYMENT), file));
        }

        @Override
        public void close() {
            gateway.close();
            if (securityQueue != null) securityQueue.close();
            adapter.close();
            transport.close();
            db.close();
            upstream.stop(0);
        }
    }
}
