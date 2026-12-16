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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.llm.LlmSpendStore.Period.DAY;
import static org.assertj.core.api.Assertions.assertThat;

class LlmSpendRoutingHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String BODY =
            """
            {"model":"chat","messages":[{"role":"user","content":"hello"}]}
            """;
    private static final String COMPLETION =
            """
            {"id":"ok","object":"chat.completion","created":1,"model":"native",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
            """;
    private static final LlmSpendStore.ConditionalTerms ZERO =
            new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, DAY, "UTC");

    @Test
    @Timeout(30)
    void local() throws Exception {
        verify(h2(), false);
    }

    @Test
    @Timeout(30)
    void database() throws Exception {
        verify(h2(), true);
    }

    private static CleverConfig h2() throws Exception {
        return LlmSnapshotCallerTest.config("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    }

    @FunctionalInterface
    private interface Change {
        void apply() throws Exception;
    }

    static void verify(CleverConfig config, boolean database) throws Exception {
        var hits = new CopyOnWriteArrayList<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-budget-routing-signing-key"));
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            var team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            String primary = id();
            String backup = id();
            String last = id();
            var change = new AtomicReference<Change>();
            var throttle = new AtomicReference<String>();
            for (String provider : List.of(primary, backup, last)) {
                upstream.createContext("/" + provider + CHAT, exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        hits.add(provider);
                        boolean limited = provider.equals(throttle.get());
                        var action = change.getAndSet(null);
                        if (action != null) {
                            try {
                                action.apply();
                            } catch (Exception e) {
                                throw new java.io.IOException(e);
                            }
                        }
                        var bytes = (limited ? "{\"error\":{\"message\":\"busy\"}}" : COMPLETION)
                                .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(limited ? 429 : 200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
                String url = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/" + provider + "/v1";
                registry.createProvider(
                        new LlmRegistry.Provider(provider, team, provider, url, "openai", true, true, 0),
                        "private-key");
            }
            upstream.start();
            var model = new LlmRegistry.Model(id(), team, "chat", primary, "native", true, 0);
            registry.createModel(model);
            var targets = List.of(new LlmRegistry.Target(backup, "native"), new LlmRegistry.Target(last, "native"));
            registry.replaceFallbacks(team, model.id(), routing(0, targets, 0));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    id(), owner.id(), id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            var callers = stores.require(LlmCallerStore.class);
            callers.issue(token, Set.of(model.id()));
            stores.require(LlmQuotaStore.class)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.CALLER,
                            token.jti(),
                            0,
                            new LlmQuotaStore.Limits(null, 1L, null, null));
            var bearer = jwt.issueApiToken(token);
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = durable.spend();
            var cap = spend.createConditionalBudget(
                    team, new LlmQuotaPolicy.Match(token.jti(), model.id(), primary), ZERO);
            String firstRequest;
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            var metrics = PlatformRuntimeMetrics.disabled();
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var usage = database
                            ? LlmAsyncUsageStore.database(durable, queue, prices)
                            : new LlmAsyncUsageStore(durable, queue, prices);
                    var transport = new ApacheLlmTransport(4, Duration.ofSeconds(5));
                    var adapter =
                            new OpenAiChatAdapter(transport, Duration.ofSeconds(5), 65536, 65536, metrics, usage)) {
                var auth = new AuthService(
                        config,
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        callers,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        usage);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    // A target cap cannot turn a missing price on a team budget into a retry.
                    var price = new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
                    spend.replacePricing(backup, "native", 0, price);
                    spend.replacePricing(last, "native", 0, price);
                    spend.replaceBudget(team, new LlmSpendStore.Budget(0, USD, BigDecimal.TEN));
                    snapshot.set(loader.load());
                    var unpriced = gateway.post(CHAT, bearer, BODY);
                    assertThat(unpriced.statusCode()).as(unpriced.body()).isEqualTo(503);
                    assertThat(unpriced.body()).contains("budget_price_unavailable");
                    assertThat(hits).isEmpty();

                    spend.replacePricing(primary, "native", 0, price);
                    snapshot.set(loader.load());
                    var response = gateway.post(CHAT, bearer, BODY);
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    firstRequest =
                            response.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(hits).containsExactly(backup);

                    throttle.set(backup);
                    var limited = gateway.post(CHAT, bearer, BODY);
                    assertThat(limited.statusCode()).isEqualTo(429);
                    assertThat(limited.body()).contains("upstream_rate_limit");
                    assertThat(hits).containsExactly(backup, backup);
                    registry.replaceFallbacks(team, model.id(), routing(1, targets, 1));
                    snapshot.set(loader.load());
                    assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
                    assertThat(hits).containsExactly(backup, backup, backup, last);

                    hits.clear();
                    // Publish a new policy between an actual 429 and the next candidate.
                    change.set(() -> {
                        spend.createConditionalBudget(team, new LlmQuotaPolicy.Match(null, null, last), ZERO);
                        snapshot.set(loader.load());
                    });
                    var stale = gateway.post(CHAT, bearer, BODY);
                    assertThat(stale.statusCode()).as(stale.body()).isEqualTo(503);
                    assertThat(hits).containsExactly(backup);
                    hits.clear();

                    var backupCap =
                            spend.createConditionalBudget(team, new LlmQuotaPolicy.Match(null, null, backup), ZERO);
                    snapshot.set(loader.load());
                    assertDenied(gateway.post(CHAT, bearer, BODY), primary, backup, last);
                    assertThat(hits).isEmpty();
                    spend.deleteConditionalBudget(
                            team, backupCap.budget().id(), backupCap.budget().version());
                    snapshot.set(loader.load());
                    change.set(() -> {
                        stores.require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now);
                        snapshot.set(loader.load());
                    });
                    var revoked = gateway.post(CHAT, bearer, BODY);
                    assertThat(revoked.statusCode()).as(revoked.body()).isEqualTo(401);
                    assertThat(hits).containsExactly(backup);
                }
            }
            assertThat(spend.conditionalBudget(team, cap.budget().id()).totals().charged())
                    .isZero();
            assertThat(durable.aggregate(team, null, null, primary).attempts()).isZero();
            assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(6);
            assertThat(spend.budget(team).totals().held()).isZero();
            assertThat(durable.diagnostics(team, firstRequest)).singleElement().satisfies(row -> {
                assertThat(row.providerId()).isEqualTo(backup);
                assertThat(row.ordinal()).isOne();
                assertThat(row.fallback()).isFalse();
            });
        } finally {
            upstream.stop(0);
        }
    }

    private static void assertDenied(HttpResponse<String> response, String... ids) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(429);
        assertThat(response.body()).contains("budget_exceeded").doesNotContain(ids);
        assertThat(response.headers().firstValue("x-clever-budget-period")).contains("day");
        assertThat(response.headers().firstValueAsLong("retry-after").orElseThrow())
                .isPositive();
        assertThat(response.headers()
                        .firstValueAsLong("x-clever-budget-resets-at-ms")
                        .orElseThrow())
                .isPositive();
    }

    private static LlmRegistry.Fallbacks routing(long version, List<LlmRegistry.Target> targets, int maxFallbacks) {
        return new LlmRegistry.Fallbacks(
                version,
                targets,
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                new LlmRetryPolicy(maxFallbacks, 0, 0, Set.of(429), 0));
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
