package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

/** Real HTTP comparison for request, alias, member and target admission. */
class LlmRequestQuotaHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST_ID = "x-clever-request-id";
    private static final String SAME_HEADER = "client-supplied-one";
    private static final String REPLY =
            """
            {"id":"ok","object":"chat.completion","created":1,"model":"native",
             "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
            """;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(40)
    void everyAdmittedAttemptCountsByDefaultAndRejectedPlansSpendNothing(boolean database) throws Exception {
        verify(h2(), database);
    }

    private static CleverConfig h2() throws Exception {
        return LlmSnapshotCallerTest.config("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    private interface Refresh {
        void run() throws Exception;
    }

    private record PolicyCase(String model, String first, String second) {}

    static void verify(CleverConfig config, boolean database) throws Exception {
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-quota-retry-and-attribution-signing-key"));
        var hits = new CopyOnWriteArrayList<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            var team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            String primary = id(), backup = id();
            for (String provider : List.of(primary, backup)) {
                String mount = "/" + provider;
                upstream.createContext(mount + CHAT, exchange -> {
                    try (exchange) {
                        hits.add(provider);
                        var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                        var input = request.at("/messages/0/content").asText();
                        if (!("Bearer synthetic-" + provider)
                                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        if ("hold".equals(input)) {
                            entered.countDown();
                            if (!release.await(8, TimeUnit.SECONDS))
                                throw new AssertionError("No concurrent admission");
                        }
                        int status = provider.equals(primary) ? 500 : "throttle".equals(input) ? 429 : 200;
                        var payload = (status == 200 ? REPLY : "{\"error\":{\"message\":\"unavailable\"}}")
                                .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.getResponseHeaders().set("X-RateLimit-Scope", "upstream-only");
                        exchange.getResponseHeaders().set("X-RateLimit-Limit-Requests", "999");
                        exchange.sendResponseHeaders(status, payload.length);
                        exchange.getResponseBody().write(payload);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(e);
                    }
                });
                var url = "http://127.0.0.1:" + upstream.getAddress().getPort() + mount + "/v1";
                registry.createProvider(
                        new LlmRegistry.Provider(provider, team, provider, url, "openai", true, true, 0),
                        "synthetic-" + provider);
            }
            upstream.start();
            var quotas = stores.require(LlmQuotaStore.class);
            var kv = stores.require(LlmCallerStore.class);
            var issuers = new TokenIssuer(team, owner.id(), kv, quotas, jwt);
            var pairs = List.of(
                    OneShot.install(upstream, registry, issuers, true),
                    OneShot.install(upstream, registry, issuers, false));
            String capped = alias(registry, team, "capped", backup, null);
            String free = alias(registry, team, "free", backup, null);
            String strict = alias(registry, team, "strict", primary, backup);
            quotas.replace(team, LlmQuotaStore.Scope.MODEL, capped, 0, rpm(1));
            String burner = issuers.issue(null, capped, free);
            String gate = issuers.issue(rpm(2), capped, free);
            String one = issuers.issue(rpm(1), free);
            String tpm = issuers.issue(new LlmQuotaStore.Limits(null, null, 1L, null), free);
            String held = issuers.issue(new LlmQuotaStore.Limits(null, 1L, null, null), free);
            String direct = issuers.issue(rpm(2), strict);
            var grouped = memberPolicy(registry, quotas, issuers, primary, backup, "grouped");
            String aliasId = alias(registry, team, "logical", primary, backup);
            var logical = new PolicyCase(aliasId, issuers.issue(null, aliasId), issuers.issue(null, aliasId));
            String limitedId = alias(registry, team, "limited", primary, backup);
            var limited = new PolicyCase(limitedId, issuers.issue(null, limitedId), issuers.issue(null, limitedId));
            for (String alias : List.of(strict, limitedId)) {
                quotas.createPolicy(
                        team,
                        LlmQuotaPolicy.fromJson(
                                """
                    {"name":"%s","group_by":"member","match":{"model_id":"%s"},
                     "limits":{"rpm":1,"request_accounting":"request"}}
                    """
                                        .formatted(alias, alias)));
            }
            quotas.createPolicy(
                    team,
                    LlmQuotaPolicy.fromJson(
                            """
                {"name":"primary","match":{"model_id":"%s","provider_id":"%s"},"limits":{"rpm":1}}
                """
                                    .formatted(limitedId, primary)));
            for (var pair : pairs)
                quotas.createPolicy(
                        team,
                        LlmQuotaPolicy.fromJson(
                                """
                    {"name":"%s","match":{"model_id":"%s"},"limits":{"rpm":1,"request_accounting":"request"}}
                    """
                                        .formatted(pair.name(), pair.model())));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new java.util.concurrent.atomic.AtomicReference<>(loader.load());
            var auth = new AuthService(
                    config,
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var metrics = PlatformRuntimeMetrics.disabled();
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            // Hold the same admission minute even if the real HTTP exchange crosses a wall-clock boundary.
            long now = System.currentTimeMillis();
            List<String> logicalRequests;
            List<String> requests;
            Map<String, Integer> turns = new LinkedHashMap<>();
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var usage = timedStore(database, durable, queue, prices, metrics, now);
                    var transport = new ApacheLlmTransport(8, TIMEOUT);
                    var adapter = new OpenAiChatAdapter(transport, TIMEOUT, 65536, 65536, metrics, usage)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        kv,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        usage);
                var router = new Router();
                new LlmManagementApi(
                                auth,
                                registry,
                                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                                new icu.funkye.clever.audit.AuditTrailService(
                                        stores.require(icu.funkye.clever.audit.AuditTrailStore.class), identities))
                        .register(router, durable, quotas);
                new OpenAiApi(access, adapter, 65536, cipher).register(router);
                try (var server = new NettyHttp1TestServer(router)) {
                    var probe = new Probe(server, hits, primary, backup);
                    for (var pair : pairs) pair.check(server);
                    probe.refusalKeepsCapacity(burner, gate);
                    probe.rawHeaders(one, tpm, held, burner, entered, release);
                    probe.directPrecedesFallback(direct);
                    requests = probe.retry(grouped, "grouped", 1);
                    probe.targetStillCounts(limited);
                    long current = Instant.now().getEpochSecond();
                    String admin = new SessionTokenService(stores.require(SessionTokenStore.class))
                            .issue(jwt, owner.id(), null, owner.version(), current, current + 3600)
                            .token();
                    logicalRequests = probe.requestAccounting(admin, team, logical, () -> snapshot.set(loader.load()));
                    for (var scenario : Turn.values()) {
                        String alias = id();
                        scenario.verify(
                                alias,
                                server,
                                registry,
                                issuers,
                                admin,
                                durable.spend(),
                                () -> snapshot.set(loader.load()));
                        turns.put(alias, scenario.rounds);
                    }
                }
            }
            for (var pair : pairs) pair.verify(durable, team);
            assertThat(durable.aggregate(team, null, strict).attempts()).isEqualTo(2);
            reconcile(durable, team, grouped, requests, primary, backup);
            assertThat(durable.aggregate(team, null, limitedId).attempts()).isEqualTo(2);
            reconcile(durable, team, logical, logicalRequests, primary, backup);
            for (var turn : turns.entrySet()) {
                var summary = durable.aggregate(team, null, turn.getKey());
                assertThat(summary.requests()).isOne();
                assertThat(summary.attempts()).isEqualTo(turn.getValue().longValue());
                assertThat(summary.pending()).isZero();
                assertThat(summary.total()).isEqualByComparingTo(turn.getValue() == 2 ? "64" : "20");
                assertThat(durable.spend().totals(team, null, turn.getKey(), null))
                        .singleElement()
                        .satisfies(value -> {
                            assertThat(value.estimated())
                                    .isEqualByComparingTo(turn.getValue() == 2 ? "0.000064" : "0.000020");
                            assertThat(value.held()).isZero();
                            assertThat(value.uncertain()).isZero();
                        });
            }
        } finally {
            release.countDown();
            upstream.stop(0);
        }
    }

    /** One daily request for the three direct Headroom cases, with independent hard-limit controls. */
    private enum Turn {
        ALIAS(2),
        TAG(2),
        SHARED(2),
        RETRY_ONLY(1),
        DIRECT(1),
        TARGET(1),
        TOKENS(1);

        final int rounds;

        Turn(int rounds) {
            this.rounds = rounds;
        }

        void verify(
                String alias,
                NettyHttp1TestServer server,
                LlmRegistry registry,
                TokenIssuer issuer,
                String admin,
                LlmSpendStore spend,
                Refresh refresh)
                throws Exception {
            try (var remote = new LlmHeadroomContinuationHttpTest.MeteredChat(alias, false)) {
                String team = issuer.team();
                remote.register(registry, team);
                spend.replacePricing(
                        alias,
                        "actual-model",
                        0,
                        new LlmSpendStore.Price(
                                LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
                if (this == TAG)
                    spend.replaceBudgetTags(
                            new LlmBudgetTags.Key(team, "model/" + alias),
                            new LlmBudgetTags.Assignment(0, Map.of("tier", "gold")));
                String first = issuer.issue(this == DIRECT ? rpm(1) : null, alias);
                if (this == TARGET) issuer.quotas().replace(team, LlmQuotaStore.Scope.TARGET, alias, 0, rpm(1));
                String next = this == SHARED ? issuer.issue(null, alias) : first;
                String path = "/teams/" + team + "/llm/quota-policies";
                String account = this == RETRY_ONLY ? "request" : "ccr_turn";
                String policy =
                        """
                        {"name":"%s","match":{"model_id":"%s"},"group_by":"%s",
                         "conditions":[{"dimension":"%s","operator":"==","value":"%s"}],
                         "limits":{"rpd":1,"request_accounting":"%s","tpd":%d,"concurrency":1}}
                        """
                                .formatted(
                                        alias,
                                        alias,
                                        this == SHARED ? "model" : "api_key",
                                        this == TAG ? "model_tag:tier" : this == SHARED ? "model" : "model_name",
                                        this == TAG ? "gold" : alias,
                                        account,
                                        this == TOKENS ? 20 : 256);
                var created = server.post(path, admin, policy);
                assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
                var saved = JSON.readTree(created.body());
                assertThat(saved.at("/limits/request_accounting").textValue()).isEqualTo(account);
                assertThat(JSON.readTree(
                                server.get(path + "/" + saved.path("id").textValue(), admin)
                                        .body()))
                        .isEqualTo(saved);
                refresh.run();
                var result = server.post(CHAT, first, remote.question());
                assertThat(result.statusCode()).as("%s %s", this, result.body()).isEqualTo(rounds == 2 ? 200 : 429);
                if (rounds == 2) {
                    assertThat(JSON.readTree(result.body())
                                    .at("/usage/total_tokens")
                                    .asLong())
                            .isEqualTo(64);
                    remote.verifyCalls();
                } else assertThat(result.body()).contains("quota_exceeded");
                var refusal = server.post(CHAT, next, remote.question());
                assertThat(refusal.statusCode()).as(refusal.body()).isEqualTo(429);
                remote.verifyRounds(rounds);
            }
        }
    }

    private static LlmAsyncUsageStore timedStore(
            boolean database,
            JdbcLlmUsageStore durable,
            LlmUsageWriteQueue queue,
            LlmPriceSnapshot prices,
            PlatformRuntimeMetrics metrics,
            long now) {
        var local =
                database ? null : new LlmLocalAccounting(durable, queue, prices, null, LlmBillingHealth.fromSystem());
        return new LlmAsyncUsageStore(
                durable,
                queue,
                database ? new LlmDatabaseAccounting(durable, metrics, queue) : local,
                null,
                database ? queue.publisher(new LlmJdbcUsageEventConsumer(durable)) : local.publisher(),
                128,
                () -> now);
    }

    private static LlmQuotaStore.Limits rpm(long value) {
        return new LlmQuotaStore.Limits(value, null, null, null);
    }

    private record TokenIssuer(
            String team, String owner, LlmCallerStore callers, LlmQuotaStore quotas, LocalJwtService jwt) {
        String issue(LlmQuotaStore.Limits limits, String... models) throws Exception {
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner, id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            callers.issue(token, Set.of(models));
            if (limits != null) quotas.replace(team, LlmQuotaStore.Scope.CALLER, token.jti(), 0, limits);
            return jwt.issueApiToken(token);
        }
    }

    private static String alias(LlmRegistry registry, String team, String name, String provider, String backup)
            throws Exception {
        var model = new LlmRegistry.Model(id(), team, name, provider, "native", true, 0);
        registry.createModel(model);
        if (backup != null)
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(new LlmRegistry.Target(backup, "native")),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            new LlmRetryPolicy(1, 1, 0, Set.of(500), 0)));
        return model.id();
    }

    private static PolicyCase memberPolicy(
            LlmRegistry registry, LlmQuotaStore quotas, TokenIssuer issuer, String primary, String backup, String name)
            throws Exception {
        String model = alias(registry, issuer.team(), name, primary, backup);
        var rule = LlmQuotaPolicy.fromJson(
                """
            {"name":"%s","group_by":"member","match":{"model_id":"%s"},"limits":{"rpm":3}}
            """
                        .formatted(name, model));
        quotas.createPolicy(issuer.team(), rule);
        return new PolicyCase(model, issuer.issue(null, model), issuer.issue(null, model));
    }

    private static void reconcile(
            JdbcLlmUsageStore durable,
            String team,
            PolicyCase policy,
            List<String> requests,
            String primary,
            String backup)
            throws Exception {
        var summary = durable.aggregate(team, null, policy.model());
        assertThat(summary.requests()).isEqualTo(requests.size());
        assertThat(summary.attempts()).isEqualTo(3L * requests.size());
        assertThat(summary.succeeded()).isEqualTo(requests.size());
        assertThat(summary.pending()).isZero();
        for (String request : requests) {
            assertThat(durable.diagnostics(team, request))
                    .extracting(LlmUsageStore.Attempt::providerId)
                    .containsExactly(primary, primary, backup);
        }
    }

    /** A target-specific RPM of two must account for the initial failure and its same-target retry. */
    private record OneShot(
            String model,
            String name,
            String bearer,
            String path,
            java.util.concurrent.atomic.AtomicInteger calls,
            boolean count) {
        static OneShot install(HttpServer upstream, LlmRegistry registry, TokenIssuer issuer, boolean count)
                throws Exception {
            String provider = id(), model = id();
            String path = count ? "/v1/messages/count_tokens" : "/v1/embeddings";
            String name = count ? "counter" : "vector";
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            String mount = "/" + provider;
            upstream.createContext(mount + path, exchange -> {
                try (exchange) {
                    var sent = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    String auth = count ? "x-api-key" : "Authorization";
                    if (!"native".equals(sent.path("model").asText())
                            || !(count ? "synthetic-native" : "Bearer synthetic-native")
                                    .equals(exchange.getRequestHeaders().getFirst(auth))) {
                        exchange.sendResponseHeaders(401, -1);
                        return;
                    }
                    if (calls.incrementAndGet() == 1) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    String result = count
                            ? "{\"input_tokens\":2}"
                            : """
                        {"object":"list","model":"native","data":[{"object":"embedding","index":0,"embedding":[1,0]}],
                         "usage":{"prompt_tokens":2,"total_tokens":2}}
                        """;
                    var body = result.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            var url = "http://127.0.0.1:" + upstream.getAddress().getPort() + mount + "/v1";
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider, issuer.team(), provider, url, count ? "anthropic" : "openai", true, true, 0),
                    "synthetic-native");
            registry.createModel(new LlmRegistry.Model(
                    model,
                    issuer.team(),
                    name,
                    provider,
                    "native",
                    true,
                    0,
                    count ? LlmRegistry.Capability.CHAT : LlmRegistry.Capability.EMBEDDINGS));
            registry.replaceFallbacks(
                    issuer.team(),
                    model,
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            new LlmRetryPolicy(0, 1, 0, Set.of(500), 0)));
            issuer.quotas().replace(issuer.team(), LlmQuotaStore.Scope.TARGET, provider, 0, rpm(2));
            return new OneShot(model, name, issuer.issue(null, model), path, calls, count);
        }

        void check(NettyHttp1TestServer server) throws Exception {
            String body = (count
                            ? """
                {"model":"%s","messages":[{"role":"user","content":"hi"}]}
                """
                            : """
                {"model":"%s","input":"hi"}
                """)
                    .formatted(name);
            var completed = server.post(path, bearer, body);
            assertThat(completed.statusCode()).as(completed.body()).isEqualTo(200);
            assertThat(server.post(path, bearer, body).statusCode()).isEqualTo(429);
            assertThat(calls).hasValue(2);
        }

        void verify(JdbcLlmUsageStore store, String team) throws Exception {
            var summary = store.aggregate(team, null, model);
            assertThat(summary.attempts()).isEqualTo(2);
            assertThat(summary.succeeded()).isOne();
            assertThat(summary.pending()).isZero();
            if (count) assertThat(summary.total()).isNull();
            else assertThat(summary.total()).isEqualByComparingTo("2");
        }
    }

    private record Probe(NettyHttp1TestServer server, List<String> hits, String primary, String backup) {
        private HttpResponse<String> chat(String bearer, String model, String content) throws Exception {
            var response = server.post(
                    CHAT,
                    bearer,
                    """
                {"model":"%s","messages":[{"role":"user","content":"%s"}]}
                """
                            .formatted(model, content),
                    Map.of("X-Clever-Request-Id", List.of(SAME_HEADER)));
            assertThat(response.headers().allValues(REQUEST_ID)).singleElement().isNotEqualTo(SAME_HEADER);
            assertThat(response.body()).doesNotContain("synthetic-", "upstream-only");
            return response;
        }

        private List<String> requestAccounting(String admin, String team, PolicyCase policy, Refresh refresh)
                throws Exception {
            String path = "/teams/" + team + "/llm/quota-policies";
            String json =
                    """
                {"name":"interactive","group_by":"member","match":{"model_id":"%s"},
                "conditions":[{"dimension":"model_name","operator":"==","value":"logical"}],
                "limits":{"request_accounting":"request","rpm":3,"tpm":40,"concurrency":1}}
                """
                            .formatted(policy.model());
            assertThat(server.post(path, policy.first(), json).statusCode()).isEqualTo(403);
            for (String invalid : List.of(
                    json.replace("request\"", "once\""),
                    json.replace("model_name", "provider"),
                    json.replace("\"member\"", "\"tag:region\""),
                    json.replace("\"rpm\":3,", "")))
                assertThat(server.post(path, admin, invalid).statusCode()).isEqualTo(400);
            var created = server.post(path, admin, json);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            var rule = JSON.readTree(created.body());
            assertThat(rule.at("/limits/request_accounting").textValue()).isEqualTo("request");
            String item = path + "/" + rule.get("id").textValue();
            refresh.run();
            assertThat(JSON.readTree(server.get(item, admin).body())).isEqualTo(rule);
            var ids = retry(policy, "logical", 3);
            String updated = json.replace("\"rpm\":3", "\"rpm\":4").replace("\"name\":", "\"version\":0,\"name\":");
            assertThat(server.put(item, admin, updated).statusCode()).isEqualTo(200);
            assertThat(server.put(item, admin, updated).statusCode()).isEqualTo(409);
            refresh.run();
            ids.addAll(retry(policy, "logical", 1));
            assertThat(ids).doesNotHaveDuplicates();
            String legacy = updated.replace("\"version\":0", "\"version\":1").replace("\"request\"", "\"attempt\"");
            var restored = server.put(item, admin, legacy);
            assertThat(restored.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(restored.body()).path("limits").has("request_accounting"))
                    .isFalse();
            refresh.run();
            var denied = chat(policy.first(), "logical", "ok");
            assertThat(denied.statusCode()).isEqualTo(429);
            assertThat(hits).isEmpty();
            return ids;
        }

        private void targetStillCounts(PolicyCase policy) throws Exception {
            hits.clear();
            assertThat(chat(policy.first(), "limited", "ok").statusCode()).isEqualTo(200);
            assertThat(hits).containsExactly(primary, backup);
            assertThat(chat(policy.second(), "limited", "ok").statusCode()).isEqualTo(429);
            assertThat(hits).containsExactly(primary, backup);
        }

        private void refusalKeepsCapacity(String burner, String gate) throws Exception {
            assertThat(chat(burner, "capped", "ok").statusCode()).isEqualTo(200);
            for (int i = 0; i < 2; i++) directRefusal(chat(gate, "capped", "ok"), "rpm", 1);
            assertThat(hits).containsExactly(backup);
            for (int i = 1; i >= 0; i--) {
                var allowed = chat(gate, "free", "ok");
                assertThat(allowed.statusCode()).isEqualTo(200);
                assertThat(allowed.headers().firstValue("x-ratelimit-remaining-requests"))
                        .contains(Integer.toString(i));
            }
            directRefusal(chat(gate, "free", "ok"), "rpm", 2);
            assertThat(hits).containsExactly(backup, backup, backup);
        }

        private void rawHeaders(
                String one, String tpm, String held, String burner, CountDownLatch entered, CountDownLatch release)
                throws Exception {
            hits.clear();
            var accepted = chat(one, "free", "ok");
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.headers().allValues("x-ratelimit-limit-requests"))
                    .containsExactly("1");
            assertThat(accepted.headers().allValues("x-ratelimit-remaining-requests"))
                    .containsExactly("0");
            assertThat(accepted.headers().allValues("x-ratelimit-limit")).isEmpty();
            assertThat(accepted.headers().allValues("x-ratelimit-scope")).isEmpty();
            directRefusal(chat(one, "free", "ok"), "rpm", 1);
            assertThat(chat(tpm, "free", "ok").statusCode()).isEqualTo(200);
            directRefusal(chat(tpm, "free", "ok"), "tpm", 1);
            var pending = new FutureTask<>(() -> chat(held, "free", "hold"));
            Thread.startVirtualThread(pending);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(directRefusal(chat(held, "free", "ok"), "concurrency", 1))
                        .isEqualTo(60);
                assertThat(pending.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(pending.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(chat(held, "free", "ok").statusCode()).isEqualTo(200);
            var provider = chat(burner, "free", "throttle");
            assertThat(provider.statusCode()).isEqualTo(429);
            assertThat(provider.body()).contains("upstream_rate_limit");
            assertThat(provider.headers().allValues("x-ratelimit-scope")).isEmpty();
            assertThat(provider.headers().allValues("x-ratelimit-limit")).isEmpty();
            assertThat(hits).hasSize(5).containsOnly(backup);
        }

        private void directPrecedesFallback(String caller) throws Exception {
            hits.clear();
            directRefusal(chat(caller, "strict", "ok"), "rpm", 2);
            assertThat(hits).containsExactly(primary, primary);
        }

        private List<String> retry(PolicyCase policy, String name, int count) throws Exception {
            hits.clear();
            var ids = new ArrayList<String>();
            for (int i = 0; i < count; i++) {
                var allowed = chat(i % 2 == 0 ? policy.first() : policy.second(), name, "ok");
                assertThat(allowed.statusCode()).as(allowed.body()).isEqualTo(200);
                ids.add(allowed.headers().firstValue(REQUEST_ID).orElseThrow());
                assertThat(hits).containsExactly(primary, primary, backup);
                hits.clear();
            }
            var denied = chat(policy.second(), name, "ok");
            assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
            assertThat(denied.body()).contains("quota_exceeded");
            assertThat(Long.parseLong(denied.headers().firstValue("retry-after").orElseThrow()))
                    .isBetween(1L, 60L);
            assertThat(hits).isEmpty();
            assertThat(ids).doesNotHaveDuplicates();
            return ids;
        }

        private static long directRefusal(HttpResponse<String> response, String scope, long limit) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(429);
            assertThat(JSON.readTree(response.body()).at("/error/code").asText())
                    .isEqualTo("quota_exceeded");
            var headers = response.headers();
            assertThat(headers.allValues("x-ratelimit-scope")).containsExactly(scope);
            assertThat(headers.allValues("x-ratelimit-limit")).containsExactly(Long.toString(limit));
            assertThat(headers.allValues("x-ratelimit-remaining")).containsExactly("0");
            assertThat(headers.allValues("x-ratelimit-limit-requests")).isEmpty();
            long delay = Long.parseLong(headers.firstValue("retry-after").orElseThrow());
            assertThat(headers.allValues("x-ratelimit-reset")).containsExactly(Long.toString(delay));
            assertThat(delay).isBetween(1L, 60L);
            return delay;
        }
    }
}
