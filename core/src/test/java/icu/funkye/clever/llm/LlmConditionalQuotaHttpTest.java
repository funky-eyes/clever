package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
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
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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

import static org.assertj.core.api.Assertions.assertThat;

class LlmConditionalQuotaHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_BYTES = 64 * 1024;
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("test-only-conditional-quota-signing-key"));
    private static final SecretCipher CIPHER =
            SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
    private static final String CHAT = "/v1/chat/completions";
    private static final String PROMPT =
            """
            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
            """;
    private static final byte[] COMPLETION =
            """
            {"id":"upstream-id","object":"chat.completion","created":1,"model":"native",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
            """
                    .getBytes(StandardCharsets.UTF_8);

    @Test
    @Timeout(30)
    void enforcesPolicyAcrossRealGatewaysWithTargetFallbackAndVersionedChanges() throws Exception {
        var primaryHits = new AtomicInteger();
        var backupHits = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/primary" + CHAT, exchange -> complete(exchange, primaryHits));
        upstream.createContext("/backup" + CHAT, exchange -> complete(exchange, backupHits));
        upstream.start();
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        cfg.setMaximumPoolSize(3);
        try (var db = new HikariDataSource(cfg);
                var replica = new HikariDataSource(cfg);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var http = HttpClient.newHttpClient();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var outsider = identities.createUser("outside", null, null, "hash", false, List.of());
            var team = identities.createTeam("owner", "", owner.id(), List.of()).id();
            identities.createTeam("other", "", outsider.id(), List.of());
            long now = Instant.now().getEpochSecond();
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            String admin = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
            String foreign = sessions.issue(JWT, outsider.id(), null, outsider.version(), now, now + 3600)
                    .token();
            var registry = new JdbcLlmRegistry(db, CIPHER);
            var endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var primary = provider(registry, team, "primary", endpoint);
            var backup = provider(registry, team, "backup", endpoint);
            var model = new LlmRegistry.Model(id(), team, "chat", primary.id(), "native", true, 0);
            registry.createModel(model);
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target(backup.id(), "native"))));
            var credential = new ApiTokenRecord(
                    id(), owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(credential, Set.of(model.id()));
            String apiKey = JWT.issueApiToken(credential);
            String policies = "/teams/" + team + "/llm/quota-policies";
            String global = "/llm/quota-policies";
            var usage = new JdbcLlmUsageStore(db);
            var secondUsage = new JdbcLlmUsageStore(replica);
            try (var a = adapter(transport, usage);
                    var b = adapter(transport, secondUsage);
                    var first = gateway(db, usage, a);
                    var second = gateway(replica, secondUsage, b)) {
                assertThat(first.get(policies, null).statusCode()).isEqualTo(401);
                assertThat(first.get(policies, foreign).statusCode()).isEqualTo(403);
                assertThat(first.get(global, admin).statusCode()).isEqualTo(403);
                var fresh = first.get(policies, admin);
                assertThat(json(fresh, 200).path("items")).isEmpty();
                URI base = fresh.uri();
                String policy =
                        """
                        {"name":"primary cap","match":{"provider_id":"%s"},"window":"day","max_requests":1}
                        """
                                .formatted(primary.id());
                assertThat(first.post(policies, foreign, policy).statusCode()).isEqualTo(403);
                assertThat(first.post(policies, admin, policy.replace("\"day\"", "\"sliding\""))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(send(http, base.resolve(policies), "POST", admin, "text/plain", policy)
                                .statusCode())
                        .isEqualTo(415);
                assertThat(json(second.get(policies, admin), 200).path("items")).isEmpty();
                var created = json(first.post(policies, admin, policy), 201);
                assertThat(created.path("version").asLong()).isZero();
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(1);

                var shared = JSON.createObjectNode()
                        .put("name", "team cap")
                        .put("window", "day")
                        .put("max_requests", 1);
                var saved = json(second.post(policies, admin, shared.toString()), 201);
                URI item = base.resolve(policies + "/" + saved.path("id").asText());
                var go = new CountDownLatch(1);
                var requestA = workers.submit(() -> {
                    go.await();
                    return first.post(CHAT, apiKey, PROMPT);
                });
                var requestB = workers.submit(() -> {
                    go.await();
                    return second.post(CHAT, apiKey, PROMPT);
                });
                go.countDown();
                var replyA = requestA.get(10, TimeUnit.SECONDS);
                var replyB = requestB.get(10, TimeUnit.SECONDS);
                assertThat(List.of(replyA.statusCode(), replyB.statusCode())).containsExactlyInAnyOrder(200, 429);
                var refused = replyA.statusCode() == 429 ? replyA : replyB;
                assertThat(json(refused, 429).path("error").path("code").asText())
                        .isEqualTo("quota_exceeded");
                assertThat(Long.parseLong(
                                refused.headers().firstValue("retry-after").orElseThrow()))
                        .isPositive();
                assertThat(refused.headers().firstValue("x-ratelimit-scope")).isEmpty();
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(2);
                assertThat(usage.aggregate(team, credential.jti(), model.id()).attempts())
                        .isEqualTo(3);

                shared.put("version", 0).put("max_requests", 2);
                assertThat(json(send(http, item, "PUT", admin, "application/json", shared.toString()), 200)
                                .path("version")
                                .asLong())
                        .isEqualTo(1);
                assertThat(send(http, item, "PUT", admin, "application/json", shared.toString())
                                .statusCode())
                        .isEqualTo(409);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(429);
                assertThat(backupHits).hasValue(3);
                assertThat(send(http, URI.create(item + "?version=1"), "DELETE", admin, null, null)
                                .statusCode())
                        .isEqualTo(204);
                assertThat(second.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(primaryHits).hasValue(1);
                assertThat(backupHits).hasValue(4);

                // Two tokens for one verified member share a per-model, per-region limit.
                var firstPolicy = URI.create(policies + "/" + created.path("id").asText() + "?version=0");
                assertThat(send(http, base.resolve(firstPolicy), "DELETE", admin, null, null)
                                .statusCode())
                        .isEqualTo(204);
                var dimensions =
                        """
                        {"name":"regional","window":"day","max_requests":1,"group_by":["tag:region","member","model"]}
                        """;
                assertThat(first.post(policies, admin, dimensions.replace("tag:region", "member"))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(first.post(policies, admin, dimensions.replace("tag:region", "header:region"))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(json(second.get(policies, admin), 200).path("items")).isEmpty();
                var regional = json(first.post(policies, admin, dimensions), 201);
                assertThat(regional.path("group_by").toString()).isEqualTo("[\"member\",\"model\",\"tag:region\"]");
                String alternate = caller(registry, new JdbcLlmQuotaStore(db), owner.id(), model, null);
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(second.post(CHAT, alternate, PROMPT).statusCode()).isEqualTo(200);
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(429);
                assertThat(primaryHits).hasValue(2);
                assertThat(backupHits).hasValue(5);

                var regionalItem =
                        base.resolve(policies + "/" + regional.path("id").asText() + "?version=0");
                assertThat(send(http, regionalItem, "DELETE", admin, null, null).statusCode())
                        .isEqualTo(204);
                var memberLimit =
                        """
                        {"name":"one owner","window":"day","max_requests":1,"match":{"member_id":"%s"}}
                        """;
                assertThat(first.post(policies, admin, memberLimit.formatted(outsider.id()))
                                .statusCode())
                        .isEqualTo(404);
                assertThat(json(second.get(policies, admin), 200).path("items")).isEmpty();
                json(first.post(policies, admin, memberLimit.formatted(owner.id())), 201);
                assertThat(json(second.get(policies, admin), 200)
                                .path("items")
                                .get(0)
                                .path("match")
                                .path("member_id")
                                .textValue())
                        .isEqualTo(owner.id());
                var peer = identities.createUser("peer", null, null, "hash", false, List.of());
                identities.addTeamMembers(team, List.of(new MemberSeed(peer.id(), "developer")));
                String peerToken = caller(registry, new JdbcLlmQuotaStore(db), peer.id(), model, null);
                assertThat(first.post(CHAT, apiKey, PROMPT).statusCode()).isEqualTo(200);
                assertThat(second.post(CHAT, alternate, PROMPT).statusCode()).isEqualTo(429);
                assertThat(second.post(CHAT, peerToken, PROMPT).statusCode()).isEqualTo(200);
                assertThat(first.post(CHAT, peerToken, PROMPT).statusCode()).isEqualTo(200);
                assertThat(primaryHits).hasValue(5);
                assertThat(backupHits).hasValue(5);
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void quotaHeadersDescribeTheCommittedCallerWindowAndTheActualRefusal() throws Exception {
        var hits = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            upstream.setExecutor(workers);
            upstream.createContext("/primary" + CHAT, exchange -> {
                try (exchange) {
                    hits.incrementAndGet();
                    var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    String text = body.path("messages").path(0).path("content").textValue();
                    if ("hold".equals(text)) {
                        entered.countDown();
                        if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("fixture timed out");
                    }
                    exchange.getResponseHeaders().set("X-RateLimit-Scope", "provider-private");
                    exchange.getResponseHeaders().set("X-RateLimit-Limit-Requests", "999");
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    int status = "throttle".equals(text) ? 429 : 200;
                    exchange.sendResponseHeaders(status, COMPLETION.length);
                    exchange.getResponseBody().write(COMPLETION);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            });
            upstream.start();
            var cfg = new HikariConfig();
            cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            cfg.setUsername("sa");
            try (var db = new HikariDataSource(cfg);
                    var replica = new HikariDataSource(cfg);
                    var transport = new ApacheLlmTransport(4, TIMEOUT)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("quota-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("quota-team", "", owner.id(), List.of())
                        .id();
                var registry = new JdbcLlmRegistry(db, CIPHER);
                var quotas = new JdbcLlmQuotaStore(db);
                var target = provider(
                        registry,
                        team,
                        "primary",
                        "http://127.0.0.1:" + upstream.getAddress().getPort());
                var model = new LlmRegistry.Model(id(), team, "chat", target.id(), "native", true, 0);
                registry.createModel(model);
                quotas.replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(20L, null, null, null));
                String rpm =
                        caller(registry, quotas, owner.id(), model, new LlmQuotaStore.Limits(2L, null, null, null));
                String tpm =
                        caller(registry, quotas, owner.id(), model, new LlmQuotaStore.Limits(null, null, 1L, null));
                String concurrency =
                        caller(registry, quotas, owner.id(), model, new LlmQuotaStore.Limits(null, 1L, null, null));
                String uncapped = caller(registry, quotas, owner.id(), model, null);
                var usage = new JdbcLlmUsageStore(db);
                var otherUsage = new JdbcLlmUsageStore(replica);
                try (var queue = new DataPlaneAuditService(
                                new AuditTrailService(new JdbcAuditTrailStore(db), identities),
                                new DataPlaneAuditSettings(false));
                        var primary = adapter(transport, usage);
                        var secondary = adapter(transport, otherUsage);
                        var a = gateway(db, usage, primary, new SecurityAuditService(queue, true, false));
                        var b = gateway(replica, otherUsage, secondary, new SecurityAuditService(queue, true, false))) {
                    // Keep the fixed UTC window from changing during these short loopback bursts.
                    long remaining = 60_000 - System.currentTimeMillis() % 60_000;
                    if (remaining < 5_000) Thread.sleep(remaining + 30);
                    var left = workers.submit(() -> a.post(CHAT, rpm, PROMPT));
                    var right = workers.submit(() -> b.post(CHAT, rpm, PROMPT));
                    var first = left.get(8, TimeUnit.SECONDS);
                    var second = right.get(8, TimeUnit.SECONDS);
                    for (var accepted : List.of(first, second)) {
                        assertThat(accepted.statusCode()).isEqualTo(200);
                        assertThat(accepted.headers().firstValue("x-ratelimit-limit-requests"))
                                .contains("2");
                        assertThat(accepted.headers().firstValue("x-ratelimit-limit"))
                                .isEmpty();
                        assertThat(accepted.headers().firstValue("x-ratelimit-scope"))
                                .isEmpty();
                        assertThat(Long.parseLong(header(accepted, "x-ratelimit-reset-requests")))
                                .isBetween(1L, 60L);
                        assertThat(accepted.headers().firstValue("cache-control"))
                                .contains("no-store");
                    }
                    assertThat(List.of(
                                    header(first, "x-ratelimit-remaining-requests"),
                                    header(second, "x-ratelimit-remaining-requests")))
                            .containsExactlyInAnyOrder("1", "0");
                    expectRefusal(a.post(CHAT, rpm, PROMPT), "rpm", 2, 60);
                    assertThat(hits.get()).isEqualTo(2);

                    assertThat(a.post(CHAT, tpm, PROMPT).statusCode()).isEqualTo(200);
                    expectRefusal(b.post(CHAT, tpm, PROMPT), "tpm", 1, 60);
                    assertThat(hits.get()).isEqualTo(3);

                    var held = workers.submit(() -> a.post(CHAT, concurrency, PROMPT.replace("hello", "hold")));
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(expectRefusal(b.post(CHAT, concurrency, PROMPT), "concurrency", 1, 60))
                            .isEqualTo(60);
                    assertThat(hits.get()).isEqualTo(4);
                    release.countDown();
                    assertThat(held.get(8, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
                    assertThat(b.post(CHAT, concurrency, PROMPT).statusCode()).isEqualTo(200);

                    var sharedOnly = a.post(CHAT, uncapped, PROMPT);
                    assertThat(sharedOnly.statusCode()).isEqualTo(200);
                    assertThat(sharedOnly.headers().firstValue("x-ratelimit-limit-requests"))
                            .isEmpty();
                    var providerRefusal = b.post(CHAT, uncapped, PROMPT.replace("hello", "throttle"));
                    assertThat(providerRefusal.statusCode()).isEqualTo(429);
                    assertThat(providerRefusal.headers().firstValue("x-ratelimit-scope"))
                            .isEmpty();
                    assertThat(providerRefusal.headers().firstValue("x-ratelimit-limit"))
                            .isEmpty();

                    registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(0, null, 60));
                    String cachedCaller = caller(
                            registry, quotas, owner.id(), model, new LlmQuotaStore.Limits(10L, null, null, null));
                    var cold = a.post(CHAT, cachedCaller, PROMPT);
                    assertThat(cold.statusCode()).isEqualTo(200);
                    assertThat(header(cold, "x-ratelimit-remaining-requests")).isEqualTo("9");
                    var replay = a.post(CHAT, cachedCaller, PROMPT);
                    assertThat(replay.statusCode()).isEqualTo(200);
                    assertThat(header(replay, "x-clever-cache")).isEqualTo("hit");
                    assertThat(replay.headers().firstValue("x-ratelimit-remaining-requests"))
                            .isEmpty();
                    assertThat(a.post(CHAT, "invalid-test-bearer", PROMPT).statusCode())
                            .isEqualTo(401);
                    assertThat(a.post(CHAT, uncapped, PROMPT.replace("chat", "unavailable-model"))
                                    .statusCode())
                            .isEqualTo(403);
                } finally {
                    release.countDown();
                }
                var events = new JdbcAuditTrailStore(db)
                        .search(new AuditQuery(null, null, "security_event", null, null, null, null, 20, 0));
                assertThat(events)
                        .extracting(event -> JSON.readTree(event.contextJson())
                                .path("reason")
                                .asText())
                        .containsExactlyInAnyOrder(
                                "quota_exceeded",
                                "quota_exceeded",
                                "quota_exceeded",
                                "credential_rejected",
                                "access_denied");
                assertThat(events.toString()).doesNotContain(uncapped, "invalid-test-bearer", "unavailable-model");
            } finally {
                upstream.stop(0);
            }
        }
    }

    @Test
    @Timeout(30)
    void concurrentGatewaySkipsHeldProviderBetweenTwoRealAttempts() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var primaryHits = new AtomicInteger();
        var busyHits = new AtomicInteger();
        var lastHits = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/busy" + CHAT, exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                busyHits.incrementAndGet();
                exchange.sendResponseHeaders(429, -1);
            }
        });
        upstream.createContext("/primary" + CHAT, exchange -> {
            entered.countDown();
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IOException("Hold was never released");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            complete(exchange, primaryHits);
        });
        upstream.createContext("/last" + CHAT, exchange -> complete(exchange, lastHits));
        upstream.setExecutor(Thread::startVirtualThread);
        upstream.start();
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg);
                var replica = new HikariDataSource(cfg);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = new JdbcLlmRegistry(db, CIPHER);
            var endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var primary = provider(registry, team, "primary", endpoint);
            var busy = provider(registry, team, "busy", endpoint);
            var last = provider(registry, team, "last", endpoint);
            var held = new LlmRegistry.Model(id(), team, "held", primary.id(), "native", true, 0);
            var chat = new LlmRegistry.Model(id(), team, "chat", busy.id(), "native", true, 0);
            registry.createModel(held);
            registry.createModel(chat);
            registry.replaceFallbacks(
                    team,
                    chat.id(),
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(
                                    new LlmRegistry.Target(primary.id(), "native"),
                                    new LlmRegistry.Target(last.id(), "native")),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            new LlmRetryPolicy(1, 0, 0, Set.of(429), 0)));
            var quotas = new JdbcLlmQuotaStore(db);
            var token = caller(registry, quotas, owner.id(), held, null);
            var other = caller(registry, quotas, owner.id(), chat, new LlmQuotaStore.Limits(null, 1L, null, null));
            var usage = new JdbcLlmUsageStore(db);
            var peer = new JdbcLlmUsageStore(replica);
            var usd = LlmSpendStore.Currency.USD;
            usage.spend()
                    .replacePricing(
                            primary.id(),
                            "native",
                            0,
                            new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var scope = LlmSpendStore.Scope.PROVIDER;
            usage.spend()
                    .replaceScopedBudget(
                            team,
                            scope,
                            primary.id(),
                            new LlmSpendStore.ScopedBudget(
                                    0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of()));
            try (var a = adapter(transport, usage);
                    var b = adapter(transport, peer);
                    var first = gateway(db, usage, a);
                    var second = gateway(replica, peer, b)) {
                var request = workers.submit(() -> first.post(CHAT, token, PROMPT.replace("chat", "held")));
                try {
                    assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                    var answer = second.post(CHAT, other, PROMPT);
                    json(answer, 200);
                    assertThat(peer.spend()
                                    .scopedBudget(team, scope, primary.id())
                                    .totals()
                                    .held())
                            .isEqualByComparingTo(BigDecimal.ONE);
                    assertThat(peer.diagnostics(team, header(answer, "x-clever-request-id")))
                            .extracting(LlmUsageStore.Attempt::providerId)
                            .containsExactly(busy.id(), last.id());
                } finally {
                    release.countDown();
                }
                json(request.get(5, TimeUnit.SECONDS), 200);
                assertThat(primaryHits).hasValue(1);
                assertThat(busyHits).hasValue(1);
                assertThat(lastHits).hasValue(1);
                assertThat(usage.aggregate(team, null, null).attempts()).isEqualTo(3);
                assertThat(peer.spend()
                                .scopedBudget(team, scope, primary.id())
                                .totals()
                                .held())
                        .isZero();
            }
        } finally {
            upstream.stop(0);
        }
    }

    @Test
    void delayedChatUsesTheLastRequestAndFurtherRetriesNeverReachUpstream() throws Exception {
        var hits = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/primary" + CHAT, exchange -> complete(exchange, hits));
        upstream.start();
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg);
                var transport = new ApacheLlmTransport(4, TIMEOUT);
                var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = new JdbcLlmRegistry(db, CIPHER);
            var target = provider(
                    registry,
                    team,
                    "primary",
                    "http://127.0.0.1:" + upstream.getAddress().getPort());
            var model = new LlmRegistry.Model(id(), team, "chat", target.id(), "native", true, 0);
            registry.createModel(model);
            var token = caller(registry, new JdbcLlmQuotaStore(db), owner.id(), model, null);
            var usage = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(
                            usage,
                            queue,
                            new LlmLocalAccounting(usage, queue, prices, event -> true, LlmBillingHealth.fromSystem()),
                            null,
                            event -> true,
                            8,
                            () -> 60000L);
                    var adapter = new OpenAiChatAdapter(
                            transport, TIMEOUT, MAX_BYTES, MAX_BYTES, new PlatformRuntimeMetrics(), reordered(store));
                    var server = gateway(db, usage, adapter)) {
                for (String remaining : List.of("1", "0")) {
                    var response = server.post(CHAT, token, PROMPT);
                    json(response, 200);
                    assertThat(header(response, "x-ratelimit-remaining-requests"))
                            .isEqualTo(remaining);
                }
                expectRefusal(server.post(CHAT, token, PROMPT), "rpm", 2, 60);
                expectRefusal(server.post(CHAT, token, PROMPT), "rpm", 2, 60);
                assertThat(hits.get()).isEqualTo(2);
            }
        } finally {
            upstream.stop(0);
        }
    }

    // Supply the snapshot and the pre-lock samples in arrival order. Admission and settlement use the real store.
    private static LlmUsageStore reordered(LlmAsyncUsageStore store) {
        return new LlmUsageStore() {
            private final AtomicInteger arrivals = new AtomicInteger();

            @Override
            public Admission beginRoutedAdmission(
                    Key key,
                    String caller,
                    LlmRegistry.Model model,
                    boolean streaming,
                    long started,
                    long lease,
                    boolean countOnly,
                    LlmRoutingSignal.Attempt route,
                    String account) {
                var limit = new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.CALLER, caller);
                var window = new JdbcLlmQuotaSnapshot.Window(
                        1, new LlmQuotaStore.Limits(2L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
                var snapshot = new JdbcLlmQuotaSnapshot(Map.of(limit, window), Map.of(), Map.of());
                long sample = arrivals.incrementAndGet() == 2 ? 59999 : 60000;
                return store.beginRoutedAdmission(
                        key, caller, model, streaming, sample, lease, countOnly, route.withQuotas(snapshot), account);
            }

            @Override
            public boolean begin(Key key, String caller, LlmRegistry.Model model, boolean streaming, long start) {
                throw new AssertionError("Expected routed admission");
            }

            @Override
            public boolean finish(
                    Key key,
                    PlatformRuntimeMetrics.LlmStreamOutcome outcome,
                    Counts counts,
                    long duration,
                    Long first) {
                return store.finish(key, outcome, counts, duration, first);
            }

            @Override
            public Aggregate aggregate(String team, String caller, String model, String provider) {
                throw new AssertionError("Unexpected aggregation");
            }
        };
    }

    private static String caller(
            JdbcLlmRegistry registry,
            JdbcLlmQuotaStore quotas,
            String owner,
            LlmRegistry.Model model,
            LlmQuotaStore.Limits limits)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var credential = new ApiTokenRecord(
                id(),
                owner,
                "quota-" + id(),
                Set.of("llm.invoke"),
                Set.of(model.teamId()),
                false,
                now,
                now + 3600,
                null);
        registry.issue(credential, Set.of(model.id()));
        if (limits != null) quotas.replace(model.teamId(), LlmQuotaStore.Scope.CALLER, credential.jti(), 0, limits);
        return JWT.issueApiToken(credential);
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }

    private static long expectRefusal(HttpResponse<String> response, String scope, long limit, long maxReset) {
        assertThat(json(response, 429).path("error").path("code").asText()).isEqualTo("quota_exceeded");
        assertThat(header(response, "x-ratelimit-scope")).isEqualTo(scope);
        assertThat(header(response, "x-ratelimit-limit")).isEqualTo(Long.toString(limit));
        assertThat(header(response, "x-ratelimit-remaining")).isEqualTo("0");
        assertThat(response.headers().firstValue("x-ratelimit-limit-requests")).isEmpty();
        String wait = header(response, "x-ratelimit-reset");
        assertThat(header(response, "retry-after")).isEqualTo(wait);
        long seconds = Long.parseLong(wait);
        assertThat(seconds).isBetween(1L, maxReset);
        return seconds;
    }

    private static LlmRegistry.Provider provider(JdbcLlmRegistry registry, String team, String name, String endpoint)
            throws Exception {
        var provider = new LlmRegistry.Provider(
                id(), team, name, endpoint + "/" + name + "/v1", "openai", true, true, 0, Map.of("region", name));
        registry.createProvider(provider, "provider-only-secret");
        return provider;
    }

    private static NettyHttp1TestServer gateway(DataSource db, JdbcLlmUsageStore usage, OpenAiChatAdapter adapter)
            throws Exception {
        return gateway(db, usage, adapter, SecurityAuditService.disabled());
    }

    private static NettyHttp1TestServer gateway(
            DataSource db, JdbcLlmUsageStore usage, OpenAiChatAdapter adapter, SecurityAuditService securityAudit)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                JWT,
                new JdbcApiTokenStore(db),
                identities,
                new SessionTokenService(new JdbcSessionTokenStore(db)));
        var router = new Router();
        var registry = new JdbcLlmRegistry(db, CIPHER);
        var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
        new LlmManagementApi(auth, registry, TARGETS, audit).register(router, usage, new JdbcLlmQuotaStore(db));
        new OpenAiApi(
                        new LlmCallerAccess(auth, registry, TARGETS),
                        adapter,
                        MAX_BYTES,
                        MAX_BYTES,
                        null,
                        TelemetryTracer.disabled(),
                        new LlmChatGuardrails(),
                        null,
                        null,
                        securityAudit)
                .register(router);
        return new NettyHttp1TestServer(router);
    }

    private static OpenAiChatAdapter adapter(ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        return new OpenAiChatAdapter(transport, TIMEOUT, MAX_BYTES, MAX_BYTES, new PlatformRuntimeMetrics(), usage);
    }

    private static JsonNode json(HttpResponse<String> reply, int status) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(status);
        return JSON.readTree(reply.body());
    }

    private static HttpResponse<String> send(
            HttpClient http, URI uri, String method, String token, String contentType, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("authorization", "Bearer " + token);
        if (contentType != null) request.header("content-type", contentType);
        return http.send(
                request.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void complete(HttpExchange exchange, AtomicInteger hits) throws IOException {
        try (exchange) {
            hits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, COMPLETION.length);
            exchange.getResponseBody().write(COMPLETION);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
