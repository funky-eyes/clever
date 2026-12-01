package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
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
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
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
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiSpeechContractTest {
    private static final String PATH = "/v1/audio/speech";
    private static final String REQUEST =
            """
            {"model":"speaker","input":"你好","voice":"alloy"}
            """;
    private static final String WAV_REQUEST =
            """
            {"model":"speaker","input":"你好","voice":"alloy","response_format":"wav",
            "instructions":"Speak calmly","speed":0.75,"stream_format":"audio"}
            """;
    private static final byte[] HEAD = new byte[] {0x00, (byte) 0xff, 0x01, (byte) 0x80};
    private static final byte[] TAIL = new byte[] {0x00, (byte) 0xfe, 0x02};
    private static final int LIMIT = 4096;
    private static final int REQUEST_LIMIT = 8192;
    private static final Duration TIMEOUT = Duration.ofSeconds(6);

    @Test
    void servesOnlyGrantedSpeechAndSettlesRealBinaryAndFallbackAttempts() throws Exception {
        try (var speech = new Fixture()) {
            var gateway = speech.gateway;
            json(gateway.post(PATH, null, REQUEST), 401);
            for (String alias : List.of("chat", "hidden", "foreign", "missing")) {
                json(gateway.post(PATH, speech.token, REQUEST.replace("speaker", alias)), 403);
            }
            json(
                    gateway.post(
                            "/v1/chat/completions",
                            speech.token,
                            """
                    {"model":"speaker","messages":[{"role":"user","content":"hello"}]}
                    """),
                    403);

            for (String invalid : List.of(
                    REQUEST.replace("你好", " "),
                    REQUEST.replace("你好", "x".repeat(4097)),
                    REQUEST.replace("\"alloy\"", "{\"id\":\"custom\"}"),
                    REQUEST.replace("alloy", "unknown"),
                    WAV_REQUEST.replace("wav", "mp4"),
                    WAV_REQUEST.replace("0.75", "\"0.75\""),
                    WAV_REQUEST.replace("0.75", "0.24"),
                    WAV_REQUEST.replace("\"audio\"", "\"sse\""),
                    WAV_REQUEST.replace("\"speed\":0.75", "\"speed\":0.75,\"speed\":0.75"),
                    REQUEST.stripTrailing() + "{}")) {
                json(gateway.post(PATH, speech.token, invalid), 400);
            }
            json(gateway.post(PATH, speech.token, REQUEST + " ".repeat(REQUEST_LIMIT)), 413);
            assertThat(speech.observed).isEmpty();
            assertThat(speech.totals().attempts()).isZero();

            var success = speech.open(REQUEST);
            assertBinary(success, "audio/mpeg", HEAD);
            assertWire(speech.observed.remove(), PATH, "primary", "private-model", "audio/mpeg", null);

            speech.reply.set(exchange -> reply(exchange, 200, "text/html", HEAD));
            json(gateway.post(PATH, speech.token, REQUEST), 502);
            assertThat(speech.observed.remove().path()).isEqualTo(PATH);

            speech.reply.set(exchange -> reply(exchange, 200, "audio/mpeg", new byte[LIMIT + 1]));
            json(gateway.post(PATH, speech.token, REQUEST), 502);
            assertThat(speech.observed.remove().path()).isEqualTo(PATH);

            speech.reply.set(exchange -> reply(exchange, 429, "application/json", HEAD));
            assertBinary(speech.open(WAV_REQUEST), "audio/wav", HEAD);
            assertWire(speech.observed.remove(), PATH, "primary", "private-model", "audio/wav", "wav");
            assertWire(speech.observed.remove(), "/backup" + PATH, "backup", "backup-native", "audio/wav", "wav");
            assertThat(speech.observed).isEmpty();

            var totals = speech.awaitTotals(row -> row.attempts() == 5 && row.pending() == 0);
            assertThat(totals.requests()).isEqualTo(4);
            assertThat(totals.succeeded()).isEqualTo(2);
            assertThat(totals.unavailable()).isEqualTo(2);
            assertThat(totals.reported()).isZero();
            assertThat(totals.estimates().attempts()).isZero();
            assertThat(totals.input()).isNull();
            assertThat(totals.output()).isNull();
            assertThat(totals.firstContentEvents()).isEqualTo(2);
        }
    }

    @Test
    void deliversFirstBytesBeforeTailAndSettlesLimitAndClientCloseWithoutReplay() throws Exception {
        try (var speech = new Fixture()) {
            var release = new CountDownLatch(1);
            speech.reply.set(exchange -> {
                chunked(exchange);
                exchange.getResponseBody().write(HEAD);
                exchange.getResponseBody().flush();
                await(release);
                exchange.getResponseBody().write(TAIL);
            });
            var streamed = speech.open(REQUEST);
            assertThat(streamed.statusCode()).isEqualTo(200);
            try (var stream = streamed.body()) {
                assertThat(stream.readNBytes(HEAD.length)).isEqualTo(HEAD);
                release.countDown();
                assertThat(stream.readAllBytes()).isEqualTo(TAIL);
            } finally {
                release.countDown();
            }
            assertThat(speech.observed.remove().path()).isEqualTo(PATH);

            var overflow = new CountDownLatch(1);
            speech.reply.set(exchange -> {
                chunked(exchange);
                exchange.getResponseBody().write(HEAD);
                exchange.getResponseBody().flush();
                await(overflow);
                exchange.getResponseBody().write(new byte[LIMIT]);
            });
            try (var stream = speech.open(REQUEST).body()) {
                assertThat(stream.readNBytes(HEAD.length)).isEqualTo(HEAD);
                overflow.countDown();
                var received = new ByteArrayOutputStream();
                assertThatThrownBy(() -> stream.transferTo(received)).isInstanceOf(IOException.class);
                assertThat(received.size() + HEAD.length).isLessThanOrEqualTo(LIMIT);
            } finally {
                overflow.countDown();
            }
            assertThat(speech.observed.remove().path()).isEqualTo(PATH);

            var abort = new CountDownLatch(1);
            speech.reply.set(exchange -> {
                chunked(exchange);
                exchange.getResponseBody().write(HEAD);
                exchange.getResponseBody().flush();
                await(abort);
            });
            try (var stream = speech.open(REQUEST).body()) {
                assertThat(stream.readNBytes(HEAD.length)).isEqualTo(HEAD);
            }
            try {
                var totals = speech.awaitTotals(row -> row.attempts() == 3 && row.pending() == 0);
                assertThat(totals.succeeded()).isOne();
                assertThat(totals.upstreamErrors()).isOne();
                assertThat(totals.clientClosed()).isOne();
            } finally {
                abort.countDown();
            }
            assertThat(speech.observed.remove().path()).isEqualTo(PATH);
            assertThat(speech.observed).isEmpty();
        }
    }

    @Test
    void rejectsHeadersFirstStallAndStopsOnIdleAfterBinaryDelivery() throws Exception {
        try (var speech = new Fixture();
                var streams = new OpenAiStreams(
                        speech.transport,
                        TIMEOUT,
                        Duration.ofSeconds(2),
                        Duration.ofMillis(200),
                        LIMIT,
                        PlatformRuntimeMetrics.disabled())) {
            var release = new CountDownLatch(1);
            var upstream = URI.create(speech.base + PATH);
            var request = new ApacheLlmTransport.Request(
                    upstream, Map.of(), REQUEST.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            speech.reply.set(exchange -> {
                chunked(exchange);
                await(release);
            });
            assertThatThrownBy(() -> streams.openSpeech(
                            request,
                            OpenAiSpeech.Format.MP3,
                            RequestAbortSignal.NONE,
                            null,
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(6)))
                    .isInstanceOf(HttpTimeoutException.class);
            release.countDown();

            var hold = new CountDownLatch(1);
            speech.reply.set(exchange -> {
                chunked(exchange);
                exchange.getResponseBody().write(HEAD);
                exchange.getResponseBody().flush();
                await(hold);
            });
            var response = streams.openSpeech(
                    request,
                    OpenAiSpeech.Format.MP3,
                    RequestAbortSignal.NONE,
                    null,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(6));
            var received = new ByteArrayOutputStream();
            try {
                assertThatThrownBy(() -> response.stream().produce(new GatewayStreamSink() {
                            public void write(byte[] chunk) {
                                received.writeBytes(chunk);
                            }

                            public boolean isOpen() {
                                return true;
                            }
                        }))
                        .isInstanceOf(HttpTimeoutException.class);
                assertThat(received.toByteArray()).isEqualTo(HEAD);
            } finally {
                hold.countDown();
                response.abortStream();
            }
        }
    }

    private static void assertBinary(HttpResponse<InputStream> response, String mime, byte[] content)
            throws IOException {
        try (var body = response.body()) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().allValues("content-type")).containsExactly(mime);
            assertThat(response.headers().allValues("x-upstream-internal")).isEmpty();
            assertThat(body.readAllBytes()).isEqualTo(content);
        }
    }

    private static void assertWire(
            Wire wire, String path, String credential, String model, String mime, String format) {
        assertThat(wire.path()).isEqualTo(path);
        assertThat(wire.authorization()).containsExactly("Bearer " + credential);
        assertThat(wire.accept()).isEqualTo(mime + ", application/octet-stream");
        assertThat(wire.body().path("model").asText()).isEqualTo(model);
        assertThat(wire.body().path("input").asText()).isEqualTo("你好");
        assertThat(wire.body().path("voice").asText()).isEqualTo("alloy");
        if (format != null) {
            assertThat(wire.body().path("response_format").asText()).isEqualTo(format);
            assertThat(wire.body().path("stream_format").asText()).isEqualTo("audio");
            assertThat(wire.body().path("instructions").asText()).isEqualTo("Speak calmly");
            assertThat(wire.body().path("speed").decimalValue()).isEqualByComparingTo("0.75");
        }
    }

    private static void chunked(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "audio/mpeg");
        exchange.sendResponseHeaders(200, 0);
    }

    private static void reply(HttpExchange exchange, int status, String mediaType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mediaType);
        exchange.getResponseHeaders().set("X-Upstream-Internal", "provider-only");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) throw new IOException("Test did not release the provider");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as("Response %s", response.body()).isEqualTo(status);
        if (status >= 400) assertThat(response.body()).doesNotContain("provider-only", "private-model");
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    @FunctionalInterface
    private interface Reply {
        void send(HttpExchange exchange) throws IOException;
    }

    private record Wire(String path, List<String> authorization, String accept, JsonNode body) {}

    private static final class Fixture implements AutoCloseable {
        final ConcurrentLinkedQueue<Wire> observed = new ConcurrentLinkedQueue<>();
        final AtomicReference<Reply> reply =
                new AtomicReference<>(exchange -> reply(exchange, 200, "audio/mpeg", HEAD));
        final HttpServer upstream;
        final HikariDataSource database;
        final ApacheLlmTransport transport = new ApacheLlmTransport(4, TIMEOUT);
        final JdbcLlmUsageStore usage;
        final OpenAiChatAdapter adapter;
        final NettyHttp1TestServer gateway;
        final String base;
        final String team;
        final String token;
        final String tokenId;
        final String aliasId;

        Fixture() throws Exception {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            upstream.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    observed.add(new Wire(
                            path,
                            exchange.getRequestHeaders().get("Authorization"),
                            exchange.getRequestHeaders().getFirst("Accept"),
                            OpenAiChatJson.object(exchange.getRequestBody().readAllBytes())));
                    if (path.startsWith("/backup/")) reply(exchange, 200, "audio/x-wav", HEAD);
                    else reply.get().send(exchange);
                }
            });
            upstream.start();
            base = "http://127.0.0.1:" + upstream.getAddress().getPort();

            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setPassword("");
            database = new HikariDataSource(config);
            new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(database, cipher);
            var identities = new JdbcIdentityStore(database);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            team = identities.createTeam("speech", "", owner.id(), List.of()).id();
            String other = identities.createTeam("outside", "", null, List.of()).id();
            var jwt = new LocalJwtService(Optional.of("test-only-speech-signing-key-longer-than-thirty-two"));
            var tokens = new JdbcApiTokenStore(database);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(database), identities);
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            usage = new JdbcLlmUsageStore(database);
            adapter = new OpenAiChatAdapter(
                    transport, TIMEOUT, REQUEST_LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage);

            var router = new Router();
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new TokenApi(auth, tokens, jwt, audit, registry).register(router);
            new OpenAiApi(new LlmCallerAccess(auth, registry, policy), adapter, REQUEST_LIMIT).register(router);
            gateway = new NettyHttp1TestServer(router);

            long now = Instant.now().getEpochSecond();
            String session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            var primary = provider(registry, team, "primary", base + "/v1");
            var backup = provider(registry, team, "backup", base + "/backup/v1");
            var foreign = provider(registry, other, "foreign", base + "/foreign/v1");
            var model = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "speaker")
                    .put("provider_id", primary.id())
                    .put("provider_model", "private-model")
                    .put("capability", "speech");
            var created = json(gateway.post("/teams/" + team + "/llm/models", session, model.toString()), 201);
            assertThat(created.path("capability").asText()).isEqualTo("speech");
            aliasId = created.path("id").asText();
            registry.replaceFallbacks(
                    team,
                    aliasId,
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "backup-native"))));
            var chat = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat", primary.id(), "chat-native", true, 0);
            registry.createModel(chat);
            registry.createModel(new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "hidden",
                    primary.id(),
                    "hidden-native",
                    true,
                    0,
                    LlmRegistry.Capability.SPEECH));
            registry.createModel(new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    other,
                    "foreign",
                    foreign.id(),
                    "foreign-native",
                    true,
                    0,
                    LlmRegistry.Capability.SPEECH));

            var tokenBody =
                    OpenAiChatJson.JSON.createObjectNode().put("name", "caller").put("team_id", team);
            tokenBody.putArray("permissions").add("llm.invoke");
            tokenBody.putArray("allowed_model_ids").add(aliasId).add(chat.id());
            var issued = json(gateway.post("/tokens", session, tokenBody.toString()), 201);
            token = issued.path("access_token").asText();
            tokenId = issued.path("token").path("id").asText();
        }

        HttpResponse<InputStream> open(String body) throws Exception {
            return gateway.postStream(PATH, token, body, Map.of());
        }

        LlmUsageStore.Aggregate totals() throws Exception {
            return usage.aggregate(team, tokenId, aliasId);
        }

        LlmUsageStore.Aggregate awaitTotals(Predicate<LlmUsageStore.Aggregate> ready) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            var totals = totals();
            while (!ready.test(totals) && System.nanoTime() < deadline) {
                Thread.sleep(20);
                totals = totals();
            }
            assertThat(ready.test(totals)).as("Settled totals %s", totals).isTrue();
            return totals;
        }

        private static LlmRegistry.Provider provider(JdbcLlmRegistry registry, String team, String name, String url)
                throws Exception {
            var provider =
                    new LlmRegistry.Provider(UUID.randomUUID().toString(), team, name, url, "openai", true, true, 0);
            registry.createProvider(provider, name);
            return provider;
        }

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
