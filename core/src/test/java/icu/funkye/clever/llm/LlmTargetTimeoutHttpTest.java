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

import java.io.IOException;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmTargetTimeoutHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final int LIMIT = 65536;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);

    @Test
    @Timeout(20)
    void capsBodyFirstEventAndIdleWaitWithFailoverOnlyBeforeOutput() throws Exception {
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var primaryCalls = new AtomicInteger();
        var backupCalls = new AtomicInteger();
        var release = new CountDownLatch(1);
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(4, REQUEST_TIMEOUT)) {
            fixture.setExecutor(workers);
            fixture.createContext("/primary/v1/chat/completions", exchange -> {
                try (exchange) {
                    primaryCalls.incrementAndGet();
                    var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    var mode = body.at("/messages/0/content").textValue();
                    boolean stream = body.path("stream").asBoolean(false);
                    exchange.getResponseHeaders()
                            .set("Content-Type", stream ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    if (!stream) write(exchange, "{\"id\":");
                    else if ("first".equals(mode) || "hard".equals(mode)) write(exchange, ": waiting\n\n");
                    else write(exchange, frame("primary", false));
                    if ("broken".equals(mode)) return;
                    if ("periodic".equals(mode)) {
                        for (int i = 0; i < 4; i++) {
                            Thread.sleep(180);
                            write(exchange, ": waiting\n\n");
                        }
                        write(exchange, frame("primary", true) + "data: [DONE]\n\n");
                    } else release.await(6, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    // The fixture may still be holding a response the gateway already cancelled.
                    if (release.getCount() == 0) throw e;
                }
            });
            fixture.createContext("/backup/v1/chat/completions", exchange -> {
                try (exchange) {
                    backupCalls.incrementAndGet();
                    var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    boolean stream = body.path("stream").asBoolean(false);
                    exchange.getResponseHeaders()
                            .set("Content-Type", stream ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    write(
                            exchange,
                            stream
                                    ? frame("backup", false) + frame("backup", true) + "data: [DONE]\n\n"
                                    : """
                            {"id":"backup","object":"chat.completion","created":1,"model":"native",
                             "choices":[{"index":0,"message":{"role":"assistant","content":"backup"},"finish_reason":"stop"}],
                             "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                            """);
                }
            });
            fixture.start();
            try {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var user = identities.createUser("timer-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("timer-team", "", user.id(), List.of())
                        .id();
                var cipher =
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
                var registry = new JdbcLlmRegistry(db, cipher);
                String primary = provider(registry, team, fixture, "primary");
                String backup = provider(registry, team, fixture, "backup");
                var model = new LlmRegistry.Model(id(), team, "timer-alias", primary, "native", true, 0);
                registry.createModel(model);
                var fallback = List.of(new LlmRegistry.Target(backup, "native"));
                registry.replaceFallbacks(team, model.id(), policy(0, fallback, backup, 350, 525));
                var route = registry.resolve(team, model.name());
                assertThat(route.timeouts()).isEqualTo(new LlmTargetTimeouts(350, 525));
                var jwt = new LocalJwtService(Optional.of("only-a-test-target-timeout-signing-key"));
                long now = Instant.now().getEpochSecond();
                var caller = new ApiTokenRecord(
                        id(), user.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
                registry.issue(caller, Set.of(model.id()));
                String key = jwt.issueApiToken(caller);
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        jwt,
                        new JdbcApiTokenStore(db),
                        identities,
                        new SessionTokenService(new JdbcSessionTokenStore(db)));
                var usage = new JdbcLlmUsageStore(db);
                try (var adapter = new OpenAiChatAdapter(
                        transport, REQUEST_TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage)) {
                    var router = new Router();
                    new OpenAiApi(
                                    new LlmCallerAccess(
                                            auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false)),
                                    adapter,
                                    LIMIT)
                            .register(router);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        var buffered = gateway.post(CHAT, key, prompt("buffered", false));
                        assertThat(buffered.statusCode()).isEqualTo(200);
                        assertThat(buffered.body()).contains("\"content\":\"backup\"");
                        assertAttempts(usage, team, buffered, primary, backup);

                        var first = gateway.post(CHAT, key, prompt("first", true));
                        assertThat(first.statusCode()).isEqualTo(200);
                        assertThat(first.body())
                                .contains("\"content\":\"backup\"", "[DONE]")
                                .doesNotContain("primary");
                        assertAttempts(usage, team, first, primary, backup);

                        var idle = gateway.post(CHAT, key, prompt("idle", true));
                        assertThat(idle.statusCode()).isEqualTo(200);
                        assertThat(idle.body())
                                .contains("\"content\":\"primary\"", "upstream_timeout")
                                .doesNotContain("[DONE]");
                        assertThat(backupCalls).hasValue(2);

                        var periodic = gateway.post(CHAT, key, prompt("periodic", true));
                        assertThat(periodic.statusCode()).isEqualTo(200);
                        assertThat(periodic.body())
                                .contains("\"content\":\"primary\"", "[DONE]")
                                .doesNotContain("upstream_timeout");
                        assertThat(backupCalls).hasValue(2);

                        registry.replaceFallbacks(team, model.id(), policy(1, fallback, backup, 0, 6000));
                        var hard = gateway.post(CHAT, key, prompt("hard", true));
                        assertThat(hard.statusCode()).isEqualTo(504);
                        assertThat(backupCalls).hasValue(2);
                        assertThat(primaryCalls).hasValue(5);

                        registry.replaceFallbacks(
                                team,
                                model.id(),
                                policy(
                                        2,
                                        fallback,
                                        backup,
                                        350,
                                        525,
                                        LlmHealthPolicy.parse(
                                                JSON.readTree(
                                                        """
                                {"failure_threshold":1,"trigger_on_timeout":false}
                                """),
                                                null)));
                        var ignored = gateway.post(CHAT, key, prompt("buffered", false));
                        assertAttempts(usage, team, ignored, primary, backup);
                        var stalled = gateway.post(CHAT, key, prompt("idle", true));
                        assertThat(stalled.body()).contains("upstream_timeout").doesNotContain("[DONE]");
                        assertThat(gateway.post(CHAT, key, prompt("periodic", true))
                                        .body())
                                .contains("primary", "[DONE]");
                        assertThat(primaryCalls).hasValue(8);
                        assertThat(backupCalls).hasValue(3);
                        assertThat(registry.resolve(team, model.name()).health().phase())
                                .isEqualTo(LlmHealthStore.Phase.HEALTHY);
                        var broken = gateway.post(CHAT, key, prompt("broken", true));
                        assertThat(broken.statusCode()).isEqualTo(200);
                        assertThat(broken.body())
                                .contains("primary", "upstream_error")
                                .doesNotContain("[DONE]", "backup");
                        assertThat(primaryCalls).hasValue(9);
                        assertThat(backupCalls).hasValue(3);
                    }
                }
                // Adapter close drains the asynchronous stream health writes.
                assertThat(registry.resolve(team, model.name()).health().phase())
                        .isEqualTo(LlmHealthStore.Phase.COOLDOWN);
            } finally {
                release.countDown();
                fixture.stop(0);
            }
        }
    }

    private static LlmRegistry.Fallbacks policy(
            long version, List<LlmRegistry.Target> targets, String backup, int timeout, int streamTimeout) {
        return policy(version, targets, backup, timeout, streamTimeout, null);
    }

    private static LlmRegistry.Fallbacks policy(
            long version,
            List<LlmRegistry.Target> targets,
            String backup,
            int timeout,
            int streamTimeout,
            LlmHealthPolicy health) {
        return new LlmRegistry.Fallbacks(
                version,
                targets,
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                health,
                0,
                LlmRoutingTags.EMPTY,
                new LlmTargetTimeouts.Policy(
                        new LlmTargetTimeouts(timeout, streamTimeout),
                        Map.of(backup, new LlmTargetTimeouts(1800, 1800))));
    }

    private static void assertAttempts(
            JdbcLlmUsageStore usage, String team, HttpResponse<?> response, String primary, String backup)
            throws Exception {
        String requestId = response.headers().firstValue("x-clever-request-id").orElseThrow();
        var rows = usage.diagnostics(team, requestId);
        assertThat(rows).extracting(LlmUsageStore.Attempt::providerId).containsExactly(primary, backup);
        assertThat(rows.getFirst().outcome()).isEqualTo("TIMEOUT");
    }

    private static String provider(JdbcLlmRegistry registry, String team, HttpServer fixture, String name)
            throws Exception {
        var provider = new LlmRegistry.Provider(
                id(),
                team,
                name,
                "http://127.0.0.1:" + fixture.getAddress().getPort() + "/" + name + "/v1",
                "openai",
                true,
                true,
                0);
        registry.createProvider(provider, "test-" + name);
        return provider.id();
    }

    private static String prompt(String mode, boolean stream) {
        var body = JSON.createObjectNode().put("model", "timer-alias").put("stream", stream);
        body.putArray("messages").addObject().put("role", "user").put("content", mode);
        return body.toString();
    }

    private static String frame(String name, boolean finish) {
        return """
                data: {"id":"%s","object":"chat.completion.chunk","created":1,"model":"native","choices":[{"index":0,"delta":%s,"finish_reason":%s}]}

                """
                .formatted(
                        name,
                        finish ? "{}" : "{\"role\":\"assistant\",\"content\":\"" + name + "\"}",
                        finish ? "\"stop\"" : "null");
    }

    private static void write(HttpExchange exchange, String value) throws IOException {
        var body = exchange.getResponseBody();
        body.write(value.getBytes(StandardCharsets.UTF_8));
        body.flush();
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
