package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.llm.LlmSpendStore.Period.DAY;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(35)
class LlmOidcTagBudgetTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST =
            """
        {"model":"chat","messages":[{"role":"user","content":"hello"}]}
        """;
    private static final byte[] COMPLETION =
            """
        {"id":"remote","object":"chat.completion","model":"native","created":1,
         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8}}
        """
                    .getBytes(StandardCharsets.UTF_8);

    private enum Mode {
        LOCAL,
        DATABASE,
        POOLED,
        DIRECT
    }

    @Test
    void local() throws Exception {
        verify(h2(), Mode.LOCAL);
    }

    @Test
    void database() throws Exception {
        verify(h2(), Mode.DATABASE);
    }

    @Test
    void pooledAccounts() throws Exception {
        verify(h2(), Mode.POOLED);
    }

    @Test
    void legacyJdbc() throws Exception {
        verify(h2(), Mode.DIRECT);
    }

    private static CleverConfig h2() throws Exception {
        return LlmSnapshotCallerTest.config("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
    }

    static void verify(CleverConfig config, boolean database) throws Exception {
        verify(config, database ? Mode.DATABASE : Mode.LOCAL);
    }

    private static void verify(CleverConfig config, Mode mode) throws Exception {
        var attempts = new CopyOnWriteArrayList<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> {
            try (exchange) {
                attempts.add(exchange.getRequestHeaders().entrySet().toString()
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, COMPLETION.length);
                exchange.getResponseBody().write(COMPLETION);
            }
        });
        upstream.start();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config, cipher);
                var issuer = new LlmOidcTagFixture()) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            var team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var provider = id();
            var scope = mode == Mode.POOLED ? LlmRegistry.PLATFORM : team;
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            scope,
                            provider,
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "provider-private");
            var model = new LlmRegistry.Model(id(), scope, "chat", provider, "native", true, 0);
            registry.createModel(model);
            if (mode == Mode.POOLED) {
                registry.grantModel(model.id(), team);
                stores.require(LlmProviderAccountStore.class)
                        .replaceSecondary(provider, 0, 0, true, true, "secondary-private");
                model = registry.models(team, "", 1).getFirst();
            }
            long now = Instant.now().getEpochSecond();
            var credential = new ApiTokenRecord(
                    id(), owner.id(), id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            var callers = stores.require(LlmCallerStore.class);
            callers.issue(credential, Set.of(model.id()));
            var policy = issuer.policy(config, team, credential.jti());
            // A signed claim overrides the managed caller's region. Both OIDC mapping paths share a bucket.
            boolean taggedQuota = mode == Mode.LOCAL || mode == Mode.DATABASE;
            if (taggedQuota) {
                stores.require(LlmQuotaStore.class)
                        .createPolicy(
                                team,
                                LlmQuotaPolicy.fromJson(
                                        """
                                {"name":"regional","group_by":"caller_tag:services",
                                 "window":"hour","window_type":"sliding","max_requests":3,
                                 "conditions":[{"dimension":"tag:region","operator":"==","value":"east"},
                                               {"dimension":"tag:project","operator":"==","value":"team-project"}]}
                                """));
            }

            var store = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = store.spend();
            spend.replacePricing(
                    provider,
                    "native",
                    0,
                    new LlmSpendStore.Price(USD, new BigDecimal("200000"), null, BigDecimal.ZERO, BigDecimal.ONE));
            spend.replaceBudgetTags(
                    new LlmBudgetTags.Key(team, "team/" + team),
                    new LlmBudgetTags.Assignment(0, Map.of("region", "east", "project", "team-project")));
            spend.replaceBudgetTags(
                    new LlmBudgetTags.Key(team, "caller/" + credential.jti()),
                    new LlmBudgetTags.Assignment(0, Map.of("region", "west")));
            var west = budget(spend, team, "west", null, BigDecimal.ZERO);
            var east = budget(spend, team, "east", null, BigDecimal.TEN);
            var isolated = budget(spend, team, "isolated", provider, BigDecimal.ZERO);
            var jwt = new LocalJwtService(Optional.of("test-only-oidc-regional-spend-signing-key"));
            var tokens = stores.require(ApiTokenStore.class);
            var auth = new AuthService(
                    config, jwt, tokens, identities, new SessionTokenService(stores.require(SessionTokenStore.class)));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            var metrics = new PlatformRuntimeMetrics();
            try (var prices = new LlmPriceSnapshot(store);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var usage =
                            switch (mode) {
                                case LOCAL -> new LlmAsyncUsageStore(store, queue, prices);
                                case DATABASE, POOLED -> LlmAsyncUsageStore.database(store, queue, prices);
                                case DIRECT -> null;
                            };
                    var transport = new ApacheLlmTransport(3, Duration.ofSeconds(5));
                    var adapter = new OpenAiChatAdapter(
                            transport, Duration.ofSeconds(5), 65536, 65536, metrics, usage == null ? store : usage)) {
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var accounts = stores.require(LlmProviderAccountStore.class);
                var access = mode == Mode.DIRECT
                        ? new LlmCallerAccess(auth, callers, targets, policy, registry, accounts)
                        : LlmCallerAccess.fromSystemWithSnapshot(
                                auth, callers, targets, policy, registry, accounts, snapshot::get, usage);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var signed = JSON.createObjectNode()
                            .put("department", "analytics")
                            .put("https://id.example.test/department", 17)
                            .put("partner_region", "west")
                            .put("ignored", "private-sentinel");
                    signed.putObject("business").put("region", "east");
                    signed.putArray("cost_services")
                            .add("vision")
                            .add("chat")
                            .add("chat")
                            .add(3);
                    var headers =
                            Map.of("X-Caller-Tag-Region", List.of("east"), "X-AISIX-Routing-Tags", List.of("east"));
                    String direct = issuer.sign("", "direct", signed);
                    String mapped = issuer.sign("", "mapped", signed);
                    var full = signed.deepCopy();
                    var billing = full.putObject("billing");
                    for (int i = 0; i < 29; i++) billing.put("unit" + i, i);
                    var principal = access.verify(request(issuer.sign("", "direct", full)));
                    assertThat(principal.localTokenOwner()).isNull();
                    assertThat(principal.tags().toString()).doesNotContain("east", "vision", team, credential.jti());
                    verifyBinding(principal, model);
                    String restricted =
                            issuer.sign("", "direct", signed.deepCopy().put("business.region", "isolated"));
                    if (mode == Mode.LOCAL) {
                        var route = access.candidates(principal, "chat").getFirst();
                        assertThat(access.budgetExcluded(principal, route, null, System.currentTimeMillis()))
                                .isFalse();
                        var denied = access.verify(request(restricted));
                        assertThat(access.budgetExcluded(denied, route, null, System.currentTimeMillis()))
                                .isTrue();
                    }
                    check(gateway.post(CHAT, direct, REQUEST), 200);
                    check(gateway.post(CHAT, mapped, REQUEST), 200);
                    check(gateway.post(CHAT, restricted, REQUEST), 429);
                    check(gateway.post(CHAT, issuer.sign("/partner", "direct", signed), REQUEST), 429);
                    check(
                            gateway.post(
                                    CHAT,
                                    issuer.sign("", "direct", signed.deepCopy().put("business.region", "west")),
                                    REQUEST,
                                    headers),
                            429);
                    check(gateway.post(CHAT, jwt.issueApiToken(credential), REQUEST, headers), 429);
                    for (var value : List.of(
                            "null", "\"\"", "{}", "[]", "[\"east\",null]", "true", "\"" + "x".repeat(129) + "\"")) {
                        ObjectNode missing = signed.deepCopy();
                        missing.set("business.region", JSON.readTree(value));
                        check(gateway.post(CHAT, issuer.sign("", "direct", missing), REQUEST, headers), 429);
                    }
                    check(
                            gateway.post(CHAT, issuer.sign("", "direct", JSON.createObjectNode()), REQUEST, headers),
                            429);
                    for (String sub : List.of("other-team", "blocked", "unbound")) {
                        var claims = signed.deepCopy();
                        if ("unbound".equals(sub)) claims.remove("department");
                        check(gateway.post(CHAT, issuer.sign("", sub, claims), REQUEST), 401);
                    }
                    check(
                            gateway.post(
                                    CHAT,
                                    issuer.sign("", "direct", signed.deepCopy().put("exp", now - 600)),
                                    REQUEST),
                            401);
                    check(
                            gateway.post(
                                    CHAT,
                                    issuer.sign("", "direct", signed.deepCopy().put("aud", "wrong")),
                                    REQUEST),
                            401);
                    check(gateway.post(CHAT, direct, REQUEST), 200);
                    assertThat(attempts).hasSize(3);
                    if (taggedQuota) {
                        var forged = Map.of(
                                "X-Caller-Tag-Services", List.of("other"), "X-AISIX-Routing-Tags", List.of("other"));
                        var capped = gateway.post(CHAT, mapped, REQUEST, forged);
                        assertThat(capped.statusCode()).as(capped.body()).isEqualTo(429);
                        assertThat(capped.body())
                                .contains("quota_exceeded")
                                .doesNotContain("vision", "team-project", mapped);
                        assertThat(attempts).hasSize(3);
                        var alternate = signed.deepCopy();
                        alternate.putArray("cost_services").add("other");
                        check(gateway.post(CHAT, issuer.sign("", "direct", alternate), REQUEST), 200);
                        assertThat(attempts).hasSize(4);
                        var stillCapped = gateway.post(CHAT, direct, REQUEST);
                        assertThat(stillCapped.statusCode())
                                .as(stillCapped.body())
                                .isEqualTo(429);
                        assertThat(stillCapped.body()).contains("quota_exceeded");
                    }
                    tokens.revoke(credential.jti(), owner.id(), false, now);
                    assertThatThrownBy(principal::current).isInstanceOf(AuthenticationException.class);
                    check(gateway.post(CHAT, direct, REQUEST), 401);
                    snapshot.set(loader.load());
                    check(gateway.post(CHAT, direct, REQUEST), 401);
                    check(gateway.post(CHAT, mapped, REQUEST), 401);
                    assertThat(attempts).hasSize(taggedQuota ? 4 : 3);
                    assertThat(attempts.toString())
                            .containsAnyOf("Bearer provider-private", "Bearer secondary-private")
                            .doesNotContain(
                                    direct,
                                    mapped,
                                    "private-sentinel",
                                    "team-project",
                                    "east",
                                    "vision",
                                    "ignored@example.test");
                    assertThat(metrics.prometheus())
                            .doesNotContain(direct, mapped, "private-sentinel", "team-project", "ignored@example.test");
                }
            }
            assertThat(spend.conditionalBudget(team, west).totals().charged()).isEqualByComparingTo("0");
            assertThat(spend.conditionalBudget(team, isolated).totals().charged())
                    .isEqualByComparingTo("0");
            assertThat(spend.conditionalBudget(team, east).totals().charged())
                    .isEqualByComparingTo(taggedQuota ? "4" : "3");
            var charged = new HashMap<String, Map<String, String>>();
            try (var c = DriverManager.getConnection(
                            config.databaseUrl(), config.databaseUser(), config.databasePassword());
                    var s = c.prepareStatement(
                            """
                        SELECT t.request_id,t.tag_key,t.tag_value FROM clever_llm_usage_caller_tag t
                        JOIN clever_llm_usage u ON u.request_id=t.request_id AND u.attempt_no=t.attempt_no
                        WHERE u.team_id=? AND u.caller_id=?
                        """)) {
                s.setString(1, team);
                s.setString(2, credential.jti());
                try (var rows = s.executeQuery()) {
                    while (rows.next())
                        charged.computeIfAbsent(rows.getString(1), k -> new HashMap<>())
                                .put(rows.getString(2), rows.getString(3));
                }
            }
            var ordinary =
                    Map.of("region", "east", "services", "3,chat,vision", "code", "17", "project", "team-project");
            var expected = new ArrayList<>(List.of(ordinary, ordinary, ordinary));
            if (taggedQuota)
                expected.add(Map.of("region", "east", "services", "other", "code", "17", "project", "team-project"));
            assertThat(charged.values()).containsExactlyInAnyOrderElementsOf(expected);
        } finally {
            upstream.stop(0);
        }
    }

    private static void verifyBinding(LlmCallerAccess.Caller principal, LlmRegistry.Model model) throws Exception {
        var selected = principal.withTags(model);
        String credential = principal.credentialId();
        assertThatThrownBy(() -> LlmBudgetTags.bind(model, "foreign", principal.tags()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(credential);
        assertThatThrownBy(() ->
                        principal.withTags(new LlmRegistry.Model(id(), "foreign", "chat", "p", "native", true, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> principal.withTags(new LlmRegistry.Model(
                        id(),
                        model.teamId(),
                        "chat",
                        "p",
                        "native",
                        true,
                        0,
                        LlmRegistry.Capability.CHAT,
                        null,
                        null,
                        Map.of(),
                        null,
                        Map.of(),
                        "not-a-local-owner")))
                .isInstanceOf(IllegalArgumentException.class);
        var teamKey = new LlmBudgetTags.Key(model.teamId(), "team/" + model.teamId());
        var callerKey = new LlmBudgetTags.Key(model.teamId(), "caller/" + credential);
        var teamTags = new HashMap<String, String>();
        var callerTags = new HashMap<String, String>();
        for (int i = 0; i < 32; i++) {
            teamTags.put("teambudget" + i, "label");
            callerTags.put("callerbudget" + i, "segment");
        }
        var maximum = LlmBudgetTags.resolve(
                Map.of(
                        teamKey, new LlmBudgetTags.Assignment(1, teamTags),
                        callerKey, new LlmBudgetTags.Assignment(1, callerTags)),
                credential,
                selected);
        assertThat(maximum.budgetTags().caller()).hasSize(96).containsEntry("extra28", "28");
        var initial = LlmBudgetTags.resolve(
                Map.of(teamKey, new LlmBudgetTags.Assignment(1, Map.of("region", "west", "old", "first"))),
                credential,
                selected);
        assertThat(initial.budgetTags().caller())
                .containsEntry("region", "east")
                .containsEntry("old", "first");
        var refreshed = LlmBudgetTags.resolve(
                Map.of(teamKey, new LlmBudgetTags.Assignment(2, Map.of("project", "second"))), credential, initial);
        assertThat(refreshed.budgetTags().caller())
                .containsEntry("region", "east")
                .containsEntry("project", "second")
                .doesNotContainKey("old");
        var cleared = LlmBudgetTags.resolve(Map.of(), credential, refreshed);
        assertThat(cleared.budgetTags().caller())
                .isEqualTo(selected.budgetTags().caller());
        assertThat(cleared.budgetTags().toString()).doesNotContain("east", "vision");
        assertThatThrownBy(() -> LlmBudgetTags.resolve(Map.of(), "foreign", cleared))
                .isInstanceOf(IllegalArgumentException.class);
        var attempt = new LlmAccountingAttempt(
                new LlmUsageStore.Key(id(), 1), credential, maximum, false, 100, 1000, false, null, null);
        var event = attempt.event(
                LlmStreamOutcome.SUCCESS, new LlmUsageStore.Counts(5, 3, null, 8), null, 1, null, false, false);
        assertThat(event.model().budgetTags().verified()).isNull();
        assertThat(event.model().budgetTags().caller())
                .isEqualTo(maximum.budgetTags().caller());
        var receipt = LlmUsageEventCodec.Receipt.capture(event, LlmEstimatedQuota.CHARGE);
        var bytes = LlmUsageEventCodec.encode(receipt);
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1))
                .doesNotContain("business.region", "ignored@example.test", "private-sentinel", "/department");
        assertThat(LlmUsageEventCodec.decode(bytes)).isEqualTo(receipt);
    }

    private static GatewayRequest request(String token) {
        return new GatewayRequest(
                "GET", "/v1/models", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static String budget(LlmSpendStore spend, String team, String region, String provider, BigDecimal limit)
            throws Exception {
        var selectors = new LlmSpendStore.ConditionalSelectors(
                new LlmQuotaPolicy.Match(null, null, provider),
                Map.of(),
                null,
                Map.of(),
                null,
                Map.of("region", region),
                Map.of());
        return spend.createConditionalBudget(
                        team, selectors, new LlmSpendStore.ConditionalTerms(USD, limit, DAY, "UTC"))
                .budget()
                .id();
    }

    private static void check(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        if (expected == 429) assertThat(response.body()).contains("budget_exceeded");
        assertThat(response.body())
                .doesNotContain(
                        "team-project",
                        "private-sentinel",
                        "ignored@example.test",
                        "business.region",
                        "provider-private",
                        "secondary-private");
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
