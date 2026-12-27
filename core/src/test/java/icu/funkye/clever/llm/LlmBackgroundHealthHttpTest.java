package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmBackgroundHealthHttpTest {
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-fixture-background-health-signer"));
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final int LIMIT = 128 * 1024;
    private static final String RESPONSE =
            """
            {"id":"upstream","object":"chat.completion","model":"native","created":1,
            "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"answer"}}]}
            """;
    private static final String CHAT =
            """
            {"model":"chat","messages":[{"role":"user","content":"live caller"}]}
            """;

    @Test
    @Timeout(30)
    void checksCurrentPrimaryOnceAcrossReplicasAndSkipsItOnTheDataPlane() throws Exception {
        var status = new AtomicInteger(503);
        var customStatus = new AtomicInteger(503);
        var stall = new AtomicReference<CountDownLatch>();
        var customInput = new AtomicReference<tools.jackson.databind.JsonNode>();
        var probes = new AtomicInteger();
        var plainCalls = new AtomicInteger();
        var handledBy = new AtomicReference<String>();
        var firstProbe = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var rotatedProbe = new AtomicReference<CountDownLatch>();
        var releaseRotated = new AtomicReference<CountDownLatch>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody().readAllBytes());
                String model = input.path("model").textValue();
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                boolean probe = "Respond with OK."
                        .equals(input.path("messages").path(0).path("content").textValue());
                int code = 200;
                var gate = stall.get();
                if (gate != null && !gate.await(5, TimeUnit.SECONDS))
                    throw new AssertionError("timeout fixture was not released");
                if ("custom-native".equals(model)) {
                    customInput.set(input);
                    code = customStatus.get();
                } else if (probe) {
                    if (input.path("max_tokens").asInt() != 8
                            || input.path("messages").size() != 1) {
                        exchange.sendResponseHeaders(422, -1);
                        return;
                    }
                    if ("ignored-native".equals(model)) {
                        code = 429;
                    } else if ("primary-native".equals(model)) {
                        int call = probes.incrementAndGet();
                        if (call == 1) {
                            firstProbe.countDown();
                            if (!release.await(3, TimeUnit.SECONDS))
                                throw new AssertionError("fixture release timed out");
                        }
                        var running = rotatedProbe.get();
                        if (running != null && running.getCount() > 0) {
                            running.countDown();
                            if (!releaseRotated.get().await(3, TimeUnit.SECONDS))
                                throw new AssertionError("fixture rotation release timed out");
                        }
                        code = authorization.equals("Bearer rotated-key") ? 200 : status.get();
                    } else {
                        plainCalls.incrementAndGet();
                    }
                } else {
                    handledBy.set(model);
                }
                byte[] result = RESPONSE.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(code, result.length);
                exchange.getResponseBody().write(result);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        });
        upstream.start();
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        try (var writerDb = new HikariDataSource(pool);
                var readerDb = new HikariDataSource(pool);
                var client = new ApacheLlmTransport(4, Duration.ofSeconds(2));
                var adapter = new OpenAiChatAdapter(client, Duration.ofSeconds(5), LIMIT, LIMIT);
                var checks = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(writerDb, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(writerDb);
            identity.ensureBuiltInRoles();
            var owner = identity.createUser("probe-owner", null, null, "hash", false, List.of());
            String team =
                    identity.createTeam("probe-team", "", owner.id(), List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var writer = new JdbcLlmRegistry(writerDb, cipher);
            var reader = new JdbcLlmRegistry(readerDb, cipher);
            String url = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            var provider = provider(writer, team, "primary", url);
            var fallback = provider(writer, team, "fallback", url);
            var chat = model(writer, team, provider, "chat", "primary-native");
            var ignored = model(writer, team, provider, "ignored", "ignored-native");
            var custom = model(writer, team, provider, "custom", "custom-native");
            model(writer, team, provider, "plain", "plain-native");
            var config = LlmHealthPolicy.parse(
                    JSON.readTree(
                            """
                    {"failure_threshold":2,"background_check":{"interval_seconds":60,"timeout_seconds":4}}
                    """),
                    null);
            writePolicy(writer, chat, List.of(new LlmRegistry.Target(fallback.id(), "fallback-native")), config);
            var shortProbe = LlmHealthPolicy.parse(
                    JSON.readTree(
                            """
                    {"background_check":{"timeout_seconds":1}}
                    """),
                    config);
            writePolicy(writer, ignored, List.of(), shortProbe);
            var customPolicy = LlmHealthPolicy.parse(
                    JSON.readTree(
                            """
                {"background_check":{"prompt":"Respond with OK","max_tokens":2,"ignore_statuses":[503],"stale_after_seconds":77}}
                """),
                    shortProbe);
            writePolicy(writer, custom, List.of(), customPolicy);
            assertThat(reader.fallbacks(team, custom.id()).healthPolicy()).isEqualTo(customPolicy);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 600, null);
            writer.issue(token, Set.of(chat.id(), custom.id()));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    JWT,
                    new JdbcApiTokenStore(readerDb),
                    new JdbcIdentityStore(readerDb),
                    new SessionTokenService(new JdbcSessionTokenStore(readerDb)));
            var router = new Router();
            new OpenAiApi(new LlmCallerAccess(auth, reader, TARGETS), adapter, LIMIT).register(router);

            try (var a = new LlmBackgroundHealth(writer, writer.healthStore(), adapter, TARGETS);
                    var b = new LlmBackgroundHealth(reader, reader.healthStore(), adapter, TARGETS);
                    var gateway = new NettyHttp1TestServer(router)) {
                var first = checks.submit(a::tick);
                assertThat(firstProbe.await(5, TimeUnit.SECONDS)).isTrue();
                b.tick();
                assertThat(probes.get()).isOne();
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                var health = reader.targetHealth(team, "chat", 1);
                assertThat(health.getFirst().phase()).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
                assertThat(health.getFirst().background().statusCode()).isEqualTo(503);
                assertThat(health.getLast().phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
                assertThat(reader.targetHealth(team, "ignored", 1)
                                .getFirst()
                                .background()
                                .statusCode())
                        .isEqualTo(429);
                assertThat(reader.targetHealth(team, "ignored", 1).getFirst().phase())
                        .isEqualTo(LlmHealthStore.Phase.HEALTHY);
                assertThat(plainCalls.get()).isZero();
                assertThat(customInput.get().at("/messages/0/content").asText()).isEqualTo("Respond with OK");
                assertThat(customInput.get().path("max_tokens").intValue()).isEqualTo(2);
                assertThat(customInput.get().path("messages").size()).isOne();
                var observed = reader.targetHealth(team, "custom", 1).getFirst();
                assertThat(observed.phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
                assertThat(observed.background().statusCode()).isEqualTo(503);
                customStatus.set(429);
                makeDue(writerDb, custom.id(), false);
                b.tick();
                assertThat(reader.targetHealth(team, "custom", 1).getFirst().phase())
                        .isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
                var lastProbe = customInput.get();
                var body = CHAT.replace("\"chat\"", "\"custom\"");
                var blocked = gateway.post("/v1/chat/completions", JWT.issueApiToken(token), body);
                assertThat(blocked.statusCode()).isEqualTo(503);
                assertThat(blocked.headers().firstValueAsLong("retry-after").orElseThrow())
                        .isBetween(50L, 60L);
                assertThat(blocked.headers().firstValue("cache-control")).contains("no-store");
                assertThat(blocked.body()).contains("upstream_unavailable").doesNotContain("custom-native");
                assertThat(customInput.get()).isSameAs(lastProbe);
                makeDue(writerDb, custom.id(), false);
                var due = gateway.post("/v1/chat/completions", JWT.issueApiToken(token), body);
                assertThat(due.statusCode()).isEqualTo(503);
                assertThat(due.headers().firstValue("retry-after")).isEmpty();
                assertThat(customInput.get()).isSameAs(lastProbe);
                try (var c = readerDb.getConnection();
                        var sql = c.prepareStatement(
                                "SELECT unhealthy_until - checked_at FROM clever_llm_background_health WHERE model_id=?")) {
                    sql.setString(1, custom.id());
                    try (var row = sql.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getLong(1)).isEqualTo(77_000);
                    }
                }
                // Both probes time out. Only the legacy ignored status list contains 408.
                makeDue(writerDb, custom.id(), true);
                makeDue(writerDb, ignored.id(), false);
                stall.set(new CountDownLatch(1));
                try {
                    a.tick();
                } finally {
                    stall.getAndSet(null).countDown();
                }
                var timedOut = reader.targetHealth(team, "custom", 1).getFirst();
                assertThat(timedOut.background().statusCode()).isEqualTo(408);
                assertThat(timedOut.phase()).isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
                var neutral = reader.targetHealth(team, "ignored", 1).getFirst();
                assertThat(neutral.background().statusCode()).isEqualTo(408);
                assertThat(neutral.phase()).isEqualTo(LlmHealthStore.Phase.HEALTHY);
                assertThat(gateway.post("/v1/chat/completions", JWT.issueApiToken(token), CHAT)
                                .statusCode())
                        .isEqualTo(200);
                assertThat(handledBy.get()).isEqualTo("fallback-native");

                makeDue(writerDb, chat.id(), true);
                assertThat(reader.targetHealth(team, "chat", 1).getFirst().phase())
                        .isEqualTo(LlmHealthStore.Phase.HEALTHY);
                a.tick();
                assertThat(reader.targetHealth(team, "chat", 1).getFirst().phase())
                        .isEqualTo(LlmHealthStore.Phase.UNHEALTHY);
                makeDue(writerDb, chat.id(), false);
                status.set(200);
                a.tick();
                assertThat(reader.targetHealth(team, "chat", 1).getFirst().phase())
                        .isEqualTo(LlmHealthStore.Phase.HEALTHY);
                assertThat(gateway.post("/v1/chat/completions", JWT.issueApiToken(token), CHAT)
                                .statusCode())
                        .isEqualTo(200);
                assertThat(handledBy.get()).isEqualTo("primary-native");

                makeDue(writerDb, chat.id(), false);
                status.set(503);
                rotatedProbe.set(new CountDownLatch(1));
                releaseRotated.set(new CountDownLatch(1));
                var pending = checks.submit(a::tick);
                assertThat(rotatedProbe.get().await(5, TimeUnit.SECONDS)).isTrue();
                writer.updateProvider(provider, true, "rotated-key");
                releaseRotated.get().countDown();
                pending.get(5, TimeUnit.SECONDS);
                assertThat(reader.targetHealth(team, "chat", 1).getFirst().background())
                        .isNull();
                b.tick();
                assertThat(reader.targetHealth(team, "chat", 1)
                                .getFirst()
                                .background()
                                .statusCode())
                        .isEqualTo(200);
            } finally {
                release.countDown();
                if (releaseRotated.get() != null) releaseRotated.get().countDown();
            }
        } finally {
            upstream.stop(0);
            ((java.util.concurrent.ExecutorService) upstream.getExecutor()).close();
        }
    }

    private static void writePolicy(
            JdbcLlmRegistry registry, LlmRegistry.Model model, List<LlmRegistry.Target> targets, LlmHealthPolicy policy)
            throws Exception {
        registry.replaceFallbacks(
                model.teamId(),
                model.id(),
                new LlmRegistry.Fallbacks(
                        0, targets, LlmRegistry.RoutingStrategy.FAILOVER, 1, LlmRetryPolicy.DEFAULT, policy));
    }

    private static LlmRegistry.Provider provider(JdbcLlmRegistry registry, String team, String name, String url)
            throws Exception {
        var p = new LlmRegistry.Provider(id(), team, name, url, "openai", true, true, 0);
        registry.createProvider(p, "original-key");
        return p;
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry, String team, LlmRegistry.Provider provider, String alias, String nativeName)
            throws Exception {
        var m = new LlmRegistry.Model(id(), team, alias, provider.id(), nativeName, true, 0);
        registry.createModel(m);
        return m;
    }

    private static void makeDue(HikariDataSource db, String model, boolean expireHealth) throws Exception {
        try (var c = db.getConnection();
                var update = c.prepareStatement("UPDATE clever_llm_background_health SET due_at=0"
                        + (expireHealth ? ",unhealthy_until=0" : "") + " WHERE model_id=?")) {
            update.setString(1, model);
            assertThat(update.executeUpdate()).isOne();
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
