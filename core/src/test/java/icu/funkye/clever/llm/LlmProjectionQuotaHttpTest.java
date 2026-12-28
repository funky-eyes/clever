package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.llm.LlmHeadroomContinuationHttpTest.MeteredChat;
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
import org.junit.jupiter.params.provider.CsvSource;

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

class LlmProjectionQuotaHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String ESTIMATE = "X-Clever-Usage-Estimated";
    private static final String QUESTION =
            """
            {"model":"joint","messages":[{"role":"user","content":"private question"}]}
            """;
    private static final String CONTROL = QUESTION.replace("joint", "control");

    @ParameterizedTest
    @CsvSource({
        "memory,false,direct",
        "memory,true,direct",
        "database,false,direct",
        "database,true,direct",
        "memory,false,admission",
        "memory,true,admission",
        "database,false,admission",
        "database,true,admission",
        "memory,false,completion",
        "memory,true,completion",
        "database,false,completion",
        "database,true,completion",
        "memory,true,nested",
        "database,true,nested"
    })
    @Timeout(45)
    void simultaneousEstimatesKeepTheirOwnReceiptsAndTokenWindows(String mode, boolean exclude, String tokenAccounting)
            throws Exception {
        boolean direct = "direct".equals(tokenAccounting);
        boolean nested = "nested".equals(tokenAccounting);
        boolean allowControl = exclude && !nested;
        var calls = new CopyOnWriteArrayList<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(CHAT, exchange -> {
            try (exchange) {
                var request = OpenAiChatJson.object(exchange.getRequestBody().readAllBytes());
                String target = request.path("model").asText();
                calls.add(target);
                String expected = "judge".equals(target) ? "private proposal" : "private question";
                if (!request.path("messages").toString().contains(expected)
                        || !("Bearer synthetic-" + target)
                                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                String answer = "panel".equals(target) ? "private proposal" : "approved answer";
                String usage =
                        switch (target) {
                            case "panel" ->
                                ",\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}";
                            case "judge" -> "";
                            default -> ",\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}";
                        };
                var bytes =
                        """
                        {"id":"r","object":"chat.completion","created":1,"model":"%s",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"%s"},"finish_reason":"stop"}]%s}
                        """
                                .formatted(target, answer, usage)
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var config =
                LlmSnapshotCallerTest.config("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var timeout = Duration.ofSeconds(15);
        upstream.start();
        try (var backend = new JdbcStorageBackend(config, cipher);
                var transport = new ApacheLlmTransport(10, timeout);
                var partial = new MeteredChat("partial", true);
                var derived = new MeteredChat("derived", false);
                var exports = new LlmCloudUsageCapture(
                        transport, (JdbcLlmUsageStore) backend.stores().require(LlmUsageStore.class), false, false)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", true, List.of());
            var team = identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            partial.register(registry, team);
            derived.register(registry, team);
            setUpEnsemble(
                    registry, team, "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            var usd = LlmSpendStore.Currency.USD;
            var unit = BigDecimal.ONE;
            var price = new LlmSpendStore.Price(usd, unit, null, unit, unit);
            for (String id : List.of("panel", "judge", "control"))
                durable.spend().replacePricing(id, id, 0, price);
            for (String id : List.of("partial", "derived"))
                durable.spend().replacePricing(id, "actual-model", 0, price);
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.valueOf(12)));

            var now = Instant.now().getEpochSecond();
            var callers = stores.require(LlmCallerStore.class);
            var jwt = new LocalJwtService(Optional.of("test-only-projection-key-longer-than-32"));
            var bearers = new HashMap<String, String>();
            // Both missing-count cases leave room for one admission after the first report. The fully reported pair
            // fills its window.
            for (var item : Map.of("joint", 6L, "partial", 21L, "derived", 64L).entrySet()) {
                var id = item.getKey();
                var token = new ApiTokenRecord(
                        id, owner.id(), id, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
                callers.issue(token, Set.of(id, "control"));
                var quota = stores.require(LlmQuotaStore.class);
                quota.replace(
                        team,
                        LlmQuotaStore.Scope.CALLER,
                        id,
                        0,
                        new LlmQuotaStore.Limits(10L, 1L, null, direct ? item.getValue() : null));
                if (nested) {
                    // Each panel, judge and CCR follow-up makes a separate call even when retries are grouped.
                    quota.createPolicy(
                            team,
                            LlmQuotaPolicy.fromJson(
                                    """
                            {"name":"control-%1$s","match":{"caller_id":"%1$s"},"group_by":"caller",
                             "limits":{"rpd":2,"request_accounting":"request","window_type":"sliding"}}
                            """
                                            .formatted(id)));
                } else if (!direct)
                    quota.createPolicy(
                            team,
                            LlmQuotaPolicy.fromJson(
                                    """
                        {"name":"quota-%1$s","match":{"caller_id":"%1$s"},"group_by":"caller",
                         "limits":{"tpd":%2$d,"window_type":"sliding","token_accounting":"%3$s"}}
                        """
                                            .formatted(id, item.getValue(), tokenAccounting)));
                bearers.put(id, jwt.issueApiToken(token));
            }
            var snapshot =
                    JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores).load();
            var auth = new AuthService(
                    config,
                    jwt,
                    stores.require(ApiTokenStore.class),
                    identities,
                    new SessionTokenService(stores.require(SessionTokenStore.class)));
            var metrics = PlatformRuntimeMetrics.disabled();
            var settings = Map.of(
                    "CLEVER_LLM_ACCOUNTING_MODE",
                    mode,
                    "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE",
                    Boolean.toString(exclude));
            var settled = new CountDownLatch(6);
            durable.observeSettledUsage(ignored -> settled.countDown());
            long visible;
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var store = LlmAsyncUsageStore.fromSettings(durable, queue, prices, config, metrics, settings);
                    var adapter = new OpenAiChatAdapter(transport, timeout, 65536, 65536, metrics, store)) {
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        callers,
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        () -> snapshot,
                        store);
                var router = new Router();
                LlmHttpPluginSnapshot.configure(
                        router, icu.funkye.clever.plugins.PluginPipeline.disabled(), () -> snapshot);
                new OpenAiApi(access, adapter, 65536, cipher).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    assertThat(gateway.post(CHAT, "not-a-token", QUESTION).statusCode())
                            .isEqualTo(401);
                    assertThat(gateway.post(CHAT, bearers.get("partial"), QUESTION)
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(calls).isEmpty();
                    visible = overlap(gateway, bearers, partial, derived);
                    assertThat(settled.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(calls).containsExactly("panel", "judge");
                    partial.verifyCalls();
                    derived.verifyCalls();
                    for (String id : List.of("derived", "partial", "joint")) {
                        if (allowControl && !"derived".equals(id)) {
                            var allowed = gateway.post(CHAT, bearers.get(id), CONTROL);
                            assertThat(reportedTotal(allowed)).isEqualTo(3);
                        }
                        var blocked = gateway.post(CHAT, bearers.get(id), CONTROL);
                        assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(429);
                        var scope = blocked.headers().firstValue("x-ratelimit-scope");
                        if (direct) assertThat(scope).contains("daily_tokens");
                        else {
                            assertThat(scope).isEmpty();
                            assertThat(blocked.headers().firstValue("retry-after"))
                                    .isPresent();
                            assertThat(blocked.body()).contains("quota_exceeded");
                        }
                        assertThat(blocked.headers().allValues(ESTIMATE)).isEmpty();
                    }
                    assertThat(calls).hasSize(allowControl ? 4 : 2);
                    if (allowControl) assertThat(calls.subList(2, calls.size())).containsOnly("control");
                }
            }
            verifySettlements(durable, team, visible, allowControl, exports);
        } finally {
            upstream.stop(0);
        }
    }

    private static void setUpEnsemble(LlmRegistry registry, String team, String url) throws Exception {
        for (String id : List.of("panel", "judge", "control"))
            registry.createProvider(
                    new LlmRegistry.Provider(id, team, id, url, "openai", true, true, 0), "synthetic-" + id);
        registry.createModel(new LlmRegistry.Model("control", team, "control", "control", "control", true, 0));
        registry.createModel(new LlmRegistry.Model("joint", team, "joint", "panel", "panel", true, 0));
        registry.replaceFallbacks(
                team, "joint", new LlmRegistry.Fallbacks(0, List.of(new LlmRegistry.Target("judge", "judge"))));
        var ensemble = new LlmChatEnsemble.Settings(List.of("panel"), "judge", 1, false, true);
        registry.replaceChatPolicy(
                team, "joint", new LlmRegistry.ChatPolicy(0, null, 0, null, null, null, null, ensemble));
    }

    private static long overlap(
            NettyHttp1TestServer gateway, Map<String, String> bearers, MeteredChat partial, MeteredChat derived)
            throws Exception {
        var pending = new FutureTask<>(() -> gateway.post(CHAT, bearers.get("partial"), partial.question()));
        Thread.startVirtualThread(pending);
        try {
            // Hold the second relay after the provider returned zero output and no input count.
            try {
                partial.awaitFinalRelay();
            } catch (AssertionError timeout) {
                if (pending.isDone()) {
                    var early = pending.get();
                    assertThat(early.statusCode()).as(early.body()).isEqualTo(200);
                }
                throw timeout;
            }
            var joint = gateway.post(CHAT, bearers.get("joint"), QUESTION);
            assertThat(joint.statusCode()).as(joint.body()).isEqualTo(200);
            assertThat(joint.headers().allValues(ESTIMATE)).isEmpty();
            assertThat(joint.body()).contains("approved answer").doesNotContain("private proposal");
            assertThat(JSON.readTree(joint.body()).has("usage")).isFalse();
            assertThat(reportedTotal(gateway.post(CHAT, bearers.get("derived"), derived.question())))
                    .isEqualTo(64);
            assertThat(pending.isDone()).isFalse();
        } finally {
            partial.release();
        }
        var response = pending.get(6, TimeUnit.SECONDS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().allValues(ESTIMATE)).containsExactly("true");
        var usage = JSON.readTree(response.body()).path("usage");
        assertThat(usage.path("completion_tokens").asLong(-1)).isEqualTo(3);
        return usage.path("total_tokens").asLong(-1);
    }

    private static long reportedTotal(HttpResponse<String> reply) {
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
        assertThat(reply.headers().allValues(ESTIMATE)).isEmpty();
        return JSON.readTree(reply.body()).at("/usage/total_tokens").asLong(-1);
    }

    private static void verifySettlements(
            JdbcLlmUsageStore durable, String team, long visible, boolean allowControl, LlmCloudUsageCapture exports)
            throws Exception {
        for (var item : Map.of("joint", 5L, "partial", 20L, "derived", 64L).entrySet()) {
            var id = item.getKey();
            var usage = durable.aggregate(team, id, id);
            assertThat(usage.attempts()).isEqualTo(2);
            assertThat(usage.succeeded()).isEqualTo(2);
            assertThat(usage.pending()).isZero();
            assertThat(usage.reported()).isEqualTo("derived".equals(id) ? 2 : 1);
            var reported = BigDecimal.valueOf(item.getValue());
            if ("derived".equals(id)) {
                assertThat(usage.estimates().attempts()).isZero();
                assertThat(usage.estimates().total()).isNull();
                assertThat(usage.total()).isEqualByComparingTo(reported);
            } else {
                assertThat(usage.estimates().attempts()).isOne();
                assertThat(usage.estimates().total()).isPositive();
                assertThat(usage.total().subtract(usage.estimates().total())).isEqualByComparingTo(reported);
                assertThat(usage.estimates().input()).isPositive();
                if ("partial".equals(id)) {
                    assertThat(usage.estimates().output()).isZero();
                    assertThat(usage.total().longValueExact()).isEqualTo(visible);
                } else assertThat(usage.estimates().output()).isPositive();
            }
        }
        // Two uncertain holds survive token exclusion. Only reported attempts can post an amount.
        var spend = durable.spend().totals(team, null, null, null);
        assertThat(spend).singleElement().satisfies(total -> {
            assertThat(total.held()).isZero();
            assertThat(total.uncertain()).isEqualByComparingTo("2");
            assertThat(total.estimated()).isEqualByComparingTo(allowControl ? "0.000095" : "0.000089");
        });
        var delivered = exports.finish(allowControl ? 8 : 6);
        assertThat(delivered.toString())
                .doesNotContain("private question", "private proposal", "synthetic-", "fixture-credential", team);
        assertThat(delivered)
                .filteredOn(
                        event -> "estimated".equals(event.path("usage_state").asText()))
                .hasSize(2)
                .allSatisfy(event -> {
                    assertThat(event.has("total_tokens")).isFalse();
                    assertThat(event.path("estimated_total_tokens").asLong(-1)).isPositive();
                });
        assertThat(delivered)
                .filteredOn(event ->
                        "provider_reported".equals(event.path("usage_state").asText()))
                .extracting(event -> event.path("total_tokens").asLong(-1))
                .containsExactlyInAnyOrderElementsOf(
                        allowControl ? List.of(5L, 20L, 20L, 44L, 3L, 3L) : List.of(5L, 20L, 20L, 44L));
    }
}
