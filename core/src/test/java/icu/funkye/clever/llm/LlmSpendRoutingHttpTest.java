package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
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
import java.util.concurrent.atomic.AtomicLong;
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
    private static final LlmSpendStore.ConditionalTerms ROOMY =
            new LlmSpendStore.ConditionalTerms(USD, BigDecimal.TEN, DAY, "UTC");

    @Test
    @Timeout(30)
    void local() throws Exception {
        exercise(h2(), false, Scenario.ROUTING);
    }

    @Test
    @Timeout(30)
    void database() throws Exception {
        exercise(h2(), true, Scenario.ROUTING);
    }

    private static CleverConfig h2() throws Exception {
        return LlmSnapshotCallerTest.config("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    }

    @FunctionalInterface
    private interface Change {
        void apply() throws Exception;
    }

    private enum Scenario {
        ROUTING,
        MEMBERS,
        TAGS,
        WEIGHTS,
        UNVERIFIED,
        ALL_EXCLUDED
    }

    @Test
    @Timeout(30)
    void independentMembers() throws Exception {
        for (boolean database : List.of(false, true)) exercise(h2(), database, Scenario.MEMBERS);
    }

    @Test
    @Timeout(30)
    void trustedTags() throws Exception {
        for (boolean database : List.of(false, true)) exercise(h2(), database, Scenario.TAGS);
    }

    @Test
    @Timeout(30)
    void unverifiedDeliveryRefusesOnlyWithoutTransactionalReservations() throws Exception {
        // Both accounting strategies, so a mode that ignores the local watchdog cannot pass by accident.
        for (boolean database : List.of(false, true)) exercise(h2(), database, Scenario.UNVERIFIED);
    }

    @Test
    @Timeout(30)
    void allExcludedTargetsReportTheFirstConfiguredDenial() throws Exception {
        for (boolean database : List.of(false, true)) exercise(h2(), database, Scenario.ALL_EXCLUDED);
    }

    @Test
    @Timeout(30)
    void weighted() throws Exception {
        for (boolean database : List.of(false, true)) exercise(h2(), database, Scenario.WEIGHTS);
    }

    static void verify(CleverConfig config, boolean database) throws Exception {
        for (var scenario : Scenario.values()) exercise(config, database, scenario);
    }

    private static void exercise(CleverConfig config, boolean database, Scenario scenario) throws Exception {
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
            var cap = scenario == Scenario.TAGS
                            || scenario == Scenario.MEMBERS
                            || scenario == Scenario.UNVERIFIED
                            || scenario == Scenario.ALL_EXCLUDED
                    ? null
                    : spend.createConditionalBudget(
                            team, new LlmQuotaPolicy.Match(token.jti(), model.id(), primary), ZERO);
            String firstRequest = null;
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            var metrics = PlatformRuntimeMetrics.disabled();
            // Drive delivery outages before any successful attempt can reset the watchdog.
            boolean simulateOutage = scenario == Scenario.UNVERIFIED || scenario == Scenario.MEMBERS;
            var billingClock = new AtomicLong(1);
            var billing =
                    simulateOutage ? new LlmBillingHealth(1000, billingClock::get) : LlmBillingHealth.fromSystem();
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var usage = database
                            ? LlmAsyncUsageStore.database(durable, queue, prices)
                            : simulateOutage
                                    ? new LlmAsyncUsageStore(durable, queue, prices, null, billing, null)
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
                new LlmManagementApi(
                                auth,
                                registry,
                                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                                new AuditTrailService(stores.require(AuditTrailStore.class), identities))
                        .register(router, durable);
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var sessions = new SessionTokenService(stores.require(SessionTokenStore.class));
                    String admin = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                            .token();
                    var probe = new Probe(
                            gateway,
                            admin,
                            bearer,
                            access,
                            token.jti(),
                            database,
                            team,
                            model,
                            primary,
                            backup,
                            last,
                            hits,
                            spend,
                            () -> snapshot.set(loader.load()),
                            billing,
                            billingClock);
                    if (scenario == Scenario.WEIGHTS) {
                        probe.weights(registry, targets);
                        return;
                    }
                    if (scenario == Scenario.MEMBERS) {
                        probe.members(identities, callers, jwt, owner.id(), now);
                    } else if (scenario == Scenario.TAGS) {
                        probe.tags(token.jti(), owner.id());
                    } else if (scenario == Scenario.UNVERIFIED) {
                        probe.unverifiedDelivery(registry, targets);
                    } else if (scenario == Scenario.ALL_EXCLUDED) {
                        probe.allExcluded(registry, targets);
                    } else {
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
                        firstRequest = response.headers()
                                .firstValue("x-clever-request-id")
                                .orElseThrow();
                        assertThat(hits).containsExactly(backup);

                        throttle.set(backup);
                        var limited = gateway.post(CHAT, bearer, BODY);
                        assertThat(limited.statusCode()).isEqualTo(429);
                        assertThat(limited.body()).contains("upstream_rate_limit");
                        assertThat(hits).containsExactly(backup, backup);
                        registry.replaceFallbacks(team, model.id(), routing(1, targets, 1));
                        snapshot.set(loader.load());
                        assertThat(gateway.post(CHAT, bearer, BODY).statusCode())
                                .isEqualTo(200);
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
                                team,
                                backupCap.budget().id(),
                                backupCap.budget().version());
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
            }
            if (scenario == Scenario.ALL_EXCLUDED) {
                // Checked after the queue closed: every refusal preceded admission.
                assertThat(durable.aggregate(team, null, null).attempts()).isZero();
                for (var state : spend.conditionalBudgets(team)) {
                    assertThat(state.totals().charged()).isZero();
                    assertThat(state.totals().held()).isZero();
                }
                return;
            }
            if (scenario == Scenario.UNVERIFIED) {
                // Checked after the queue closed. Local accounting refused every attempt before admission;
                // database accounting admitted and recorded each one. No budget keeps a hold.
                assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(database ? 3 : 1);
                assertThat(spend.conditionalBudgets(team))
                        .allSatisfy(state -> assertThat(state.totals().held()).isZero());
                return;
            }
            if (scenario == Scenario.TAGS) {
                var match = new LlmQuotaPolicy.Match(null, null, null);
                for (var region : List.of("east", "East", "west")) {
                    var selector = new LlmSpendStore.ConditionalSelectors(
                            match, Map.of(), null, Map.of(), null, Map.of("region", region), Map.of("pool", "primary"));
                    var history = spend.createConditionalBudget(team, selector, ZERO);
                    // The team wins twice, before the caller override and again after its removal.
                    assertThat(history.totals().estimated()).isEqualByComparingTo(region.equals("east") ? "2" : "0");
                }
                assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(5);
                return;
            }
            if (scenario == Scenario.MEMBERS) {
                var state = spend.scopedBudget(team, LlmSpendStore.Scope.MEMBER, team);
                assertThat(state.totals().estimated()).isEqualByComparingTo("3");
                assertThat(state.totals().held()).isZero();
                assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(3);
                return;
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

    private record Probe(
            NettyHttp1TestServer gateway,
            String admin,
            String bearer,
            LlmCallerAccess access,
            String credential,
            boolean database,
            String team,
            LlmRegistry.Model model,
            String primary,
            String backup,
            String last,
            List<String> hits,
            LlmSpendStore spend,
            Change refresh,
            LlmBillingHealth billing,
            AtomicLong billingClock) {
        private Denial denied() throws Exception {
            long before = System.currentTimeMillis();
            var response = gateway.post(CHAT, bearer, BODY);
            return new Denial(response, before, System.currentTimeMillis());
        }

        /**
         * Every candidate is refused by its own target budget before any upstream attempt. The answer is the
         * first refusal in configured order, whichever target the weighted order starts from, and a shared
         * budget still reports first.
         */
        void allExcluded(LlmRegistry registry, List<LlmRegistry.Target> targets) throws Exception {
            var price = new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            // Route order is primary, backup, last. The listing order follows the random policy ID.
            var periods = List.of(DAY, LlmSpendStore.Period.WEEK, LlmSpendStore.Period.MONTH);
            var providers = List.of(primary, backup, last);
            for (int i = 0; i < providers.size(); i++) {
                spend.replacePricing(providers.get(i), "native", 0, price);
                spend.createConditionalBudget(
                        team,
                        new LlmQuotaPolicy.Match(null, null, providers.get(i)),
                        new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, periods.get(i), "UTC"));
            }
            refresh.apply();
            assertThat(spend.conditionalBudgets(team)).hasSize(3);
            long version = 1;
            for (var strategy : List.of(
                    LlmRegistry.RoutingStrategy.FAILOVER,
                    LlmRegistry.RoutingStrategy.ROUND_ROBIN,
                    LlmRegistry.RoutingStrategy.CONSISTENT_HASH)) {
                registry.replaceFallbacks(team, model.id(), routing(version++, strategy, targets));
                refresh.apply();
                // One gateway and one policy per strategy: the answer must not follow the weighted cursor.
                for (int request = 0; request < 3; request++) {
                    // Consistent hashing needs a valid session header; without one it falls back to round robin.
                    var headers = strategy == LlmRegistry.RoutingStrategy.CONSISTENT_HASH
                            ? Map.of("X-Clever-Session-ID", List.of("one-session"))
                            : Map.<String, List<String>>of();
                    long before = System.currentTimeMillis();
                    var response = gateway.post(CHAT, bearer, BODY, headers);
                    assertDenial(new Denial(response, before, System.currentTimeMillis()), DAY);
                }
            }
            // A shared budget applies to every target and reports before any target rule.
            var shared = spend.createConditionalBudget(
                    team,
                    new LlmQuotaPolicy.Match(credential, null, null),
                    new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, LlmSpendStore.Period.QUARTER, "UTC"));
            refresh.apply();
            assertDenial(denied(), LlmSpendStore.Period.QUARTER);
            spend.deleteConditionalBudget(
                    team, shared.budget().id(), shared.budget().version());
            assertThat(hits).isEmpty();
            // A cooling-down candidate leaves the candidate list before the loop. Order the policy first and
            // observe failures on that version's target, so the health state is not reset by a later change.
            // A route carries a health target only when the policy configures one.
            var healthPolicy = new LlmHealthPolicy(1, 10_000);
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            4,
                            targets,
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            new LlmRetryPolicy(1, 0, 0, Set.of(429), 0),
                            healthPolicy));
            refresh.apply();
            var health = access.localHealthForManagement();
            var listed = new icu.funkye.clever.routing.GatewayRequest(
                    "GET", "/v1/models", null, Map.of("authorization", List.of("Bearer " + bearer)), new byte[0], null);
            var primaryRoute = access.candidates(access.verify(listed), "chat").getFirst();
            for (int i = 0; i < primaryRoute.health().target().policy().failureThreshold(); i++)
                health.observe(health.acquire(primaryRoute.health().target(), 1_000), LlmHealthStore.Outcome.FAILURE);
            // Every remaining candidate is refused by its own budget, so the first remaining rule in
            // configured order is reported: backup (week), not the cooling primary (day) or the last (month).
            assertDenial(denied(), LlmSpendStore.Period.WEEK);
            assertThat(hits).isEmpty();
            // Every remaining candidate cooling down is an upstream outage, not a budget denial.
            for (var route : access.candidates(access.verify(listed), "chat")) {
                if (route.providerId().equals(primary)) continue;
                for (int i = 0; i < route.health().target().policy().failureThreshold(); i++)
                    health.observe(health.acquire(route.health().target(), 1_000), LlmHealthStore.Outcome.FAILURE);
            }
            var outage = gateway.post(CHAT, bearer, BODY);
            assertThat(outage.statusCode()).as(outage.body()).isEqualTo(503);
            assertThat(outage.body()).contains("upstream_unavailable").doesNotContain("budget_exceeded");
            assertThat(hits).isEmpty();
        }

        void unverifiedDelivery(LlmRegistry registry, List<LlmRegistry.Target> targets) throws Exception {
            var price = new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            for (String provider : List.of(primary, backup, last)) {
                spend.replacePricing(provider, "native", 0, price);
                spend.createConditionalBudget(team, new LlmQuotaPolicy.Match(null, null, provider), ROOMY);
            }
            refresh.apply();
            // Refusals come first, so no completed attempt can lift the failure state mid-scenario.
            billing.failed();
            billingClock.addAndGet(1000);
            // The fixture starts on failover, where each attempt faces authoritative admission.
            var first = gateway.post(CHAT, bearer, BODY);
            // Weighted round robin adds the snapshot preview before ordering.
            registry.replaceFallbacks(team, model.id(), routing(1, LlmRegistry.RoutingStrategy.ROUND_ROBIN, targets));
            refresh.apply();
            var second = gateway.post(CHAT, bearer, BODY);
            if (database) {
                // Synchronous reservation does not consult the local delivery watchdog.
                for (var response : List.of(first, second)) {
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                }
                assertThat(hits).hasSize(2);
                billing.delivered();
                assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
                assertThat(hits).hasSize(3);
            } else {
                for (var response : List.of(first, second)) {
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
                    assertThat(response.body()).contains("budget_unverified").doesNotContain("budget_exceeded");
                    assertThat(response.headers().firstValue("cache-control")).contains("no-store");
                }
                assertThat(hits).isEmpty();
                // One recovery and one served request: the admission that needed verification now passes.
                billing.delivered();
                var served = gateway.post(CHAT, bearer, BODY);
                assertThat(served.statusCode()).as(served.body()).isEqualTo(200);
                assertThat(hits).hasSize(1).containsAnyOf(primary, backup, last);
            }
        }

        void weights(LlmRegistry registry, List<LlmRegistry.Target> targets) throws Exception {
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            1,
                            targets,
                            LlmRegistry.RoutingStrategy.ROUND_ROBIN,
                            100,
                            new LlmRetryPolicy(0, 0, 0, Set.of(429), 0)));
            refresh.apply();
            for (int i = 0; i < 4; i++)
                assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertThat(hits).containsExactly(backup, last, backup, last);
            registry.replaceFallbacks(
                    team,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            2,
                            targets,
                            LlmRegistry.RoutingStrategy.CONSISTENT_HASH,
                            100,
                            new LlmRetryPolicy(0, 0, 0, Set.of(429), 0)));
            refresh.apply();
            var headers = Map.of("X-Clever-Session-ID", List.of("one-session"));
            for (int i = 0; i < 3; i++)
                assertThat(gateway.post(CHAT, bearer, BODY, headers).statusCode())
                        .isEqualTo(200);
            assertThat(hits.subList(4, 7)).doesNotContain(primary).containsOnly(hits.get(4));
            assertThat(gateway.post(CHAT, bearer, BODY, Map.of("X-Clever-Session-ID", List.of("bad value")))
                            .statusCode())
                    .isEqualTo(400);
            for (String provider : List.of(backup, last))
                spend.createConditionalBudget(team, new LlmQuotaPolicy.Match(null, null, provider), ZERO);
            refresh.apply();
            assertDenied(gateway.post(CHAT, bearer, BODY), primary, backup, last);
            assertThat(hits).hasSize(7);
        }

        void members(IdentityStore identities, LlmCallerStore callers, LocalJwtService jwt, String owner, long now)
                throws Exception {
            String base = "/teams/" + team + "/llm/";
            String path = base + "budgets/team_member/" + team;
            String policy =
                    """
                            {"version":0,"currency":"USD","limit":"1","period":"day","enforcement":"block","thresholds_pct":[]}
                            """;
            assertThat(gateway.get(path, null).statusCode()).isEqualTo(401);
            assertThat(gateway.get(path, admin).body()).contains("team_member", "all_members");
            assertThat(gateway.put(path, bearer, policy).statusCode()).isEqualTo(403);
            assertThat(gateway.put(base + "budgets/team_member/" + id(), admin, policy)
                            .statusCode())
                    .isEqualTo(404);
            assertThat(gateway.put(path, admin, policy.replace("block", "warn")).statusCode())
                    .isEqualTo(400);
            assertThat(gateway.put(path, admin, policy.replace("[]", "[80]")).statusCode())
                    .isEqualTo(400);
            var saved = gateway.put(path, admin, policy);
            assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
            assertThat(gateway.put(path, admin, policy).statusCode()).isEqualTo(409);
            refresh.apply();
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(503);
            assertThat(hits).isEmpty();
            var member = identities.createUser(id(), null, null, "hash", false, List.of());
            identities.addTeamMembers(team, List.of(new MemberSeed(member.id(), "developer")));
            var second = new ApiTokenRecord(
                    id(), owner, id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            var other = new ApiTokenRecord(
                    id(), member.id(), id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            callers.issue(second, Set.of(model.id()));
            callers.issue(other, Set.of(model.id()));
            spend.replacePricing(
                    primary,
                    "native",
                    0,
                    new LlmSpendStore.Price(USD, new BigDecimal("200000"), null, BigDecimal.ZERO, BigDecimal.ONE));
            refresh.apply();
            if (!database) {
                billing.failed();
                billingClock.addAndGet(1000);
                var unavailable = gateway.post(CHAT, bearer, BODY);
                assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(503);
                assertThat(unavailable.body()).contains("budget_unverified").doesNotContain("budget_exceeded");
                assertThat(hits).isEmpty();
                billing.delivered();
            }
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertDenied(gateway.post(CHAT, jwt.issueApiToken(second), BODY), owner);
            assertThat(gateway.post(CHAT, jwt.issueApiToken(other), BODY).statusCode())
                    .isEqualTo(200);
            assertThat(hits).containsExactly(primary, primary);
            // The management route checks durable charges while local accounting writes asynchronously,
            // so wait for the member spend to be durable before the currency change is refused.
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            var charged = spend.scopedBudget(team, LlmSpendStore.Scope.MEMBER, team)
                    .totals()
                    .charged();
            while (charged.signum() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
                charged = spend.scopedBudget(team, LlmSpendStore.Scope.MEMBER, team)
                        .totals()
                        .charged();
            }
            assertThat(charged).as("durable member spend").isPositive();
            // Membership is authoritative even when a later policy update removes the cap.
            assertThat(identities.removeTeamMember(team, member.id())).isTrue();
            refresh.apply();
            var removed = gateway.post(CHAT, jwt.issueApiToken(other), BODY);
            assertThat(removed.statusCode()).as(removed.body()).isEqualTo(401);
            assertThat(hits).containsExactly(primary, primary);
            var v1 = policy.replace("version\":0", "version\":1");
            assertThat(gateway.put(path, admin, v1.replace("USD", "CNY")).statusCode())
                    .isEqualTo(409);
            assertThat(gateway.put(path, admin, v1.replace("\"1\"", "null")).statusCode())
                    .isEqualTo(200);
            refresh.apply();
            assertThat(gateway.post(CHAT, jwt.issueApiToken(other), BODY).statusCode())
                    .isEqualTo(401);
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertThat(hits).hasSize(3);
        }

        void tags(String credential, String owner) throws Exception {
            String base = "/teams/" + team + "/llm/";
            String policy =
                    """
                            {"match":{"tag:region":"west","model_tag:pool":"primary"},"period":"day","currency":"USD","limit":"0"}
                            """;
            spend.replacePricing(
                    primary,
                    "native",
                    0,
                    new LlmSpendStore.Price(USD, new BigDecimal("200000"), null, BigDecimal.ZERO, BigDecimal.ONE));
            assertThat(gateway.post(base + "conditional-budgets", admin, policy.replace("tag:region", "tag:"))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(gateway.post(
                                    base + "conditional-budgets",
                                    admin,
                                    policy.replace("model_tag:pool", "model_tag:Pool"))
                            .statusCode())
                    .isEqualTo(400);
            var created = gateway.post(base + "conditional-budgets", admin, policy);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            assertThat(created.body()).contains("tag:region", "model_tag:pool");
            refresh.apply();
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            String tags = base + "budget-tags/";
            String west =
                    """
                            {"version":0,"tags":{"region":"west"}}
                            """;
            String key = tags + "team/" + team;
            assertThat(gateway.get(key, bearer).statusCode()).isEqualTo(403);
            assertThat(gateway.put(key, bearer, west).statusCode()).isEqualTo(403);
            for (String invalid : List.of("other/" + team, "target/" + team, "team/bad.id", "caller/bad.id"))
                assertThat(gateway.put(tags + invalid, admin, west).statusCode())
                        .isEqualTo(400);
            for (String missing : List.of(
                    "team/" + id(),
                    "member/" + id(),
                    "caller/" + id(),
                    "target/" + model.id() + ":" + id(),
                    "model/" + id()))
                assertThat(gateway.put(tags + missing, admin, west).statusCode())
                        .isEqualTo(404);
            assertThat(gateway.put(key, admin, west.replace("region", "bad.key"))
                            .statusCode())
                    .isEqualTo(400);
            assertThat(gateway.get(key, admin).body()).contains("\"version\":0");
            assertThat(gateway.put(tags + "member/" + owner, admin, west).statusCode())
                    .isEqualTo(200);
            assertThat(gateway.put(tags + "team/" + team, admin, west.replace("west", "east"))
                            .statusCode())
                    .isEqualTo(200);
            assertThat(gateway.put(
                                    tags + "target/" + model.id() + ":" + primary,
                                    admin,
                                    west.replace("region", "pool").replace("west", "primary"))
                            .statusCode())
                    .isEqualTo(200);
            refresh.apply();
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertThat(gateway.put(key, admin, west).statusCode()).isEqualTo(409);
            assertThat(gateway.get(key, admin).body()).contains("east");
            assertThat(gateway.put(tags + "target/" + model.id() + ":" + backup, admin, west)
                            .statusCode())
                    .isEqualTo(200);
            assertThat(gateway.put(tags + "caller/" + credential, admin, west).statusCode())
                    .isEqualTo(200);
            refresh.apply();
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertThat(hits).containsExactly(primary, primary, backup);
            assertThat(gateway.put(
                                    tags + "model/" + model.id(),
                                    admin,
                                    west.replace("region", "pool").replace("west", "primary"))
                            .statusCode())
                    .isEqualTo(200);
            refresh.apply();
            assertDenied(
                    gateway.post(
                            CHAT,
                            bearer,
                            BODY,
                            Map.of("X-AISIX-Routing-Tags", List.of("east"), "X-Caller-Tag-Region", List.of("east"))),
                    primary,
                    backup,
                    last);
            assertThat(hits).hasSize(3);
            // Remove each layer in turn. The alias still matches all targets.
            String clear = "{\"version\":1,\"tags\":{}}";
            assertThat(gateway.put(tags + "caller/" + credential, admin, clear).statusCode())
                    .isEqualTo(200);
            refresh.apply();
            // The team's east tag overrides the member's west tag, regardless of caller headers.
            assertThat(gateway.post(CHAT, bearer, BODY, Map.of("X-Caller-Tag-Region", List.of("west")))
                            .statusCode())
                    .isEqualTo(200);
            assertThat(hits).containsExactly(primary, primary, backup, primary);
            assertThat(gateway.put(key, admin, clear).statusCode()).isEqualTo(200);
            assertThat(gateway.get(key, admin).body()).contains("\"version\":2");
            refresh.apply();
            assertDenied(gateway.post(CHAT, bearer, BODY), primary, backup, last);
            assertThat(hits).hasSize(4);
            assertThat(gateway.put(tags + "member/" + owner, admin, clear).statusCode())
                    .isEqualTo(200);
            refresh.apply();
            assertThat(gateway.post(CHAT, bearer, BODY).statusCode()).isEqualTo(200);
            assertThat(hits).containsExactly(primary, primary, backup, primary, primary);
        }
    }

    private record Denial(HttpResponse<String> response, long before, long after) {}

    /**
     * The denial names one rule's period and reset time, and refuses before any upstream attempt. The window
     * is bracketed by the time before and after the request, so a period boundary crossed mid-request is fine.
     */
    private static void assertDenial(Denial denial, LlmSpendStore.Period period) {
        var response = denial.response();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(429);
        assertThat(response.body()).contains("budget_exceeded");
        assertThat(response.headers().firstValue("x-clever-budget-period"))
                .as("budget period")
                .contains(period.wireName());
        long resets = response.headers()
                .firstValueAsLong("x-clever-budget-resets-at-ms")
                .orElseThrow();
        long retryAfter = response.headers().firstValueAsLong("retry-after").orElseThrow();
        // A period boundary crossed during the request moves the reset to the next window.
        assertThat(resets)
                .isIn(
                        period.window(denial.before(), "UTC").resetsAtMs(),
                        period.window(denial.after(), "UTC").resetsAtMs());
        // Admission rounds the remaining seconds up between the times before and after the request.
        assertThat(retryAfter)
                .isBetween(
                        Math.max(1, (resets - denial.after() + 999) / 1000),
                        Math.max(1, (resets - denial.before() + 999) / 1000));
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

    private static LlmRegistry.Fallbacks routing(
            long version, LlmRegistry.RoutingStrategy strategy, List<LlmRegistry.Target> targets) {
        return new LlmRegistry.Fallbacks(version, targets, strategy, 1, new LlmRetryPolicy(1, 0, 0, Set.of(429), 0));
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
