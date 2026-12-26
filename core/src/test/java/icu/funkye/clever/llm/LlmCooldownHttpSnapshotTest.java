package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LlmCooldownHttpSnapshotTest {
    @Test
    void budgetRefusalAfterAnAccountCooldownSkipReportsTheLastCandidatesOwnRule() throws Exception {
        String url = "jdbc:h2:mem:llm-account-skip-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        verifyBudgetAfterAccountSkip(LlmSnapshotCallerTest.config(url));
    }

    @Test
    void cooldownPublicationDuringFailoverKeepsInFlightHooksAndFreshAccountSelection() throws Exception {
        String url = "jdbc:h2:mem:llm-cooldown-http-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        verify(LlmSnapshotCallerTest.config(url));
    }

    static void verify(CleverConfig config) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 18);
        String provider = "cooldown-provider-" + suffix;
        String modelId = "cooldown-model-" + suffix;
        String modelAlias = "cooldown-chat-" + suffix;
        var preEntered = new CountDownLatch(1);
        var releasePre = new CountDownLatch(1);
        var blockPre = new AtomicBoolean(true);
        var acceptPrimary = new AtomicBoolean(true);
        var secondaryEntered = new CountDownLatch(1);
        var releaseSecondary = new CountDownLatch(1);
        var hits = Collections.synchronizedList(new ArrayList<String>());
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                hits.add(authorization);
                exchange.getRequestBody().readAllBytes();
                if ("Bearer primary-secret".equals(authorization) && !acceptPrimary.get()) {
                    byte[] body = "{\"error\":{\"code\":\"rate_limit_exceeded\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.getResponseHeaders().set("Retry-After", "60");
                    exchange.sendResponseHeaders(429, body.length);
                    exchange.getResponseBody().write(body);
                    return;
                }
                if ("Bearer secondary-secret".equals(authorization) && secondaryEntered.getCount() != 0) {
                    secondaryEntered.countDown();
                    try {
                        if (!releaseSecondary.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("gate timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                byte[] body = ("{\"id\":\"ok\",\"object\":\"chat.completion\",\"created\":1,"
                                + "\"model\":\"upstream\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":2,"
                                + "\"completion_tokens\":1,\"total_tokens\":3}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-cooldown-signing-key"));
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + suffix, null, null, "hash", true, List.of());
            var team = identities
                    .createTeam("team-" + suffix, "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            LlmRegistry.PLATFORM,
                            provider,
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "primary-secret");
            var model = new LlmRegistry.Model(modelId, LlmRegistry.PLATFORM, modelAlias, provider, "upstream", true, 0);
            registry.createModel(model);
            registry.grantModel(model.id(), team);
            var granted = registry.models(team, "", 10).getFirst();
            registry.replaceFallbacks(
                    LlmRegistry.PLATFORM,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            new LlmHealthPolicy(1, 10_000)));
            stores.require(LlmProviderAccountStore.class)
                    .replaceSecondary(provider, 0, 0, true, true, "secondary-secret");
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller-" + suffix,
                    "bootstrap",
                    "caller-" + suffix,
                    Set.of("llm.invoke"),
                    Set.of(team),
                    true,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, Set.of(granted.id()));
            var runtime = stores.require(PluginRuntimeStore.class);
            try (var restoreGlobal = GlobalPluginFixture.capture(config)) {
                runtime.setGloballyEnabled(true, "test");
                var pre = new AtomicInteger();
                var post = new AtomicInteger();
                var paths = Collections.synchronizedList(new ArrayList<String>());
                var plugin = new CleverPlugin() {
                    public String name() {
                        return "cooldown-http-test-" + suffix;
                    }

                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                    }

                    public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                        paths.add("pre " + context.path());
                        pre.incrementAndGet();
                        if (blockPre.compareAndSet(true, false)) {
                            preEntered.countDown();
                            try {
                                if (!releasePre.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("pre gate timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        return PluginDecision.allow(context.headers());
                    }

                    public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                        paths.add("post " + context.path());
                        post.incrementAndGet();
                        return PluginDecision.allow(context.responseHeaders());
                    }
                };
                var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
                var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
                try (var snapshot = new BoundedSnapshot<>(
                                loader::load,
                                Duration.ofMillis(100),
                                Duration.ofSeconds(5),
                                JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                                Duration.ofSeconds(40),
                                JdbcLlmCompositeSnapshotLoader.Snapshot::preparePublication);
                        var pipeline = new PluginPipeline(
                                new PluginRegistry(true, List.of(plugin), runtime),
                                new PluginExecutionSettings(Duration.ofSeconds(12), Duration.ofSeconds(14), 4));
                        var prices = new LlmPriceSnapshot(durable);
                        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                        var async = new LlmAsyncUsageStore(durable, queue, prices);
                        var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                        var adapter = new OpenAiChatAdapter(
                                transport,
                                Duration.ofSeconds(10),
                                65536,
                                65536,
                                PlatformRuntimeMetrics.disabled(),
                                async)) {
                    snapshot.start();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        try {
                            snapshot.get();
                            break;
                        } catch (BoundedSnapshot.SnapshotUnavailableException pending) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(20);
                        }
                    }
                    var auth = new AuthService(
                            LlmDataPlaneJdbcIsolationTest.bootstrapConfig(),
                            jwt,
                            stores.require(ApiTokenStore.class),
                            identities,
                            new SessionTokenService(stores.require(SessionTokenStore.class)));
                    var callers = LlmCallerAccess.fromSystemWithSnapshot(
                            auth,
                            stores.require(LlmCallerStore.class),
                            new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                            LlmOidcCallers.disabled(),
                            registry,
                            stores.require(LlmProviderAccountStore.class),
                            snapshot::get,
                            async);
                    var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), pipeline);
                    LlmHttpPluginSnapshot.configure(router, pipeline, snapshot::get);
                    new OpenAiApi(callers, adapter, 65536).register(router);
                    LlmUrlRewrites.configure(router, LlmUrlRewritesTest.CHAT);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        String bearer = jwt.issueApiToken(token);
                        String chat = "{\"model\":\"" + modelAlias
                                + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
                        var initial = snapshot.get();
                        var selectedRoute = initial.routes()
                                .resolve(token.jti(), team, modelAlias)
                                .getFirst();
                        var accountStore = stores.require(LlmProviderAccountStore.class);
                        var primary = initial.routes()
                                .accountPlan(selectedRoute)
                                .choices()
                                .getFirst();
                        accountStore.limited(selectedRoute, primary, 60_000, "rate_limited");
                        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (snapshot.get() == initial) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(20);
                        }
                        var cooled = snapshot.get();
                        assertThat(cooled.routes()
                                        .accountPlan(selectedRoute)
                                        .choices()
                                        .getFirst()
                                        .cooldownRemainingMillis())
                                .isPositive();
                        var preFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                            try {
                                return gateway.post("/v1/chat/completions", bearer, chat);
                            } catch (Exception error) {
                                throw new java.util.concurrent.CompletionException(error);
                            }
                        });
                        assertThat(preEntered.await(5, TimeUnit.SECONDS)).isTrue();
                        try (var connection = DriverManager.getConnection(
                                        config.databaseUrl(), config.databaseUser(), config.databasePassword());
                                var clear = connection.prepareStatement(
                                        "DELETE FROM clever_llm_provider_account_limit WHERE provider_id=? AND account_id=?")) {
                            clear.setString(1, provider);
                            clear.setString(2, provider);
                            assertThat(clear.executeUpdate()).isOne();
                        }
                        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (snapshot.get() == cooled) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(20);
                        }
                        assertThat(cooled.samePolicyGeneration(snapshot.get())).isTrue();
                        assertThat(snapshot.get()
                                        .routes()
                                        .accountPlan(selectedRoute)
                                        .choices()
                                        .getFirst()
                                        .cooldownRemainingMillis())
                                .isZero();
                        releasePre.countDown();
                        var cleared = preFlight.get(5, TimeUnit.SECONDS);
                        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
                        assertThat(hits).containsExactly("Bearer primary-secret");
                        acceptPrimary.set(false);
                        var before = snapshot.get();
                        var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                            try {
                                return gateway.post("/v1/chat/completions", bearer, chat);
                            } catch (Exception error) {
                                throw new java.util.concurrent.CompletionException(error);
                            }
                        });
                        assertThat(secondaryEntered.await(5, TimeUnit.SECONDS)).isTrue();
                        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (snapshot.get() == before) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(20);
                        }
                        assertThat(before.samePolicyGeneration(snapshot.get())).isTrue();
                        releaseSecondary.countDown();
                        var first = inFlight.get(5, TimeUnit.SECONDS);
                        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
                        assertThat(gateway.post("/v1/chat/completions", bearer, chat)
                                        .statusCode())
                                .isEqualTo(200);
                        assertThat(hits)
                                .containsExactly(
                                        "Bearer primary-secret",
                                        "Bearer primary-secret",
                                        "Bearer secondary-secret",
                                        "Bearer secondary-secret");
                        assertThat(pre).hasValue(3);
                        assertThat(post).hasValue(3);
                        assertThat(gateway.post("/chat", bearer, chat).statusCode())
                                .isEqualTo(200);
                        assertThat(hits).hasSize(5).endsWith("Bearer secondary-secret");
                        assertThat(pre).hasValue(4);
                        assertThat(post).hasValue(4);
                        assertThat(paths).endsWith("pre /v1/chat/completions", "post /v1/chat/completions");
                    }
                }
            }
        } finally {
            releasePre.countDown();
            releaseSecondary.countDown();
            upstream.stop(0);
        }
    }

    /** Restore the exact pre-test global row even when the HTTP test fails. */
    record GlobalPluginFixture(CleverConfig config, Boolean enabled, Long updatedAt, String updatedBy)
            implements AutoCloseable {
        static GlobalPluginFixture capture(CleverConfig config) throws Exception {
            try (var connection = DriverManager.getConnection(
                            config.databaseUrl(), config.databaseUser(), config.databasePassword());
                    var query = connection.prepareStatement(
                            "SELECT globally_enabled,updated_at,updated_by FROM clever_plugin_runtime_global WHERE runtime_key='global'");
                    var rows = query.executeQuery()) {
                return rows.next()
                        ? new GlobalPluginFixture(config, rows.getBoolean(1), rows.getLong(2), rows.getString(3))
                        : new GlobalPluginFixture(config, null, null, null);
            }
        }

        public void close() throws Exception {
            try (var connection = DriverManager.getConnection(
                    config.databaseUrl(), config.databaseUser(), config.databasePassword())) {
                connection.setAutoCommit(false);
                try (var delete = connection.prepareStatement(
                        "DELETE FROM clever_plugin_runtime_global WHERE runtime_key='global'")) {
                    delete.executeUpdate();
                }
                if (enabled != null) {
                    try (var insert = connection.prepareStatement(
                            "INSERT INTO clever_plugin_runtime_global(runtime_key,globally_enabled,updated_at,updated_by) VALUES('global',?,?,?)")) {
                        insert.setBoolean(1, enabled);
                        insert.setLong(2, updatedAt);
                        insert.setString(3, updatedBy);
                        insert.executeUpdate();
                    }
                }
                connection.commit();
            }
        }
    }
    /**
     * A candidate skipped inside the inference loop because all of its accounts are cooling down is not a
     * budget refusal. The primary's accounts are limited, and the other two candidates are refused by their own
     * budgets. The last candidate's own rule is reported; the first skipped or refused rule must not replace it.
     */
    static void verifyBudgetAfterAccountSkip(CleverConfig config) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 18);
        String pooled = "skip-provider-" + suffix;
        String modelId = "skip-model-" + suffix;
        String modelAlias = "skip-chat-" + suffix;
        String backup = "skip-backup-" + suffix;
        String last = "skip-last-" + suffix;
        var hits = Collections.synchronizedList(new ArrayList<String>());
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                hits.add(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getRequestBody().readAllBytes();
                byte[] body = ("{\"id\":\"ok\",\"object\":\"chat.completion\",\"created\":1,"
                                + "\"model\":\"upstream\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                                + "\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":2,"
                                + "\"completion_tokens\":1,\"total_tokens\":3}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-llm-cooldown-signing-key"));
        try (var backend = new JdbcStorageBackend(config, cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner-" + suffix, null, null, "hash", true, List.of());
            var team = identities
                    .createTeam("team-" + suffix, "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            String origin = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
            registry.createProvider(
                    new LlmRegistry.Provider(pooled, LlmRegistry.PLATFORM, pooled, origin, "openai", true, true, 0),
                    "primary-secret");
            registry.createProvider(
                    new LlmRegistry.Provider(backup, LlmRegistry.PLATFORM, backup, origin, "openai", true, true, 0),
                    "backup-secret");
            registry.createProvider(
                    new LlmRegistry.Provider(last, LlmRegistry.PLATFORM, last, origin, "openai", true, true, 0),
                    "last-secret");
            var model = new LlmRegistry.Model(modelId, LlmRegistry.PLATFORM, modelAlias, pooled, "upstream", true, 0);
            registry.createModel(model);
            registry.grantModel(model.id(), team);
            var granted = registry.models(team, "", 10).getFirst();
            registry.replaceFallbacks(
                    LlmRegistry.PLATFORM,
                    model.id(),
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(
                                    new LlmRegistry.Target(backup, "upstream"),
                                    new LlmRegistry.Target(last, "upstream")),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            new LlmHealthPolicy(1, 10_000)));
            stores.require(LlmProviderAccountStore.class)
                    .replaceSecondary(pooled, 0, 0, true, true, "secondary-secret");
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller-" + suffix,
                    "bootstrap",
                    "caller-" + suffix,
                    Set.of("llm.invoke"),
                    Set.of(team),
                    true,
                    now,
                    now + 3600,
                    null);
            stores.require(LlmCallerStore.class).issue(token, Set.of(granted.id()));
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = durable.spend();
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            // Configured order: primary (day), backup (week), last (month). Every target budget is exhausted.
            var periods = List.of(LlmSpendStore.Period.DAY, LlmSpendStore.Period.WEEK, LlmSpendStore.Period.MONTH);
            var providers = List.of(pooled, backup, last);
            for (int i = 0; i < providers.size(); i++) {
                spend.replacePricing(providers.get(i), "upstream", 0, price);
                spend.createConditionalBudget(
                        team,
                        new LlmQuotaPolicy.Match(null, null, providers.get(i)),
                        new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ZERO, periods.get(i), "UTC"));
            }
            // A refreshed reference replaces the timed snapshot: no scheduler, sleep or identity comparison.
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var snapshot = new AtomicReference<>(loader.load());
            try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var prices = new LlmPriceSnapshot(durable);
                    var usage = new LlmAsyncUsageStore(durable, queue, prices);
                    var transport = new ApacheLlmTransport(4, Duration.ofSeconds(5));
                    var adapter = new OpenAiChatAdapter(
                            transport, Duration.ofSeconds(5), 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                var auth = new AuthService(
                        LlmDataPlaneJdbcIsolationTest.bootstrapConfig(),
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var callers = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        usage);
                var router = new Router();
                new OpenAiApi(callers, adapter, 65536).register(router);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String bearer = jwt.issueApiToken(token);
                    String chat = "{\"model\":\"" + modelAlias
                            + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";
                    // Before any cooldown every candidate is budget-refused, so the primary's rule is reported.
                    assertBudgetReset(gateway.post("/v1/chat/completions", bearer, chat), LlmSpendStore.Period.DAY);
                    var route = snapshot.get()
                            .routes()
                            .resolve(token.jti(), team, modelAlias)
                            .getFirst();
                    var plan = snapshot.get().routes().accountPlan(route);
                    assertThat(plan.pooled()).isTrue();
                    assertThat(plan.choices()).hasSize(2);
                    // Both accounts of the primary. The cooldown outlives the test, so it cannot lapse midway.
                    for (var selection : plan.choices())
                        stores.require(LlmProviderAccountStore.class)
                                .limited(route, selection, 300_000, "rate_limited");
                    snapshot.set(loader.load());
                    for (var selection :
                            snapshot.get().routes().accountPlan(route).choices())
                        assertThat(selection.cooldownRemainingMillis()).isPositive();
                    // The primary is skipped inside the loop, which is not a budget refusal: two refusals of
                    // three examined candidates keep the last candidate's own rule, not the first one's.
                    assertBudgetReset(gateway.post("/v1/chat/completions", bearer, chat), LlmSpendStore.Period.MONTH);
                    assertThat(hits).isEmpty();
                }
            }
            assertThat(durable.aggregate(team, null, null).attempts()).isZero();
        } finally {
            upstream.stop(0);
        }
    }

    private static void assertBudgetReset(HttpResponse<String> response, LlmSpendStore.Period period) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(429);
        assertThat(response.body()).contains("budget_exceeded");
        assertThat(response.headers().firstValue("x-clever-budget-period"))
                .as("budget period")
                .contains(period.wireName());
        assertThat(response.headers()
                        .firstValueAsLong("x-clever-budget-resets-at-ms")
                        .orElseThrow())
                .isPositive();
        assertThat(response.headers().firstValueAsLong("retry-after").orElseThrow())
                .isPositive();
    }
}
