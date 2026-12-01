package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiChatAudioContractTest {
    private static final String PATH = "/v1/chat/completions";
    private static final int LIMIT = 4_096;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int EXPIRES = 1_900_000_000;
    private static final String SAMPLES = "AAH+/w==";
    private static final byte[] FIRST = frame("{\"audio\":{\"id\":\"audio_abc\",\"data\":\"" + SAMPLES + "\"}}", null);

    @Test
    @Timeout(25)
    void governedBufferedAudioValidatesOptionsAliasAndReportedUsage() throws Exception {
        try (var fixture = new Fixture()) {
            var body = request("speaker", false, "wav");
            assertThat(fixture.gateway.post(PATH, null, body.toString()).statusCode())
                    .isEqualTo(401);
            assertThat(fixture.post(request("text-only", false, "wav")).statusCode())
                    .isEqualTo(400);
            assertThat(fixture.post(request("ungranted", false, "wav")).statusCode())
                    .isEqualTo(403);
            assertThat(fixture.post(request("speaker", true, "wav")).statusCode())
                    .isEqualTo(400);
            var invalid = body.deepCopy();
            invalid.putArray("modalities").add("audio").add("audio");
            assertThat(fixture.post(invalid).statusCode()).isEqualTo(400);
            var invalidAudio = body.deepCopy();
            invalidAudio.putObject("audio");
            assertThat(fixture.post(invalidAudio).statusCode()).isEqualTo(400);
            var tools = body.deepCopy();
            tools.putArray("tools");
            assertThat(fixture.post(tools).statusCode()).isEqualTo(400);
            assertThat(fixture.wire).isEmpty();
            assertThat(fixture.totals().attempts()).isZero();

            var result = fixture.post(body);
            assertThat(result.statusCode()).isEqualTo(200);
            var response = JSON.readTree(result.body());
            assertThat(response.path("model").textValue()).isEqualTo("speaker");
            assertThat(response.at("/choices/0/message/content").isNull()).isTrue();
            assertThat(response.at("/choices/0/message/audio/id").textValue()).isEqualTo("audio_abc");
            assertThat(response.at("/choices/0/message/audio/transcript").textValue())
                    .isEqualTo("你好");
            assertThat(response.at("/choices/0/message/audio/data").textValue()).isEqualTo(SAMPLES);
            assertThat(response.at("/choices/0/message/audio/expires_at").intValue())
                    .isEqualTo(EXPIRES);
            assertThat(response.at("/usage/completion_tokens_details/audio_tokens")
                            .intValue())
                    .isEqualTo(3);
            assertThat(result.headers().firstValue("x-clever-cache")).isEmpty();
            assertThat(fixture.post(body).headers().firstValue("x-clever-cache"))
                    .isEmpty();
            for (int i = 0; i < 2; i++) {
                var accepted = fixture.wire.remove();
                assertThat(accepted.path()).isEqualTo(PATH);
                assertThat(accepted.authorization()).isEqualTo("Bearer primary");
                assertThat(accepted.body().path("model").textValue()).isEqualTo("native-audio");
                assertThat(accepted.body().path("audio")).isEqualTo(body.path("audio"));
                assertThat(accepted.body().path("modalities")).isEqualTo(body.path("modalities"));
            }
            var report = fixture.totals();
            assertThat(report.attempts()).isEqualTo(2);
            assertThat(report.reported()).isEqualTo(2);
            assertThat(report.total()).isEqualByComparingTo("16");
            assertThat(report.firstContentEvents()).isEqualTo(2);

            fixture.reply.set(e -> buffered(e, "not base64", "bad", true));
            assertThat(fixture.post(body).statusCode()).isEqualTo(502);
            fixture.reply.set(e -> buffered(e, SAMPLES, "no usage", false));
            assertThat(fixture.post(body).statusCode()).isEqualTo(200);
            var after = fixture.totals();
            assertThat(after.attempts()).isEqualTo(4);
            assertThat(after.reported()).isEqualTo(2);
            assertThat(after.estimates().attempts()).isZero();

            fixture.reply.set(e -> buffered(e, null, "ordinary Chat", true));
            var ordinary = body.deepCopy();
            ordinary.remove(List.of("modalities", "audio"));
            for (String alias : List.of("text-only", "speaker")) {
                ordinary.put("model", alias);
                var textResponse = fixture.post(ordinary);
                assertThat(textResponse.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(textResponse.body())
                                .at("/choices/0/message/content")
                                .textValue())
                        .isEqualTo("ordinary Chat");
            }
        }
    }

    @Test
    @Timeout(25)
    void streamsIncrementallyAndNeverReplaysAfterMalformedOrOversizeFrames() throws Exception {
        try (var fixture = new Fixture()) {
            var tail = new CountDownLatch(1);
            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                await(tail);
                finishStream(e, "你好", "世界");
            });
            var response = fixture.open();
            assertThat(response.statusCode()).isEqualTo(200);
            try (var in = response.body()) {
                String first = readFrame(in);
                assertThat(first).contains(SAMPLES, "\"model\":\"speaker\"").doesNotContain("upstream-model");
                tail.countDown();
                var rest = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(rest).contains("你好", "世界", "\"expires_at\":" + EXPIRES, "\"audio_tokens\":3", "[DONE]");
            } finally {
                tail.countDown();
            }
            assertThat(fixture.wire.remove().path()).isEqualTo(PATH);

            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                write(e, frame("{\"audio\":{\"data\":\"not-base64\"}}", null));
            });
            assertTruncated(fixture);
            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                var large = frame("{\"audio\":{\"data\":\"" + "A".repeat(3000) + "\"}}", null);
                write(e, large);
                write(e, large);
            });
            assertTruncated(fixture);
            assertThat(fixture.wire).isEmpty();
            var totals = fixture.awaitAttempts(3);
            assertThat(totals.succeeded()).isOne();
            assertThat(totals.upstreamErrors()).isEqualTo(2);
            assertThat(totals.reported()).isOne();
            assertThat(totals.estimates().attempts()).isZero();
        }
    }

    @Test
    @Timeout(25)
    void cancellationClosesTheStartedAttemptAndOutputPolicyChecksTheFullTranscript() throws Exception {
        try (var fixture = new Fixture()) {
            var hold = new CountDownLatch(1);
            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                await(hold);
            });
            try {
                try (var in = fixture.open().body()) {
                    assertThat(readFrame(in)).contains(SAMPLES);
                }
                assertThat(fixture.awaitAttempts(1).clientClosed()).isOne();
            } finally {
                hold.countDown();
            }
            assertThat(fixture.wire.remove().path()).isEqualTo(PATH);
            assertThat(fixture.wire).isEmpty();

            fixture.registry.replaceChatPolicy(
                    fixture.team,
                    fixture.modelId,
                    new LlmRegistry.ChatPolicy(
                            1,
                            new LlmChatGuardrails.Policy(
                                    LlmChatGuardrails.Mode.ENFORCE,
                                    List.of(new LlmChatGuardrails.Rule(
                                            LlmChatGuardrails.Direction.OUTPUT,
                                            LlmChatGuardrails.Action.REDACT,
                                            "secret"))),
                            60));
            fixture.reply.set(e -> buffered(e, SAMPLES, "secret", true));
            var blocked = fixture.post(request("speaker", false, "wav"));
            assertThat(blocked.statusCode()).isEqualTo(422);
            assertThat(blocked.body()).contains("guardrail_blocked").doesNotContain(SAMPLES, "secret");
            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                finishStream(e, "sec", "ret");
            });
            try (var in = fixture.open().body()) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(text).contains("guardrail_blocked").doesNotContain(SAMPLES, "[DONE]", "secret");
            }
            assertThat(fixture.wire).extracting(Wire::path).containsExactly(PATH, PATH);
        }
    }

    @Test
    @Timeout(25)
    void usesTheAzureOpenAiDeploymentAndApiKeyForBothWireShapes() throws Exception {
        try (var fixture = new Fixture()) {
            var request = request("azure-audio", false, "wav");
            request.withObjectProperty("audio").putObject("voice").put("id", "voice_custom");
            var response = fixture.post(request);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(response.body())
                            .at("/choices/0/message/audio/data")
                            .textValue())
                    .isEqualTo(SAMPLES);

            fixture.reply.set(e -> {
                startStream(e);
                write(e, FIRST);
                finishStream(e, "streamed", " audio");
            });
            var stream = fixture.gateway.postStream(
                    PATH, fixture.token, request("azure-audio", true, "pcm16").toString(), Map.of());
            assertThat(stream.statusCode()).isEqualTo(200);
            try (var in = stream.body()) {
                var frames = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(frames).contains("\"model\":\"azure-audio\"", SAMPLES, "[DONE]");
            }
            assertThat(fixture.wire).hasSize(2).allSatisfy(wire -> {
                assertThat(wire.path()).isEqualTo("/openai/v1/chat/completions");
                assertThat(wire.apiKey()).isEqualTo("azure-api-key");
                assertThat(wire.authorization()).isNull();
                assertThat(wire.body().path("model").textValue()).isEqualTo("native-deployment");
            });
            assertThat(fixture.wire.remove().body().path("audio")).isEqualTo(request.path("audio"));
        }
    }

    private static void assertTruncated(Fixture fixture) throws Exception {
        try (var stream = fixture.open().body()) {
            String written = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(written).contains(SAMPLES, "upstream_error").doesNotContain("[DONE]", "not-base64");
            assertThat(written.getBytes(StandardCharsets.UTF_8).length).isLessThan(LIMIT);
        }
        assertThat(fixture.wire.remove().path()).isEqualTo(PATH);
    }

    private static ObjectNode request(String model, boolean stream, String format) {
        var request = JSON.createObjectNode().put("model", model).put("stream", stream);
        request.putArray("messages").addObject().put("role", "user").put("content", "Read this aloud.");
        request.putArray("modalities").add("text").add("audio");
        request.putObject("audio").put("voice", "alloy").put("format", format);
        if (stream) request.putObject("stream_options").put("include_usage", true);
        return request;
    }

    private static ObjectNode usage() {
        var usage = JSON.createObjectNode()
                .put("prompt_tokens", 3)
                .put("completion_tokens", 5)
                .put("total_tokens", 8);
        usage.putObject("completion_tokens_details").put("audio_tokens", 3);
        return usage;
    }

    private static void buffered(HttpExchange exchange, String data, String transcript, boolean report)
            throws IOException {
        var body = JSON.createObjectNode()
                .put("id", "buffered")
                .put("object", "chat.completion")
                .put("model", "upstream-model")
                .put("created", 1);
        var message = body.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "stop")
                .putObject("message")
                .put("role", "assistant")
                .putNull("content");
        if (data == null) message.put("content", transcript);
        else {
            message.putObject("audio")
                    .put("id", "audio_abc")
                    .put("data", data)
                    .put("expires_at", EXPIRES)
                    .put("transcript", transcript);
        }
        if (report) body.set("usage", usage());
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        write(exchange, bytes);
    }

    private static ObjectNode chunk() {
        return JSON.createObjectNode()
                .put("id", "streamed")
                .put("object", "chat.completion.chunk")
                .put("model", "upstream-model")
                .put("created", 1);
    }

    private static byte[] frame(String delta, String reason) {
        var chunk = chunk();
        chunk.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", reason)
                .set("delta", JSON.readTree(delta));
        return OpenAiStreamChunks.frame(JSON.writeValueAsBytes(chunk));
    }

    private static void finishStream(HttpExchange exchange, String first, String second) throws IOException {
        write(exchange, frame("{\"audio\":{\"transcript\":\"" + first + "\"}}", null));
        write(exchange, frame("{\"audio\":{\"transcript\":\"" + second + "\"}}", null));
        write(exchange, frame("{\"audio\":{\"expires_at\":" + EXPIRES + "}}", null));
        write(exchange, frame("{}", "stop"));
        var usage = chunk();
        usage.putArray("choices");
        usage.set("usage", usage());
        write(exchange, OpenAiStreamChunks.frame(JSON.writeValueAsBytes(usage)));
        write(exchange, OpenAiStreamChunks.DONE);
    }

    private static String readFrame(InputStream in) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        for (int previous = -1, current; (current = in.read()) >= 0; previous = current) {
            bytes.write(current);
            if (previous == '\n' && current == '\n') break;
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static void await(CountDownLatch gate) throws IOException {
        try {
            if (gate.await(6, TimeUnit.SECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new IOException("Test did not release provider");
    }

    private static void startStream(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void write(HttpExchange exchange, byte[] bytes) throws IOException {
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().flush();
    }

    private record Wire(String path, String authorization, String apiKey, JsonNode body) {}

    @FunctionalInterface
    private interface Reply {
        void send(HttpExchange exchange) throws IOException;
    }

    private static final class Fixture implements AutoCloseable {
        final ConcurrentLinkedQueue<Wire> wire = new ConcurrentLinkedQueue<>();
        final AtomicReference<Reply> reply = new AtomicReference<>(e -> buffered(e, SAMPLES, "你好", true));
        final HttpServer upstream;
        final HikariDataSource database;
        final ApacheLlmTransport transport = new ApacheLlmTransport(4, TIMEOUT);
        final JdbcLlmRegistry registry;
        final JdbcLlmUsageStore usage;
        final OpenAiChatAdapter adapter;
        final NettyHttp1TestServer gateway;
        final String team;
        final String token;
        final String tokenId = UUID.randomUUID().toString();
        final String modelId = UUID.randomUUID().toString();

        Fixture() throws Exception {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            upstream.createContext("/", exchange -> {
                try (exchange) {
                    var path = exchange.getRequestURI().getPath();
                    wire.add(new Wire(
                            path,
                            exchange.getRequestHeaders().getFirst("Authorization"),
                            exchange.getRequestHeaders().getFirst("api-key"),
                            JSON.readTree(exchange.getRequestBody().readAllBytes())));
                    if (path.startsWith("/backup/")) buffered(exchange, SAMPLES, "unexpected backup", true);
                    else reply.get().send(exchange);
                }
            });
            upstream.start();
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            database = new HikariDataSource(config);
            new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            registry = new JdbcLlmRegistry(database, cipher);
            var identities = new JdbcIdentityStore(database);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            team = identities.createTeam("audio", "", owner.id(), List.of()).id();
            var jwt = new LocalJwtService(Optional.of("audio-test-signing-key-longer-than-thirty-two"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(database),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(database)));
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var primary = provider("primary", origin + "/v1");
            var backup = provider("backup", origin + "/backup/v1");
            registry.createModel(new LlmRegistry.Model(
                    modelId,
                    team,
                    "speaker",
                    primary,
                    "native-audio",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT_AUDIO_OUTPUT));
            var text = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "text-only", primary, "text", true, 0);
            registry.createModel(text);
            registry.createModel(new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "ungranted",
                    primary,
                    "other",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT_AUDIO_OUTPUT));
            registry.replaceFallbacks(
                    team,
                    modelId,
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup, "backup-audio"))));
            registry.replaceChatPolicy(team, modelId, new LlmRegistry.ChatPolicy(0, null, 60));
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    tokenId, owner.id(), "audio", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            String azureProvider = UUID.randomUUID().toString();
            String azureModel = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            azureProvider, team, "azure", origin + "/?api-version=v1", "azure-openai", true, true, 0),
                    "azure-api-key");
            registry.createModel(new LlmRegistry.Model(
                    azureModel,
                    team,
                    "azure-audio",
                    azureProvider,
                    "native-deployment",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT_AUDIO_OUTPUT));
            registry.issue(caller, Set.of(modelId, text.id(), azureModel));
            token = jwt.issueApiToken(caller);
            usage = new JdbcLlmUsageStore(database);
            adapter = new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var router = new Router();
            new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, LIMIT).register(router);
            gateway = new NettyHttp1TestServer(router);
        }

        private String provider(String name, String url) throws Exception {
            String id = UUID.randomUUID().toString();
            registry.createProvider(new LlmRegistry.Provider(id, team, name, url, "openai", true, true, 0), name);
            return id;
        }

        HttpResponse<String> post(ObjectNode request) throws Exception {
            return gateway.post(PATH, token, request.toString());
        }

        HttpResponse<InputStream> open() throws Exception {
            return gateway.postStream(
                    PATH, token, request("speaker", true, "pcm16").toString(), Map.of());
        }

        LlmUsageStore.Aggregate totals() throws Exception {
            return usage.aggregate(team, tokenId, modelId);
        }

        LlmUsageStore.Aggregate awaitAttempts(int expected) throws Exception {
            var stats = totals();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while ((stats.attempts() < expected || stats.pending() > 0) && System.nanoTime() < deadline) {
                Thread.sleep(20);
                stats = totals();
            }
            assertThat(stats.attempts()).isEqualTo(expected);
            assertThat(stats.pending()).isZero();
            return stats;
        }

        @Override
        public void close() {
            try {
                gateway.close();
                adapter.close();
                transport.close();
                database.close();
            } finally {
                upstream.stop(0);
                ((java.util.concurrent.ExecutorService) upstream.getExecutor()).close();
            }
        }
    }
}
