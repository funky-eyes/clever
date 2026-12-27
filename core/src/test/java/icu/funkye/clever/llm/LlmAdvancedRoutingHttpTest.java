package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class LlmAdvancedRoutingHttpTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final int LIMIT = 65536;
    private static final int BUFFERED_LIMIT = 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("only-a-test-advanced-routing-signing-key"));

    private enum Scenario {
        ROUTING,
        SESSIONS,
        STREAMING_JUDGE,
        SCREENED_JUDGE,
        BUFFERED_USAGE
    }

    @Test
    @Timeout(30)
    void routesAndJudgesUsingAuthorizedMeteredTargetsOnRealHttp() throws Exception {
        exercise(Scenario.ROUTING);
    }

    @Test
    @Timeout(30)
    void keepsOnlySuccessfulSemanticSessionsForTheCurrentCallerAndPolicy() throws Exception {
        exercise(Scenario.SESSIONS);
    }

    @Test
    @Timeout(30)
    void streamsOnlyTheGuardedJudgeAndReconcilesEveryAttempt() throws Exception {
        exercise(Scenario.STREAMING_JUDGE);
    }

    @Test
    @Timeout(30)
    void bufferedJudgeTotalsRequireConsentAndDoNotChangeBilling() throws Exception {
        exercise(Scenario.BUFFERED_USAGE);
    }

    @Test
    @Timeout(30)
    void screensTheCompleteJudgeStreamBeforeRelayingUsageOrDone() throws Exception {
        exercise(Scenario.SCREENED_JUDGE);
    }

    private static void exercise(Scenario scenario) throws Exception {
        try (var fixture = new Upstream();
                var transport = new ApacheLlmTransport(4, TIMEOUT)) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(8);
            try (var db = new HikariDataSource(config)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var identities = new JdbcIdentityStore(db);
                identities.ensureBuiltInRoles();
                var owner = identities.createUser("routing-owner", null, null, "hash", false, List.of());
                var team = identities
                        .createTeam("routing-team", "", owner.id(), List.of())
                        .id();
                var registry = new JdbcLlmRegistry(
                        db,
                        SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
                var general = provider(registry, team, fixture, "general");
                var expert = provider(registry, team, fixture, "expert");
                var judge = provider(registry, team, fixture, "judge");
                var vectors = provider(registry, team, fixture, "vectors");
                var chat = new LlmRegistry.Model(id(), team, "chat", general, "general", true, 0);
                var embedding = new LlmRegistry.Model(
                        id(), team, "embedding", vectors, "vector-model", true, 0, LlmRegistry.Capability.EMBEDDINGS);
                registry.createModel(chat);
                registry.createModel(embedding);
                registry.replaceFallbacks(
                        team,
                        chat.id(),
                        new LlmRegistry.Fallbacks(
                                0,
                                List.of(
                                        new LlmRegistry.Target(expert, "expert"),
                                        new LlmRegistry.Target(judge, "judge")),
                                LlmRegistry.RoutingStrategy.FAILOVER,
                                1,
                                scenario == Scenario.BUFFERED_USAGE
                                        ? new LlmRetryPolicy(2, 2, 0, Set.of(429, 503), 0)
                                        : LlmRetryPolicy.DEFAULT));
                var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
                long now = Instant.now().getEpochSecond();
                var manager = sessions.issue(JWT, owner.id(), null, owner.version(), now, now + 3600)
                        .token();
                var auth = new AuthService(
                        CleverConfig.fromSystem(), JWT, new JdbcApiTokenStore(db), identities, sessions);
                var usage = new JdbcLlmUsageStore(db);
                var quota = new JdbcLlmQuotaStore(db);
                var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                String authorized = token(registry, owner.id(), team, Set.of(chat.id(), embedding.id()));
                String chatOnly = token(registry, owner.id(), team, Set.of(chat.id()));
                String outsider = token(registry, owner.id(), team, Set.of(embedding.id()));
                int maxResponse = scenario == Scenario.BUFFERED_USAGE ? BUFFERED_LIMIT : LIMIT;
                try (var adapter = new OpenAiChatAdapter(
                        transport, TIMEOUT, LIMIT, maxResponse, PlatformRuntimeMetrics.disabled(), usage)) {
                    var router = new Router();
                    var access = new LlmCallerAccess(auth, registry, target);
                    if (scenario == Scenario.SCREENED_JUDGE) {
                        var inspector = new LlmExternalChatInspector(
                                transport,
                                target,
                                java.net.URI.create(fixture.origin() + "/v1/moderations"),
                                java.net.URI.create(fixture.origin() + "/v2/guard"),
                                java.net.URI.create(fixture.origin()));
                        new OpenAiApi(
                                        access,
                                        adapter,
                                        LIMIT,
                                        LIMIT,
                                        null,
                                        icu.funkye.clever.observability.TelemetryTracer.disabled(),
                                        new LlmChatGuardrails(inspector))
                                .register(router);
                    } else new OpenAiApi(access, adapter, LIMIT).register(router);
                    new LlmManagementApi(
                                    auth,
                                    registry,
                                    target,
                                    new AuditTrailService(new JdbcAuditTrailStore(db), identities))
                            .register(router, usage, quota);
                    try (var gateway = new NettyHttp1TestServer(router)) {
                        if (scenario == Scenario.BUFFERED_USAGE) {
                            checkBufferedTotals(
                                    gateway,
                                    fixture,
                                    registry,
                                    usage,
                                    team,
                                    chat,
                                    general,
                                    expert,
                                    judge,
                                    authorized,
                                    manager);
                            return;
                        }
                        if (scenario == Scenario.SCREENED_JUDGE) {
                            checkScreenedJudge(
                                    gateway,
                                    fixture,
                                    registry,
                                    usage,
                                    team,
                                    chat,
                                    general,
                                    expert,
                                    judge,
                                    authorized,
                                    outsider,
                                    manager);
                            return;
                        }
                        if (scenario == Scenario.STREAMING_JUDGE) {
                            checkStreamJudge(
                                    gateway,
                                    fixture,
                                    registry,
                                    usage,
                                    quota,
                                    team,
                                    chat,
                                    general,
                                    expert,
                                    judge,
                                    authorized,
                                    outsider,
                                    manager);
                            return;
                        }
                        if (scenario == Scenario.SESSIONS) {
                            checkSemanticSessions(
                                    gateway,
                                    fixture,
                                    registry,
                                    usage,
                                    team,
                                    owner.id(),
                                    chat,
                                    embedding,
                                    general,
                                    expert,
                                    vectors,
                                    authorized,
                                    chatOnly,
                                    manager);
                            checkSessionStreams(gateway, fixture, usage, team, expert, authorized);
                            checkSessionAfterRelay(gateway, fixture, registry, chat, authorized);
                            return;
                        }
                        checkSemantic(
                                gateway,
                                fixture,
                                registry,
                                usage,
                                team,
                                chat,
                                embedding,
                                general,
                                expert,
                                vectors,
                                authorized,
                                chatOnly,
                                outsider);
                        checkEnsemble(
                                gateway,
                                fixture,
                                registry,
                                usage,
                                quota,
                                team,
                                chat,
                                general,
                                expert,
                                judge,
                                authorized);
                        checkClassifiers(
                                gateway, fixture, registry, usage, team, owner.id(), chat, general, expert, chatOnly);
                    }
                }
            }
        }
    }

    private static void checkSessionAfterRelay(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            LlmRegistry.Model chat,
            String bearer)
            throws Exception {
        var previous = registry.chatPolicy(chat.teamId(), chat.id());
        try (var remote = new LlmHeadroomContinuationHttpTest.MeteredChat("chat", false)) {
            var policy = new LlmRegistry.ChatPolicy(
                    previous.version(),
                    null,
                    0,
                    null,
                    null,
                    null,
                    previous.semanticRouting(),
                    null,
                    remote.sidecarOnly());
            registry.replaceChatPolicy(chat.teamId(), chat.id(), policy);
            var session = Map.of("X-Clever-Session-ID", List.of("after-relay"));
            int before = fixture.embeddingCalls.get();
            var first = gateway.post(CHAT, bearer, remote.question("technical"), session);
            assertThat(answer(first)).isEqualTo("expert answer");
            var pinned = gateway.post(CHAT, bearer, remote.question(), session);
            assertThat(answer(pinned)).isEqualTo("expert answer");
            assertThat(fixture.embeddingCalls).hasValue(before + 1);
            assertThat(fixture.sawSession).isFalse();
            assertThat(pinned.headers().allValues("X-Clever-Usage-Estimated")).isEmpty();
            remote.verifySidecarOnly();
        }
    }

    private static void checkBufferedTotals(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String judge,
            String caller,
            String manager)
            throws Exception {
        var path = "/teams/" + team + "/llm/models/" + chat.id() + "/chat-policy";
        var settings = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 1).toJson();
        var command = JSON.createObjectNode()
                .put("version", registry.chatPolicy(team, chat.id()).version())
                .put("cache_ttl_seconds", 60)
                .putNull("guardrails")
                .putNull("semantic_routing");
        command.set("ensemble", settings);
        settings.put("aggregate_usage", 1);
        assertThat(gateway.put(path, manager, command.toString()).statusCode()).isEqualTo(400);
        settings.remove("aggregate_usage");
        assertThat(gateway.put(path, manager, command.toString()).statusCode()).isEqualTo(200);
        var unit = java.math.BigDecimal.ONE;
        var price = new LlmSpendStore.Price(LlmSpendStore.Currency.USD, unit, null, unit, unit);
        usage.spend().replacePricing(general, "general", 0, price);
        usage.spend().replacePricing(expert, "expert", 0, price);
        usage.spend().replacePricing(judge, "judge", 0, price);
        var input = prompt("repeat this");
        var first = gateway.post(CHAT, caller, input);
        assertThat(answer(first)).isEqualTo("judge answer");
        assertThat(JSON.readTree(first.body()).at("/usage/total_tokens").longValue())
                .isEqualTo(5L);
        command.put("version", registry.chatPolicy(team, chat.id()).version());
        settings.put("aggregate_usage", true);
        var mixed = command.deepCopy();
        mixed.putObject("headroom")
                .put("api_base", fixture.origin())
                .put("ccr_retrieval", true)
                .put("aggregate_usage", true)
                .put("estimate_missing_usage", true);
        assertThat(LlmHeadroom.Config.parse(mixed.path("headroom")).estimateMissingUsage())
                .isTrue();
        var rejected = gateway.put(path, manager, mixed.toString());
        assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(400);
        assertThat(rejected.body()).contains("Invalid Chat policy");
        assertThat(registry.chatPolicy(team, chat.id()).version())
                .isEqualTo(command.path("version").longValue());
        assertThat(gateway.put(path, manager, command.toString()).statusCode()).isEqualTo(200);
        assertThat(gateway.put(path, manager, command.toString()).statusCode()).isEqualTo(409);
        assertThat(JSON.readTree(gateway.get(path, manager).body()).path("ensemble"))
                .isEqualTo(settings);
        var total = gateway.post(CHAT, caller, input);
        assertThat(answer(total)).isEqualTo("judge answer");
        var projection = JSON.readTree(total.body()).path("usage");
        assertThat(projection.path("prompt_tokens").longValue()).isEqualTo(9);
        assertThat(projection.path("completion_tokens").longValue()).isEqualTo(6);
        assertThat(projection.path("total_tokens").longValue()).isEqualTo(15);
        for (var response : List.of(first, total)) {
            var attempts = awaitAttempts(usage, team, response, 3);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::providerId).containsExactly(general, expert, judge);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::totalTokens).containsExactly(5L, 5L, 5L);
            assertThat(attempts).extracting(LlmUsageStore.Attempt::streaming).containsOnly(false);
            assertReported(usage, team, response, 3, 3, 15);
        }
        assertThat(usage.spend().totals(team, null, chat.id(), null))
                .singleElement()
                .satisfies(totals -> {
                    assertThat(totals.estimated()).isEqualByComparingTo("0.000030");
                    assertThat(totals.held()).isZero();
                    assertThat(totals.uncertain()).isZero();
                });
        // Pinned AISIX 3061a56f, ensemble_fans_out_to_panel_and_returns_judge_synthesis.
        fixture.bufferedReports.set(BufferedReports.REFERENCE);
        var reference = gateway.post(CHAT, caller, input);
        fixture.bufferedReports.set(BufferedReports.NORMAL);
        assertThat(answer(reference)).isEqualTo("judge answer");
        var visible = JSON.readTree(reference.body());
        assertThat(visible.path("model").textValue()).isEqualTo("chat");
        assertThat(visible.at("/usage/prompt_tokens").longValue()).isEqualTo(40);
        assertThat(visible.at("/usage/completion_tokens").longValue()).isEqualTo(29);
        assertThat(visible.at("/usage/total_tokens").longValue()).isEqualTo(69);
        assertThat(awaitAttempts(usage, team, reference, 3))
                .extracting(LlmUsageStore.Attempt::totalTokens)
                .containsExactly(16L, 16L, 37L);
        assertReported(usage, team, reference, 3, 3, 69);
        assertThat(usage.spend().totals(team, null, chat.id(), null))
                .singleElement()
                .satisfies(totals -> assertThat(totals.estimated()).isEqualByComparingTo("0.000099"));
        cancelBufferedJudge(gateway, fixture, usage, team, chat.id(), caller, input);
        fixture.expertOffline.set(true);
        var partial = gateway.post(CHAT, caller, input);
        fixture.expertOffline.set(false);
        assertThat(answer(partial)).isEqualTo("judge answer");
        assertThat(JSON.readTree(partial.body()).at("/usage/total_tokens").longValue())
                .isEqualTo(10L);
        assertThat(awaitAttempts(usage, team, partial, 3))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(general, expert, judge);
        assertReported(usage, team, partial, 3, 2, 10);
        for (var broken :
                List.of(BufferedReports.MISSING_PANEL, BufferedReports.MISSING_JUDGE, BufferedReports.MISSING_ALL)) {
            fixture.bufferedReports.set(broken);
            var missing = gateway.post(CHAT, caller, input);
            assertThat(answer(missing)).isEqualTo("judge answer");
            assertThat(missing.headers().allValues("X-Clever-Usage-Estimated")).isEmpty();
            assertThat(JSON.readTree(missing.body()).has("usage")).isFalse();
            int estimates = broken == BufferedReports.MISSING_ALL ? 3 : 1;
            assertThat(awaitAttempts(usage, team, missing, 3))
                    .filteredOn(record -> "estimated".equals(record.usageState()))
                    .hasSize(estimates);
            assertReported(usage, team, missing, 3, 3 - estimates, 5 * (3 - estimates));
        }
        fixture.bufferedReports.set(BufferedReports.EXCESS);
        var excess = gateway.post(CHAT, caller, input);
        assertThat(answer(excess)).isEqualTo("judge answer");
        assertThat(JSON.readTree(excess.body()).has("usage")).isFalse();
        fixture.bufferedReports.set(BufferedReports.LIMIT);
        var bounded = gateway.post(CHAT, caller, input);
        assertThat(answer(bounded)).isEqualTo("judge answer");
        assertThat(JSON.readTree(bounded.body()).has("usage")).isFalse();
        assertThat(bounded.body().length()).isLessThanOrEqualTo(BUFFERED_LIMIT);
        assertThat(awaitAttempts(usage, team, bounded, 3))
                .extracting(LlmUsageStore.Attempt::totalTokens)
                .containsExactly(5L, 5L, 5L);
        fixture.bufferedReports.set(BufferedReports.OVERSIZE);
        var oversized = gateway.post(CHAT, caller, input);
        assertThat(oversized.statusCode()).isEqualTo(502);
        assertThat(JSON.readTree(oversized.body()).has("usage")).isFalse();
        assertThat(awaitAttempts(usage, team, oversized, 3))
                .extracting(LlmUsageStore.Attempt::outcome)
                .containsOnly("SUCCESS");
        fixture.bufferedReports.set(BufferedReports.JUDGE_ERROR);
        var failed = gateway.post(CHAT, caller, input);
        assertThat(failed.statusCode()).isGreaterThanOrEqualTo(500);
        assertThat(JSON.readTree(failed.body()).has("usage")).isFalse();
        var paid = awaitAttempts(usage, team, failed, 3);
        assertThat(paid).extracting(LlmUsageStore.Attempt::providerId).containsExactly(general, expert, judge);
        assertThat(paid.getFirst().totalTokens()).isEqualTo(5L);
        assertThat(paid.get(1).totalTokens()).isEqualTo(5L);
        assertThat(paid.getLast().outcome()).isNotEqualTo("SUCCESS");
        assertReported(usage, team, failed, 3, 2, 10);
        // Even with two retries enabled for direct Chat, the 503 panel failure above cannot replay any member.
        for (String target : List.of("general", "expert", "judge")) {
            assertThat(fixture.chatCalls.get(target)).as(target).hasValue(12);
        }
    }

    private static void cancelBufferedJudge(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmUsageStore usage,
            String team,
            String model,
            String caller,
            String input)
            throws Exception {
        var before = usage.aggregate(team, null, model);
        fixture.bufferedReports.set(BufferedReports.WAIT_FOR_CANCEL);
        var abandoned = new java.util.concurrent.FutureTask<>(() -> gateway.post(CHAT, caller, input));
        Thread.startVirtualThread(abandoned);
        try {
            // The provider has both approved panel answers and has not sent response headers yet.
            assertThat(fixture.waitingJudge.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(abandoned.cancel(true)).isTrue();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            var after = usage.aggregate(team, null, model);
            while (after.pending() > 0 && System.nanoTime() - end < 0) {
                Thread.sleep(5);
                after = usage.aggregate(team, null, model);
            }
            assertThat(after.pending()).isZero();
            assertThat(after.requests()).isEqualTo(before.requests() + 1);
            assertThat(after.attempts()).isEqualTo(before.attempts() + 3);
            assertThat(after.clientClosed()).isEqualTo(before.clientClosed() + 1);
            assertThat(after.succeeded()).isEqualTo(before.succeeded() + 2);
            assertThat(after.total().subtract(before.total())).isEqualByComparingTo("10");
        } finally {
            fixture.releaseBuffered.countDown();
            fixture.bufferedReports.set(BufferedReports.NORMAL);
            abandoned.cancel(true);
        }
    }

    private static void checkScreenedJudge(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String judge,
            String caller,
            String outsider,
            String manager)
            throws Exception {
        var mode = new AtomicReference<>("allow");
        var checked = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var reviewed = "first private-marker";
        var release = new CountDownLatch(1);
        fixture.http.createContext("/review/moderations", exchange -> {
            try (exchange) {
                if (!"Bearer test-screening".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                var text = request.path("input").asText();
                checked.add(text);
                if (reviewed.equals(text) && mode.get().equals("deadline")) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    try {
                        release.await(8, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                var reply = JSON.createObjectNode();
                boolean deny = reviewed.equals(text) && mode.get().equals("threshold");
                reply.putArray("results")
                        .addObject()
                        .put("flagged", false)
                        .putObject("category_scores")
                        .put("violence", deny ? 0.5 : 0.49);
                Upstream.respond(exchange, reply);
            }
        });
        var body = JSON.createObjectNode()
                .put("version", registry.chatPolicy(team, chat.id()).version())
                .putNull("guardrails")
                .put("cache_ttl_seconds", 0);
        body.set("ensemble", new LlmChatEnsemble.Settings(List.of(general, expert), judge, 2, true).toJson());
        var external = LlmScreeningServiceTest.openAiOptions()
                .put("direction", "output")
                .put("credential", "test-screening");
        external.remove("fail_open");
        external.withObjectProperty("moderation")
                .put("endpoint", "https://127.0.0.1/review")
                .putObject("category_thresholds")
                .put("violence", 0.5);
        body.set("external_guardrails", external);
        var saved =
                gateway.put("/teams/" + team + "/llm/models/" + chat.id() + "/chat-policy", manager, body.toString());
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(saved.body()).doesNotContain("test-screening");
        var input = (tools.jackson.databind.node.ObjectNode) JSON.readTree(prompt("screen the stream"));
        input.put("stream", true).putObject("stream_options").put("include_usage", true);
        assertThat(gateway.post(CHAT, outsider, input.toString()).statusCode()).isEqualTo(403);
        assertThat(checked).isEmpty();
        try {
            for (String test : List.of("allow", "threshold", "deadline")) {
                checked.clear();
                mode.set(test);
                var answer = gateway.post(CHAT, caller, input.toString());
                assertThat(checked).containsExactlyInAnyOrder("general private-marker", "expert answer", reviewed);
                assertThat(checked.getLast()).isEqualTo(reviewed);
                assertThat(answer.body()).doesNotContain("test-screening", "general private-marker", "expert answer");
                if (test.equals("allow")) {
                    assertThat(answer.body()).contains("first ", "private-marker", "\"total_tokens\":16", "[DONE]");
                } else {
                    assertThat(answer.body())
                            .contains(test.equals("threshold") ? "guardrail_blocked" : "guardrail_unavailable")
                            .doesNotContain("first ", "private-marker", "prompt_tokens", "[DONE]");
                }
                assertThat(awaitAttempts(usage, team, answer, 3))
                        .extracting(LlmUsageStore.Attempt::totalTokens)
                        .containsExactly(5L, 5L, 6L);
            }
        } finally {
            release.countDown();
        }
        assertThat(fixture.chatCalls.get("judge")).hasValue(3);
    }

    private static void checkStreamJudge(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            JdbcLlmQuotaStore quota,
            String team,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String judge,
            String caller,
            String outsider,
            String manager)
            throws Exception {
        var path = "/teams/" + team + "/llm/models/" + chat.id() + "/chat-policy";
        var config = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 2)
                .toJson()
                .put("stream_judge", 1);
        var body = JSON.createObjectNode()
                .put("version", registry.chatPolicy(team, chat.id()).version())
                .put("cache_ttl_seconds", 0)
                .putNull("guardrails")
                .putNull("semantic_routing");
        body.set("ensemble", config);
        assertThat(gateway.put(path, manager, body.toString()).statusCode()).isEqualTo(400);
        config.put("stream_judge", true);
        assertThat(gateway.put(path, manager, body.toString()).statusCode()).isEqualTo(200);
        var current = gateway.get(path, manager);
        var saved = JSON.readTree(current.body());
        assertThat(saved.path("ensemble")).isEqualTo(config);
        var input = (tools.jackson.databind.node.ObjectNode) JSON.readTree(prompt("test the streaming judge"));
        input.put("stream", true).putObject("stream_options").put("include_usage", true);
        assertThat(gateway.post(CHAT, outsider, input.toString()).statusCode()).isEqualTo(403);
        assertThat(gateway.post(CHAT, caller, input.deepCopy().put("n", 2).toString())
                        .statusCode())
                .isEqualTo(400);
        var malformed = input.deepCopy();
        malformed.putObject("stream_options").put("include_usage", "true");
        assertThat(gateway.post(CHAT, caller, malformed.toString()).statusCode())
                .isEqualTo(400);
        assertThat(gateway.post(
                                CHAT,
                                caller,
                                input.deepCopy().put("stream", false).toString())
                        .statusCode())
                .isEqualTo(400);
        var history = input.deepCopy();
        history.withArrayProperty("messages").addObject().put("role", "user").put("content", "second");
        assertThat(gateway.post(CHAT, caller, history.toString()).statusCode()).isEqualTo(400);
        assertThat(fixture.chatCalls.values())
                .allSatisfy(counter -> assertThat(counter).hasValue(0));
        var unit = java.math.BigDecimal.ONE;
        var price = new LlmSpendStore.Price(LlmSpendStore.Currency.USD, unit, null, unit, unit);
        usage.spend().replacePricing(general, "general", 0, price);
        usage.spend().replacePricing(expert, "expert", 0, price);
        usage.spend().replacePricing(judge, "judge", 0, price);
        for (boolean disconnect : List.of(false, true)) {
            var release = new CountDownLatch(1);
            fixture.judgeHold.set(release);
            try {
                var response = gateway.postStream(CHAT, caller, input.toString(), Map.of());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("content-type").orElseThrow())
                        .startsWith("text/event-stream");
                try (var stream = new java.io.BufferedReader(
                        new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                    var first = stream.readLine();
                    assertThat(first).contains("first").doesNotContain("prompt_tokens", "proposed_answers");
                    assertThat(release.getCount()).isOne();
                    if (!disconnect) {
                        release.countDown();
                        var frames = stream.lines()
                                .filter(line -> line.startsWith("data: "))
                                .toList();
                        assertThat(frames.getLast()).isEqualTo("data: [DONE]");
                        assertThat(frames.stream()
                                        .filter(line -> line.contains("prompt_tokens"))
                                        .count())
                                .isOne();
                        var trailer =
                                JSON.readTree(frames.get(frames.size() - 2).substring(6));
                        assertThat(trailer.path("choices")).isEmpty();
                        assertThat(trailer.path("model").textValue()).isEqualTo("chat");
                        assertThat(trailer.at("/usage/prompt_tokens").longValue())
                                .isEqualTo(10);
                        assertThat(trailer.at("/usage/completion_tokens").longValue())
                                .isEqualTo(6);
                        assertThat(trailer.at("/usage/total_tokens").longValue())
                                .isEqualTo(16);
                    }
                }
                var records = awaitAttempts(usage, team, response, 3);
                assertThat(records)
                        .extracting(LlmUsageStore.Attempt::providerId)
                        .containsExactly(general, expert, judge);
                assertThat(records).extracting(LlmUsageStore.Attempt::streaming).containsExactly(false, false, true);
                assertThat(records.getLast().outcome()).isEqualTo(disconnect ? "CLIENT_CLOSED" : "SUCCESS");
                assertThat(records).extracting(LlmUsageStore.Attempt::ordinal).containsExactly(1, 2, 3);
                assertThat(records.getFirst().usageState()).isEqualTo("provider_reported");
                assertThat(records.get(1).usageState()).isEqualTo("provider_reported");
                var report = usage.identityUsage(
                                team,
                                0,
                                0,
                                response.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow(),
                                LlmUsageStore.AttributionGroup.USER,
                                1)
                        .getFirst();
                assertThat(report.requests()).isOne();
                assertThat(report.attempts()).isEqualTo(3L);
                if (!disconnect) {
                    assertThat(records)
                            .extracting(LlmUsageStore.Attempt::totalTokens)
                            .containsExactly(5L, 5L, 6L);
                    assertThat(report.reported()).isEqualTo(3L);
                    assertThat(report.estimated()).isZero();
                    assertThat(report.total()).isEqualByComparingTo("16");
                    assertThat(usage.spend().totals(team, null, chat.id(), null))
                            .singleElement()
                            .satisfies(totals -> {
                                assertThat(totals.estimated()).isEqualByComparingTo("0.000016");
                                assertThat(totals.held()).isZero();
                                assertThat(totals.uncertain()).isZero();
                            });
                } else {
                    assertThat(report.reported()).isEqualTo(2L);
                    assertThat(report.total()).isEqualByComparingTo("10");
                }
            } finally {
                release.countDown();
                fixture.judgeHold.set(null);
            }
        }
        assertThat(fixture.panelStreamOptions).isFalse();
        verifyJudgeReports(gateway, fixture, usage, team, caller, input.toString());
        int beforeChange = fixture.chatCalls.get("judge").get();
        var previous = registry.provider(team, judge).orElseThrow();
        fixture.onPanel.set(() -> {
            try {
                registry.updateProvider(previous, false, null);
            } catch (java.sql.SQLException error) {
                throw new AssertionError(error);
            }
        });
        var stale = gateway.post(CHAT, caller, input.toString());
        assertThat(registry.provider(team, judge).orElseThrow().version()).isGreaterThan(previous.version());
        assertThat(stale.statusCode()).as(stale.body()).isEqualTo(403);
        assertThat(fixture.chatCalls.get("judge")).hasValue(beforeChange);
        assertThat(awaitAttempts(usage, team, stale, 2))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(general, expert);
        fixture.expertOffline.set(true);
        int judges = fixture.chatCalls.get("judge").get();
        var quorum = gateway.post(CHAT, caller, input.toString());
        assertThat(quorum.statusCode()).isEqualTo(502);
        assertThat(fixture.chatCalls.get("judge")).hasValue(judges);
        assertThat(awaitAttempts(usage, team, quorum, 2))
                .extracting(LlmUsageStore.Attempt::outcome)
                .containsExactly("SUCCESS", "UPSTREAM_ERROR");
        config.put("min_successful", 1);
        registry.replaceChatPolicy(
                team,
                chat.id(),
                new LlmRegistry.ChatPolicy(
                        saved.get("version").longValue(),
                        null,
                        0,
                        null,
                        null,
                        null,
                        null,
                        LlmChatEnsemble.Settings.parse(config)));
        try {
            var partial = gateway.post(CHAT, caller, input.toString());
            assertThat(partial.body()).contains("\"total_tokens\":11", "[DONE]").doesNotContain("expert answer");
            assertThat(fixture.judgePayload.get()).doesNotContain("expert answer");
            var attempts = awaitAttempts(usage, team, partial, 3);
            assertThat(attempts)
                    .extracting(LlmUsageStore.Attempt::outcome)
                    .containsExactly("SUCCESS", "UPSTREAM_ERROR", "SUCCESS");
            assertThat(attempts.getFirst().totalTokens()).isEqualTo(5L);
            assertThat(attempts.getLast().totalTokens()).isEqualTo(6L);
        } finally {
            fixture.expertOffline.set(false);
        }
        var deniedOutput = new LlmChatGuardrails.Policy(
                LlmChatGuardrails.Mode.ENFORCE,
                List.of(new LlmChatGuardrails.Rule(
                        LlmChatGuardrails.Direction.OUTPUT, LlmChatGuardrails.Action.BLOCK, "first")));
        registry.replaceChatPolicy(
                team,
                chat.id(),
                new LlmRegistry.ChatPolicy(
                        registry.chatPolicy(team, chat.id()).version(),
                        deniedOutput,
                        0,
                        null,
                        null,
                        null,
                        null,
                        LlmChatEnsemble.Settings.parse(config)));
        var blocked = gateway.post(CHAT, caller, input.toString());
        assertThat(blocked.body())
                .contains("guardrail_blocked")
                .doesNotContain("[DONE]", "first", "private-marker", "prompt_tokens");
        assertThat(awaitAttempts(usage, team, blocked, 3))
                .extracting(LlmUsageStore.Attempt::totalTokens)
                .containsExactly(5L, 5L, 6L);
        var policy = new LlmChatGuardrails.Policy(
                LlmChatGuardrails.Mode.ENFORCE,
                List.of(new LlmChatGuardrails.Rule(
                        LlmChatGuardrails.Direction.OUTPUT, LlmChatGuardrails.Action.REDACT, "private-marker")));
        registry.replaceChatPolicy(
                team,
                chat.id(),
                new LlmRegistry.ChatPolicy(
                        registry.chatPolicy(team, chat.id()).version(),
                        policy,
                        0,
                        null,
                        null,
                        null,
                        null,
                        LlmChatEnsemble.Settings.parse(config)));
        input.remove("stream_options");
        var hidden = gateway.post(CHAT, caller, input.toString());
        assertThat(hidden.body()).contains("[REDACTED]", "[DONE]").doesNotContain("private-marker", "prompt_tokens");
        assertThat(fixture.judgePayload.get()).contains("[REDACTED]").doesNotContain("private-marker");
        input.putObject("stream_options").put("include_usage", false);
        var hiddenAgain = gateway.post(CHAT, caller, input.toString());
        assertThat(hiddenAgain.body())
                .contains("[REDACTED]", "[DONE]")
                .doesNotContain("private-marker", "prompt_tokens");
        assertThat(awaitAttempts(usage, team, hiddenAgain, 3))
                .extracting(LlmUsageStore.Attempt::totalTokens)
                .containsExactly(5L, 5L, 6L);
        assertThat(fixture.panelStreamOptions).isFalse();
        quota.replace(team, LlmQuotaStore.Scope.TARGET, judge, 0, new LlmQuotaStore.Limits(null, null, null, 1L));
        var last = gateway.post(CHAT, caller, input.toString());
        assertThat(last.body()).contains("[DONE]");
        assertThat(awaitAttempts(usage, team, last, 3).getLast().totalTokens()).isEqualTo(6);
        int before = fixture.chatCalls.get("judge").get();
        var denied = gateway.post(CHAT, caller, input.toString());
        assertThat(denied.statusCode()).as(denied.body()).isEqualTo(429);
        assertThat(fixture.chatCalls.get("judge")).hasValue(before);
        assertThat(awaitAttempts(usage, team, denied, 2))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(general, expert);
    }

    private static void verifyJudgeReports(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmUsageStore usage,
            String team,
            String caller,
            String input)
            throws Exception {
        try {
            for (var variant : List.of(
                    JudgeReports.MISSING,
                    JudgeReports.TRUNCATED,
                    JudgeReports.MISSING_DONE,
                    JudgeReports.REVERTED_CONFLICT,
                    JudgeReports.CONFLICT,
                    JudgeReports.MALFORMED)) {
                fixture.judgeReports.set(variant);
                var response = gateway.post(CHAT, caller, input);
                assertThat(response.body()).as(variant.name()).contains("first").doesNotContain("prompt_tokens");
                var attempts = awaitAttempts(usage, team, response, 3);
                var judge = attempts.getLast();
                if (variant == JudgeReports.MISSING
                        || variant == JudgeReports.CONFLICT
                        || variant == JudgeReports.REVERTED_CONFLICT) {
                    assertThat(response.body()).contains("[DONE]");
                    assertThat(judge.outcome()).isEqualTo("SUCCESS");
                    if (variant == JudgeReports.MISSING) {
                        assertThat(judge.usageState()).isEqualTo("estimated");
                    } else {
                        // A single-choice attempt still settles the adapter's last accepted report.
                        assertThat(attempts)
                                .extracting(LlmUsageStore.Attempt::totalTokens)
                                .containsExactly(5L, 5L, variant == JudgeReports.CONFLICT ? 7L : 6L);
                    }
                } else {
                    assertThat(response.body()).contains("upstream_error").doesNotContain("[DONE]");
                    assertThat(judge.outcome()).isEqualTo("UPSTREAM_ERROR");
                    if (variant == JudgeReports.MISSING_DONE) {
                        assertThat(judge.usageState()).isEqualTo("incomplete");
                        assertThat(judge.totalTokens()).isEqualTo(6L);
                    } else assertThat(judge.usageState()).isEqualTo("estimated_incomplete");
                }
            }
        } finally {
            fixture.judgeReports.set(JudgeReports.NORMAL);
        }
    }

    private static void checkSemanticSessions(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            String owner,
            LlmRegistry.Model chat,
            LlmRegistry.Model embedding,
            String general,
            String expert,
            String vectors,
            String authorized,
            String chatOnly,
            String manager)
            throws Exception {
        var initial = registry.fallbacks(team, chat.id());
        registry.replaceFallbacks(
                team,
                chat.id(),
                new LlmRegistry.Fallbacks(
                        initial.version(),
                        initial.targets(),
                        initial.strategy(),
                        initial.primaryWeight(),
                        initial.retryPolicy(),
                        null,
                        0,
                        new LlmRoutingTags(List.of("general-only"), Map.of(expert, List.of("expert-only")))));
        var config = new LlmSemanticRouting.Settings(
                        embedding.id(),
                        0.9,
                        general,
                        LlmSemanticRouting.FailureMode.DEFAULT,
                        List.of(new LlmSemanticRouting.Example("technical example", expert)))
                .toJson();
        var affinity = config.putObject("session_affinity").put("enabled", true).put("ttl_seconds", 59);
        String path = "/teams/" + team + "/llm/models/" + chat.id() + "/chat-policy";
        var body = JSON.createObjectNode()
                .put("version", registry.chatPolicy(team, chat.id()).version())
                .put("cache_ttl_seconds", 0)
                .putNull("guardrails")
                .putNull("ensemble");
        body.set("semantic_routing", config);
        assertThat(gateway.put(path, null, body.toString()).statusCode()).isEqualTo(401);
        assertThat(gateway.put(path, authorized, body.toString()).statusCode()).isEqualTo(403);
        assertThat(gateway.put(path, manager, body.toString()).statusCode()).isEqualTo(400);
        affinity.put("ttl_seconds", 60);
        var applied = gateway.put(path, manager, body.toString());
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(200);
        assertThat(gateway.put(path, manager, body.toString()).statusCode()).isEqualTo(409);
        assertThat(JSON.readTree(gateway.get(path, manager).body()).path("semantic_routing"))
                .isEqualTo(config);
        String session = "Case-Sensitive-Test.1";
        var header = Map.of("X-Clever-Session-ID", List.of(session));
        int before = fixture.embeddingCalls.get();
        for (var bad : List.of(
                Map.of("x-clever-session-id", List.of(session, session)),
                Map.of("x-clever-session-id", List.of(session), "X-Aisix-Session-Id", List.of(session)),
                Map.of("x-aisix-session-id", List.of("a".repeat(129))),
                Map.of("x-clever-session-id", List.of("a,b")),
                Map.of("x-aisix-session-id", List.of("no spaces")))) {
            var invalid = gateway.post(CHAT, authorized, prompt("technical"), bad);
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(invalid.body()).doesNotContain(session);
        }
        assertThat(fixture.embeddingCalls).hasValue(before);
        assertThat(fixture.chatCalls.get("general")).hasValue(0);
        assertThat(fixture.chatCalls.get("expert")).hasValue(0);
        var auxiliary =
                Map.of("X-Aisix-Session-ID", List.of(session), "X-Claude-Code-Request-Class", List.of("auxiliary"));
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical"), auxiliary)))
                .isEqualTo("expert answer");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("other"), header)))
                .contains("general");
        var first = gateway.post(CHAT, authorized, prompt("technical question"), header);
        assertThat(answer(first)).isEqualTo("expert answer");
        assertThat(attempts(usage, team, first))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(vectors, expert);
        var hit = gateway.post(CHAT, authorized, prompt("unrelated"), Map.of("x-aisix-session-id", List.of(session)));
        assertThat(answer(hit)).isEqualTo("expert answer");
        assertThat(attempts(usage, team, hit))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(expert);
        assertThat(attempts(usage, team, hit).getFirst().ordinal()).isOne();
        assertThat(fixture.embeddingCalls).hasValue(before + 3);
        assertThat(hit.body() + hit.headers().map()).doesNotContain(session);
        assertThat(fixture.sawSession).isFalse();
        var follow = gateway.post(CHAT, authorized, prompt("other"), auxiliary);
        assertThat(answer(follow)).isEqualTo("expert answer");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("x".repeat(1025)), header)))
                .isEqualTo("expert answer");
        assertThat(fixture.embeddingCalls).hasValue(before + 3);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain")))).contains("general");
        assertThat(answer(gateway.post(
                        CHAT,
                        authorized,
                        prompt("plain"),
                        Map.of("X-Clever-Session-Id", List.of("case-sensitive-test.1")))))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("plain"), header)))
                .contains("general");
        long now = Instant.now().getEpochSecond();
        var issued = new ApiTokenRecord(
                id(), owner, "session-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(issued, Set.of(chat.id(), embedding.id()));
        var peer = JWT.issueApiToken(issued);
        assertThat(answer(gateway.post(CHAT, peer, prompt("unrelated"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, peer, prompt("technical"), header)))
                .isEqualTo("expert answer");
        registry.update(issued, registry.settings(issued.jti()).version(), Set.of(chat.id()), false);
        assertThat(answer(gateway.post(CHAT, peer, prompt("unrelated"), header)))
                .contains("general");
        registry.update(issued, registry.settings(issued.jti()).version(), Set.of(embedding.id()), false);
        assertThat(gateway.post(CHAT, peer, prompt("private"), header).statusCode())
                .isEqualTo(403);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                .isEqualTo("expert answer");
        assertThat(answer(gateway.post(
                        CHAT,
                        authorized,
                        prompt("plain"),
                        Map.of(
                                "X-Clever-Session-ID",
                                List.of(session),
                                "x-aisix-routing-tags",
                                List.of("general-only")))))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical"), header)))
                .isEqualTo("expert answer");
        for (var provider : List.of(expert, vectors)) {
            registry.updateProvider(registry.provider(team, provider).orElseThrow(), false, null);
            assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                    .contains("general");
            assertThat(answer(gateway.post(CHAT, authorized, prompt("technical"), header)))
                    .isEqualTo("expert answer");
        }
        registry.updateModel(embedding);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical"), header)))
                .isEqualTo("expert answer");
        var current = registry.fallbacks(team, chat.id());
        registry.replaceFallbacks(team, chat.id(), current);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                .contains("general");
        fixture.expertOffline.set(true);
        try {
            assertThat(gateway.post(CHAT, authorized, prompt("technical"), header)
                            .statusCode())
                    .isGreaterThanOrEqualTo(400);
        } finally {
            fixture.expertOffline.set(false);
        }
        assertThat(answer(gateway.post(CHAT, authorized, prompt("plain"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical"), header)))
                .isEqualTo("expert answer");
        affinity.put("enabled", false);
        storeClassifier(registry, chat, config);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("other"), header)))
                .contains("general");
        assertThat(answer(gateway.post(
                        CHAT,
                        authorized,
                        prompt("other"),
                        Map.of("X-Clever-Session-ID", List.of("invalid but disabled")))))
                .contains("general");
        affinity.put("enabled", true);
        config.put("threshold", 1);
        storeClassifier(registry, chat, config);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical borderline"), header)))
                .contains("general");
        ((tools.jackson.databind.node.ObjectNode) config.path("examples").get(0)).put("threshold", 0.8);
        storeClassifier(registry, chat, config);
        var promoted = gateway.post(CHAT, authorized, prompt("technical borderline"), header);
        assertThat(answer(promoted)).isEqualTo("expert answer");
        assertThat(attempts(usage, team, promoted))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(vectors, expert);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("unrelated"), header)))
                .isEqualTo("expert answer");
        ((tools.jackson.databind.node.ObjectNode) config.path("examples").get(0)).put("threshold", 1);
        storeClassifier(registry, chat, config);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical borderline"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("technical near"), header)))
                .contains("general");
        assertThat(answer(gateway.post(CHAT, authorized, prompt("other"), header)))
                .contains("general");
    }

    private static void checkSessionStreams(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmUsageStore usage,
            String team,
            String expert,
            String caller)
            throws Exception {
        var session = Map.of("X-Clever-Session-ID", List.of("stream-session"));
        var body = (tools.jackson.databind.node.ObjectNode) JSON.readTree(prompt("technical streamed"));
        var input = body.put("stream", true).toString();
        var hold = new CountDownLatch(1);
        fixture.streamHold.set(hold);
        try {
            var response = gateway.postStream(CHAT, caller, input, session);
            assertThat(response.statusCode()).isEqualTo(200);
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                assertThat(reader.readLine()).contains("expert");
                assertThat(hold.getCount()).isOne();
            }
            var closed = awaitAttempts(usage, team, response, 2);
            assertThat(closed.getLast().outcome()).isEqualTo("CLIENT_CLOSED");
        } finally {
            fixture.streamHold.set(null);
            hold.countDown();
        }
        assertThat(answer(gateway.post(CHAT, caller, prompt("plain"), session))).contains("general");
        fixture.streamBroken.set(true);
        try {
            var broken = gateway.post(CHAT, caller, input, session);
            assertThat(broken.body()).contains("upstream_error").doesNotContain("[DONE]");
            assertThat(awaitAttempts(usage, team, broken, 2).getLast().outcome())
                    .isEqualTo("UPSTREAM_ERROR");
        } finally {
            fixture.streamBroken.set(false);
        }
        assertThat(answer(gateway.post(CHAT, caller, prompt("plain"), session))).contains("general");
        var success = gateway.post(CHAT, caller, input, session);
        assertThat(success.body()).contains("expert", "[DONE]").doesNotContain("prompt_tokens");
        var settled = awaitAttempts(usage, team, success, 2);
        assertThat(settled.getLast().outcome()).isEqualTo("SUCCESS");
        assertThat(settled.getLast().totalTokens()).isEqualTo(5L);
        var reused = gateway.post(CHAT, caller, prompt("plain"), session);
        assertThat(answer(reused)).isEqualTo("expert answer");
        assertThat(attempts(usage, team, reused))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(expert);
        assertThat(fixture.sawSession).isFalse();
    }

    private static List<LlmUsageStore.Attempt> awaitAttempts(
            JdbcLlmUsageStore usage, String team, HttpResponse<?> response, int count) throws Exception {
        String requestId = response.headers().firstValue("x-clever-request-id").orElseThrow();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            var records = usage.diagnostics(team, requestId);
            if (records.size() == count && records.stream().noneMatch(a -> "pending".equals(a.outcome())))
                return records;
            if (System.nanoTime() - end >= 0) throw new AssertionError("Missing terminal attempts");
            Thread.sleep(5);
        }
    }

    private static void assertReported(
            JdbcLlmUsageStore usage, String team, HttpResponse<?> response, int attempts, int reported, int tokens)
            throws Exception {
        var requestId = response.headers().firstValue("x-clever-request-id").orElseThrow();
        assertThat(usage.identityUsage(team, 0, 0, requestId, LlmUsageStore.AttributionGroup.USER, 2))
                .singleElement()
                .satisfies(report -> {
                    assertThat(report.requests()).isOne();
                    assertThat(report.attempts()).isEqualTo(attempts);
                    assertThat(report.reported()).isEqualTo(reported);
                    assertThat(report.total()).isEqualByComparingTo(java.math.BigDecimal.valueOf(tokens));
                });
    }

    private static void checkClassifiers(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            String owner,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String chatOnly)
            throws Exception {
        var google = classifier(registry, fixture, team, "google", "gemini-decision-1", "/v1beta");
        var jev = classifier(registry, fixture, team, "typesafe", "jev-latest", "/v1");
        String grant = token(registry, owner, team, Set.of(chat.id(), google.id(), jev.id()));
        var routing = registry.fallbacks(team, chat.id());
        registry.replaceFallbacks(
                team,
                chat.id(),
                new LlmRegistry.Fallbacks(
                        routing.version(),
                        routing.targets(),
                        routing.strategy(),
                        routing.primaryWeight(),
                        routing.retryPolicy(),
                        null,
                        0,
                        new LlmRoutingTags(List.of(), Map.of(expert, List.of("expert-only")))));
        var config = JSON.createObjectNode().put("default_provider_id", general).put("failure_mode", "default");
        config.putObject("classifier").put("type", "gemini_decision").put("model_id", google.id());
        var routes = config.putArray("routes");
        routes.addObject().put("name", "general").put("provider_id", general).put("description", "General requests");
        routes.addObject().put("name", "expert").put("provider_id", expert).put("description", "Technical questions");
        storeClassifier(registry, chat, config);
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("route")))).contains("general");
        assertThat(fixture.classifierCalls).hasValue(0);
        var live = gateway.post(CHAT, grant, prompt("route"));
        assertThat(answer(live)).isEqualTo("expert answer");
        assertThat(fixture.classifierKey.get()).isEqualTo("fixture-google");
        assertThat(fixture.classifierPayload.get().at("/input").stringValue(null))
                .isEqualTo("route");
        assertThat(fixture.classifierPayload
                        .get()
                        .at("/questions/route/criteria/route_001")
                        .stringValue(null))
                .isEqualTo("expert: Technical questions");
        assertThat(attempts(usage, team, live))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly("DECISIONS", "CHAT");
        assertThat(attempts(usage, team, live).getFirst().totalTokens()).isEqualTo(6L);
        assertThat(JSON.readTree(live.body()).at("/usage/total_tokens").longValue())
                .isEqualTo(5L);
        assertReported(usage, team, live, 2, 2, 11);
        assertThat(answer(gateway.post(CHAT, grant, prompt("low")))).contains("general");

        var tagged =
                gateway.post(CHAT, grant, prompt("tagged"), Map.of("x-aisix-routing-tags", List.of("expert-only")));
        assertThat(answer(tagged)).isEqualTo("expert answer");
        var criteria = fixture.classifierPayload.get().at("/questions/route/criteria");
        assertThat(criteria.propertyNames()).containsExactlyInAnyOrder("route_000", "no_match");
        assertThat(criteria.toString()).doesNotContain("General requests");
        int before = fixture.classifierCalls.get();
        assertThat(answer(gateway.post(CHAT, grant, prompt("a".repeat(1025))))).contains("general");
        assertThat(fixture.classifierCalls).hasValue(before);

        config.put("failure_mode", "error");
        config.putObject("session_affinity").put("enabled", true);
        storeClassifier(registry, chat, config);
        var session = Map.of("X-Clever-Session-ID", List.of("classifier-test"));
        assertThat(answer(gateway.post(CHAT, grant, prompt("route"), session))).isEqualTo("expert answer");
        int calls = fixture.classifierCalls.get();
        var pinned = gateway.post(CHAT, grant, prompt("invalid"), session);
        assertThat(answer(pinned)).isEqualTo("expert answer");
        assertThat(fixture.classifierCalls).hasValue(calls);
        assertThat(attempts(usage, team, pinned))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly("CHAT");
        assertReported(usage, team, pinned, 1, 1, 5);
        registry.updateModel(google);
        assertThat(gateway.post(CHAT, grant, prompt("invalid"), session).statusCode())
                .isEqualTo(503);
        assertThat(fixture.classifierCalls).hasValue(calls + 1);
        config.remove("session_affinity");
        storeClassifier(registry, chat, config);
        int chatCalls = fixture.chatCalls.get("general").get()
                + fixture.chatCalls.get("expert").get();
        assertThat(gateway.post(CHAT, grant, prompt("invalid")).statusCode()).isEqualTo(503);
        assertThat(fixture.chatCalls.get("general").get()
                        + fixture.chatCalls.get("expert").get())
                .isEqualTo(chatCalls);

        ((tools.jackson.databind.node.ObjectNode) config.get("classifier"))
                .put("type", "jev")
                .put("model_id", jev.id());
        storeClassifier(registry, chat, config);
        var systemOne = gateway.post(CHAT, grant, prompt("route"));
        assertThat(answer(systemOne)).isEqualTo("expert answer");
        assertThat(fixture.classifierKey.get()).isEqualTo("Bearer fixture-typesafe");
        assertThat(fixture.classifierPayload.get().at("/state").stringValue(null))
                .isEqualTo("route");
        assertThat(fixture.classifierPayload
                        .get()
                        .at("/questions/route/criteria/expert")
                        .stringValue(null))
                .isEqualTo("Technical questions");
        assertThat(attempts(usage, team, systemOne).getFirst().totalTokens()).isEqualTo(5L);
        assertThat(JSON.readTree(systemOne.body()).at("/usage/total_tokens").longValue())
                .isEqualTo(5L);
        assertReported(usage, team, systemOne, 2, 2, 10);
    }

    private static void storeClassifier(JdbcLlmRegistry registry, LlmRegistry.Model chat, JsonNode config)
            throws Exception {
        var settings = LlmSemanticRouting.Settings.parse(config);
        assertThat(LlmSemanticRouting.Settings.parse(settings.toJson())).isEqualTo(settings);
        long version = registry.chatPolicy(chat.teamId(), chat.id()).version();
        registry.replaceChatPolicy(
                chat.teamId(),
                chat.id(),
                new LlmRegistry.ChatPolicy(version, null, 0, null, null, null, settings, null));
    }

    private static LlmRegistry.Model classifier(
            JdbcLlmRegistry registry, Upstream fixture, String team, String adapter, String model, String path)
            throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, adapter, fixture.origin() + path, adapter, true, true, 0);
        registry.createProvider(provider, "fixture-" + adapter);
        var entry = new LlmRegistry.Model(
                id(),
                team,
                "classifier-" + adapter,
                provider.id(),
                model,
                true,
                0,
                LlmRegistry.Capability.SEMANTIC_CLASSIFIER);
        registry.createModel(entry);
        return entry;
    }

    private static void checkSemantic(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            String team,
            LlmRegistry.Model chat,
            LlmRegistry.Model embedding,
            String general,
            String expert,
            String vectors,
            String authorized,
            String chatOnly,
            String outsider)
            throws Exception {
        var settings = new LlmSemanticRouting.Settings(
                embedding.id(),
                0.90,
                general,
                LlmSemanticRouting.FailureMode.DEFAULT,
                List.of(new LlmSemanticRouting.Example("technical example", expert)));
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(0, null, 60, null, null, null, settings, null));
        assertThat(gateway.post(CHAT, outsider, prompt("technical question")).statusCode())
                .isEqualTo(403);
        assertThat(fixture.embeddingCalls).hasValue(0);
        var match = gateway.post(CHAT, authorized, prompt("technical question"));
        assertThat(answer(match)).isEqualTo("expert answer");
        assertThat(match.headers().firstValue("x-clever-cache")).isEmpty();
        assertThat(attempts(usage, team, match))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(vectors, expert);
        assertThat(attempts(usage, team, match))
                .extracting(LlmUsageStore.Attempt::operation)
                .containsExactly("EMBEDDINGS", "CHAT");
        assertThat(JSON.readTree(match.body()).at("/usage/total_tokens").longValue())
                .isEqualTo(5L);
        assertReported(usage, team, match, 2, 2, 9);
        assertThat(answer(gateway.post(CHAT, authorized, prompt("unrelated question"))))
                .contains("general");
        int before = fixture.embeddingCalls.get();
        assertThat(answer(gateway.post(CHAT, chatOnly, prompt("technical question"))))
                .contains("general");
        assertThat(fixture.embeddingCalls).hasValue(before);
        fixture.embeddingOffline.set(true);
        var fallback = gateway.post(CHAT, authorized, prompt("technical question"));
        assertThat(answer(fallback)).contains("general");
        assertThat(awaitAttempts(usage, team, fallback, 2))
                .extracting(LlmUsageStore.Attempt::outcome)
                .containsExactly("UPSTREAM_ERROR", "SUCCESS");
        assertReported(usage, team, fallback, 2, 1, 5);
        var strict = new LlmSemanticRouting.Settings(
                embedding.id(), 0.90, general, LlmSemanticRouting.FailureMode.ERROR, settings.examples());
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(1, null, 60, null, null, null, strict, null));
        int chatBefore = fixture.chatCalls.get("general").get()
                + fixture.chatCalls.get("expert").get();
        var refused = gateway.post(CHAT, authorized, prompt("technical question"));
        assertThat(refused.statusCode()).isEqualTo(503);
        assertThat(awaitAttempts(usage, team, refused, 1))
                .extracting(LlmUsageStore.Attempt::outcome)
                .containsExactly("UPSTREAM_ERROR");
        assertReported(usage, team, refused, 1, 0, 0);
        assertThat(fixture.chatCalls.get("general").get()
                        + fixture.chatCalls.get("expert").get())
                .isEqualTo(chatBefore);
        fixture.embeddingOffline.set(false);
    }

    private static void checkEnsemble(
            NettyHttp1TestServer gateway,
            Upstream fixture,
            JdbcLlmRegistry registry,
            JdbcLlmUsageStore usage,
            JdbcLlmQuotaStore quota,
            String team,
            LlmRegistry.Model chat,
            String general,
            String expert,
            String judge,
            String authorized)
            throws Exception {
        var guarded = new LlmChatGuardrails.Policy(
                LlmChatGuardrails.Mode.ENFORCE,
                List.of(new LlmChatGuardrails.Rule(
                        LlmChatGuardrails.Direction.OUTPUT, LlmChatGuardrails.Action.REDACT, "private-marker")));
        var ensemble = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 1);
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(2, guarded, 60, null, null, null, null, ensemble));
        int judgeBefore = fixture.chatCalls.get("judge").get();
        var unsupported = JSON.readTree(prompt("test")).deepCopy();
        ((tools.jackson.databind.node.ObjectNode) unsupported).put("stream", true);
        assertThat(gateway.post(CHAT, authorized, unsupported.toString()).statusCode())
                .isEqualTo(400);
        assertThat(fixture.chatCalls.get("judge")).hasValue(judgeBefore);
        var joint = gateway.post(CHAT, authorized, prompt("give a joint answer"));
        assertThat(answer(joint)).isEqualTo("judge answer");
        assertThat(attempts(usage, team, joint))
                .extracting(LlmUsageStore.Attempt::providerId)
                .containsExactly(general, expert, judge);
        assertThat(fixture.judgePayload.get())
                .contains("expert answer", "[REDACTED]")
                .doesNotContain("private-marker");
        fixture.expertOffline.set(true);
        var partial = gateway.post(CHAT, authorized, prompt("give a joint answer"));
        assertThat(answer(partial)).isEqualTo("judge answer");
        assertThat(fixture.judgePayload.get()).doesNotContain("expert answer");
        fixture.expertOffline.set(false);
        var holdExpert = new CountDownLatch(1);
        fixture.expertHold.set(holdExpert);
        try {
            var timed = gateway.post(CHAT, authorized, prompt("answer with a stalled panel"));
            assertThat(answer(timed)).isEqualTo("judge answer");
            assertThat(fixture.judgePayload.get()).doesNotContain("expert answer");
            String outcome = null;
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (outcome == null && System.nanoTime() < limit) {
                outcome = attempts(usage, team, timed).stream()
                        .filter(entry -> expert.equals(entry.providerId()))
                        .findFirst()
                        .map(LlmUsageStore.Attempt::outcome)
                        .orElse(null);
                if (outcome == null) Thread.sleep(10);
            }
            assertThat(outcome).isEqualTo("TIMEOUT");
        } finally {
            fixture.expertHold.set(null);
            holdExpert.countDown();
        }
        quota.replace(team, LlmQuotaStore.Scope.TARGET, general, 0, new LlmQuotaStore.Limits(null, null, null, 1L));
        assertThat(answer(gateway.post(CHAT, authorized, prompt("check quota"))))
                .isEqualTo("judge answer");
        int generalBefore = fixture.chatCalls.get("general").get();
        assertThat(answer(gateway.post(CHAT, authorized, prompt("quota fallback"))))
                .isEqualTo("judge answer");
        assertThat(fixture.chatCalls.get("general")).hasValue(generalBefore);
        var strict = new LlmChatEnsemble.Settings(List.of(general, expert), judge, 2);
        registry.replaceChatPolicy(
                team, chat.id(), new LlmRegistry.ChatPolicy(3, guarded, 60, null, null, null, null, strict));
        judgeBefore = fixture.chatCalls.get("judge").get();
        assertThat(gateway.post(CHAT, authorized, prompt("need both answers")).statusCode())
                .isGreaterThanOrEqualTo(400);
        assertThat(fixture.chatCalls.get("judge")).hasValue(judgeBefore);
        quota.replace(team, LlmQuotaStore.Scope.TARGET, general, 1, new LlmQuotaStore.Limits(null, null, null, 10000L));
    }

    private static String provider(JdbcLlmRegistry registry, String team, Upstream upstream, String name)
            throws Exception {
        String id = id();
        registry.createProvider(
                new LlmRegistry.Provider(
                        id, team, name, upstream.origin() + "/" + name + "/v1", "openai", true, true, 0),
                "token-" + name);
        return id;
    }

    private static String token(JdbcLlmRegistry registry, String user, String team, Set<String> models)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var record = new ApiTokenRecord(
                id(), user, "fixture-" + id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(record, models);
        return JWT.issueApiToken(record);
    }

    private static List<LlmUsageStore.Attempt> attempts(
            JdbcLlmUsageStore store, String team, HttpResponse<String> response) throws Exception {
        return store.diagnostics(
                team, response.headers().firstValue("x-clever-request-id").orElseThrow());
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static String prompt(String text) {
        var body = JSON.createObjectNode().put("model", "chat");
        body.putArray("messages").addObject().put("role", "user").put("content", text);
        return body.toString();
    }

    private static String answer(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).at("/choices/0/message/content").textValue();
    }

    private enum BufferedReports {
        NORMAL,
        REFERENCE,
        MISSING_PANEL,
        MISSING_JUDGE,
        MISSING_ALL,
        EXCESS,
        LIMIT,
        OVERSIZE,
        JUDGE_ERROR,
        WAIT_FOR_CANCEL
    }

    private enum JudgeReports {
        NORMAL,
        MISSING,
        TRUNCATED,
        MISSING_DONE,
        CONFLICT,
        REVERTED_CONFLICT,
        MALFORMED
    }

    private static final class Upstream implements AutoCloseable {
        private final Map<String, AtomicInteger> chatCalls =
                Map.of("general", new AtomicInteger(), "expert", new AtomicInteger(), "judge", new AtomicInteger());
        private final AtomicInteger classifierCalls = new AtomicInteger();
        private final AtomicBoolean sawSession = new AtomicBoolean();
        private final AtomicReference<String> classifierKey = new AtomicReference<>();
        private final AtomicReference<JsonNode> classifierPayload = new AtomicReference<>();
        private final AtomicInteger embeddingCalls = new AtomicInteger();
        private final AtomicReference<String> judgePayload = new AtomicReference<>();
        private final AtomicReference<BufferedReports> bufferedReports = new AtomicReference<>(BufferedReports.NORMAL);
        private final CountDownLatch waitingJudge = new CountDownLatch(1);
        private final CountDownLatch releaseBuffered = new CountDownLatch(1);
        private final AtomicBoolean panelStreamOptions = new AtomicBoolean();
        private final AtomicReference<JudgeReports> judgeReports = new AtomicReference<>(JudgeReports.NORMAL);
        private final AtomicReference<Runnable> onPanel = new AtomicReference<>();
        private final AtomicReference<CountDownLatch> judgeHold = new AtomicReference<>();
        private final AtomicBoolean embeddingOffline = new AtomicBoolean();
        private final AtomicBoolean expertOffline = new AtomicBoolean();
        private final AtomicReference<CountDownLatch> expertHold = new AtomicReference<>();
        private final AtomicReference<CountDownLatch> streamHold = new AtomicReference<>();
        private final AtomicBoolean streamBroken = new AtomicBoolean();
        private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer http;

        private Upstream() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.setExecutor(workers);
            chatCalls
                    .keySet()
                    .forEach(name -> http.createContext("/" + name + "/v1/chat/completions", e -> chat(e, name)));
            http.createContext("/vectors/v1/embeddings", this::embed);
            http.createContext("/v1beta/decisions", exchange -> classify(exchange, true));
            http.createContext("/v1/systemone", exchange -> classify(exchange, false));
            http.start();
        }

        private String origin() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }

        private void chat(HttpExchange exchange, String name) throws IOException {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!("Bearer token-" + name)
                        .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                chatCalls.get(name).incrementAndGet();
                var reports = bufferedReports.get();
                if ("judge".equals(name) && reports == BufferedReports.JUDGE_ERROR) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                if ("general".equals(name)) {
                    var hook = onPanel.getAndSet(null);
                    if (hook != null) hook.run();
                }
                if (exchange.getRequestHeaders().containsKey("X-Clever-Session-ID")
                        || exchange.getRequestHeaders().containsKey("X-Aisix-Session-Id")) sawSession.set(true);
                if ("expert".equals(name) && expertOffline.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var hold = "expert".equals(name) ? expertHold.get() : null;
                if (hold != null) {
                    try {
                        hold.await(8, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }
                if ("expert".equals(name) && input.path("stream").asBoolean(false)) {
                    streamSemantic(exchange);
                    return;
                }
                if ("judge".equals(name)) judgePayload.set(input.toString());
                else if (input.path("stream").asBoolean(false) || input.has("stream_options"))
                    panelStreamOptions.set(true);
                if ("judge".equals(name) && input.path("stream").asBoolean(false)) {
                    streamJudge(exchange);
                    return;
                }
                var result = JSON.createObjectNode()
                        .put("id", name + "-reply")
                        .put("object", "chat.completion")
                        .put("created", 1)
                        .put("model", name);
                result.putArray("choices")
                        .addObject()
                        .put("index", 0)
                        .put("finish_reason", "stop")
                        .putObject("message")
                        .put("role", "assistant")
                        .put("content", "general".equals(name) ? "general private-marker" : name + " answer");
                result.putObject("usage")
                        .put("prompt_tokens", 3)
                        .put("completion_tokens", 2)
                        .put("total_tokens", 5);
                boolean judge = "judge".equals(name);
                switch (reports) {
                    case REFERENCE ->
                        result.putObject("usage")
                                .put("prompt_tokens", judge ? 30 : 5)
                                .put("completion_tokens", judge ? 7 : 11)
                                .put("total_tokens", judge ? 37 : 16);
                    case MISSING_PANEL -> {
                        if ("general".equals(name)) result.remove("usage");
                    }
                    case MISSING_JUDGE -> {
                        if (judge) result.remove("usage");
                    }
                    case MISSING_ALL -> result.remove("usage");
                    case EXCESS -> {
                        if ("general".equals(name))
                            result.withObjectProperty("usage").put("total_tokens", 7);
                    }
                    case LIMIT, OVERSIZE -> {
                        if (judge) {
                            // Replacing "x" with the public alias "chat" can itself exceed the global limit.
                            if (reports == BufferedReports.OVERSIZE) {
                                result.remove("usage");
                                result.put("model", "x");
                            }
                            result.put("id", "");
                            result.put("id", "j".repeat(BUFFERED_LIMIT - JSON.writeValueAsBytes(result).length));
                        } else {
                            result.withObjectProperty("usage")
                                    .putObject("prompt_tokens_details")
                                    .put("cached_tokens", 1);
                        }
                    }
                    case NORMAL, JUDGE_ERROR -> {}
                    case WAIT_FOR_CANCEL -> {
                        if (judge) {
                            waitingJudge.countDown();
                            try {
                                releaseBuffered.await(8, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            return;
                        }
                    }
                }
                respond(exchange, result);
            }
        }

        private void streamSemantic(HttpExchange exchange) throws IOException {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            var event = JSON.createObjectNode()
                    .put("id", "expert-stream")
                    .put("model", "expert")
                    .put("object", "chat.completion.chunk")
                    .put("created", 1);
            var choice = event.putArray("choices").addObject().put("index", 0).putNull("finish_reason");
            var delta = choice.putObject("delta").put("content", "expert");
            output.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
            output.flush();
            if (streamBroken.get()) return;
            var hold = streamHold.get();
            if (hold != null) {
                try {
                    hold.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            delta.remove("content");
            choice.put("finish_reason", "stop");
            event.putObject("usage")
                    .put("prompt_tokens", 3)
                    .put("completion_tokens", 2)
                    .put("total_tokens", 5);
            output.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
            output.write(OpenAiStreamChunks.DONE);
        }

        private void streamJudge(HttpExchange exchange) throws IOException {
            var reports = judgeReports.get();
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            int frames = reports == JudgeReports.REVERTED_CONFLICT ? 4 : 3;
            for (int i = 0; i < frames; i++) {
                var event = JSON.createObjectNode()
                        .put("id", "judged")
                        .put("model", "judge")
                        .put("object", "chat.completion.chunk")
                        .put("created", 1);
                var choices = event.putArray("choices");
                if (i < 2) {
                    var choice = choices.addObject().put("index", 0);
                    choice.putObject("delta").put("content", i == 0 ? "first " : "private-marker");
                    if (i == 0) choice.putNull("finish_reason");
                    else choice.put("finish_reason", "stop");
                }
                if (reports != JudgeReports.MISSING)
                    event.putObject("usage")
                            .put("prompt_tokens", 4)
                            .put("completion_tokens", i == 0 ? 1 : 2)
                            .put("total_tokens", i == 0 ? 5 : 6);
                if (i == 2 && (reports == JudgeReports.CONFLICT || reports == JudgeReports.REVERTED_CONFLICT))
                    event.withObjectProperty("usage").put("prompt_tokens", 5).put("total_tokens", 7);
                if (i == 1 && reports == JudgeReports.MALFORMED)
                    event.withObjectProperty("usage").put("total_tokens", 3);
                if (i == 2 && reports == JudgeReports.MISSING) break;
                output.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
                output.flush();
                if (i == 0) {
                    if (reports == JudgeReports.TRUNCATED) return;
                    var hold = judgeHold.get();
                    if (hold != null) {
                        try {
                            if (!hold.await(5, TimeUnit.SECONDS)) return;
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
            if (reports != JudgeReports.MISSING_DONE) output.write(OpenAiStreamChunks.DONE);
        }

        private void classify(HttpExchange exchange, boolean gemini) throws IOException {
            try (exchange) {
                classifierCalls.incrementAndGet();
                var headers = exchange.getRequestHeaders();
                classifierKey.set(headers.getFirst(gemini ? "x-goog-api-key" : "Authorization"));
                if (headers.getFirst(gemini ? "Authorization" : "x-goog-api-key") != null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var payload = JSON.readTree(exchange.getRequestBody().readAllBytes());
                classifierPayload.set(payload);
                String prompt = payload.path(gemini ? "input" : "state").stringValue("");
                String choice =
                        switch (prompt) {
                            case "invalid" -> "unknown";
                            case "tagged" -> "route_000";
                            default -> gemini ? "route_001" : "expert";
                        };
                var result = JSON.createObjectNode();
                result.putObject("answers")
                        .putObject("route")
                        .put("choice", choice)
                        .put("confidence", "low".equals(prompt) ? 0.2 : 0.98);
                if (gemini)
                    result.putObject("usage")
                            .put("total_input_tokens", 4)
                            .put("total_output_tokens", 2)
                            .put("total_tokens", 6);
                else result.putObject("usage").put("input_tokens", 4).put("output_tokens", 1);
                respond(exchange, result);
            }
        }

        private void embed(HttpExchange exchange) throws IOException {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!"Bearer token-vectors".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                embeddingCalls.incrementAndGet();
                if (exchange.getRequestHeaders().containsKey("X-Clever-Session-ID")
                        || exchange.getRequestHeaders().containsKey("X-Aisix-Session-Id")) sawSession.set(true);
                if (embeddingOffline.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var items = input.path("input");
                if (!items.isArray() || items.size() != 2) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var result = JSON.createObjectNode().put("object", "list").put("model", "vector-model");
                var data = result.putArray("data");
                for (int i = 0; i < items.size(); i++) {
                    var vector = data.addObject()
                            .put("object", "embedding")
                            .put("index", i)
                            .putArray("embedding");
                    if ("technical borderline".equals(items.get(i).textValue()))
                        vector.add(4).add(3);
                    else if ("technical near".equals(items.get(i).textValue()))
                        vector.add(1).add(1e-10);
                    else if (items.get(i).textValue().startsWith("technical"))
                        vector.add(1).add(0);
                    else vector.add(0).add(1);
                }
                result.putObject("usage").put("prompt_tokens", 4).put("total_tokens", 4);
                respond(exchange, result);
            }
        }

        private static void respond(HttpExchange exchange, JsonNode result) throws IOException {
            byte[] data = JSON.writeValueAsBytes(result);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }

        @Override
        public void close() {
            http.stop(0);
            workers.close();
        }
    }
}
