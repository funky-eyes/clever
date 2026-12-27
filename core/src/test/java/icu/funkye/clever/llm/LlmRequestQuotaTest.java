package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRequestQuotaTest {
    @Test
    void directStoresChargeEachAttemptAndCannotLeaveAnUnusedTicket() throws Exception {
        var limits = settings(0, ONE);
        var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
        var k = key(1);
        var ticket = request.issue(k);
        try (var db = new HikariDataSource(dbConfig())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var direct = new JdbcLlmUsageStore(db);
            LlmUsageAttempt.withRoute(
                    route(limits),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    "openai",
                    null,
                    null,
                    ticket,
                    () -> {
                        var event = LlmUsageAttempt.begin(
                                direct, k, "caller", MODEL, false, 60_000, PlatformRuntimeMetrics.disabled());
                        event.dispatched();
                        event.finish(SUCCESS, TWO, null);
                        assertThat(direct.aggregate(TEAM, null, MODEL.id()).attempts())
                                .isOne();
                        assertThat(ticket.claim(k)).isNull();
                        return null;
                    });
        }
    }

    @Test
    void leavingTheRouteWithoutAdmissionInvalidatesItsTicket() {
        var limits = settings(0, ONE);
        var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
        var k = key(1);
        var ticket = request.issue(k);
        assertThatThrownBy(() -> LlmUsageAttempt.withRoute(
                        route(limits),
                        icu.funkye.clever.observability.TelemetryTracer.disabled(),
                        "openai",
                        null,
                        null,
                        ticket,
                        () -> {
                            throw new java.io.IOException("stopped before admission");
                        }))
                .isInstanceOf(java.io.IOException.class);
        assertThat(ticket.claim(k)).isNull();
        assertThat(request.issue(k).claim(k)).isNotNull();
    }

    @Test
    void perRequestReceiptsNeverExemptAnOverlappingLegacyRule() throws Exception {
        local((store, now) -> {
            var ordinary = new LlmQuotaPolicy(
                    "legacy",
                    0,
                    LlmQuotaPolicy.fromJson(
                            """
                {"name":"ordinary","window":"minute","max_requests":2}
                """));
            var perRequest = settings(0, ONE).policies().get(TEAM).getFirst();
            var limits = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(perRequest, ordinary)), Map.of());
            var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
            step(store, request, 1, limits);
            step(store, request, 2, limits);
            assertThatThrownBy(() -> step(store, request, 3, limits)).isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    private static final String TEAM = LlmRegistry.PLATFORM;
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", TEAM, "chat", "provider", "native", true, 1);
    private static final LlmUsageStore.Counts TWO = new LlmUsageStore.Counts(1, 1, null, 2);
    private static final String REQUEST = "server-owned";
    private static final String ONE = "\"rpm\":1";

    private static LlmUsageStore.Key key(int ordinal) {
        return new LlmUsageStore.Key(REQUEST, ordinal);
    }

    private static JdbcLlmQuotaSnapshot settings(long version, String limits) {
        var policy = new LlmQuotaPolicy(
                "quota",
                version,
                LlmQuotaPolicy.fromJson(
                        """
            {"name":"group","limits":{%s,"request_accounting":"request"}}
            """
                                .formatted(limits)));
        return new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(policy)), Map.of());
    }

    private static LlmRoutingSignal.Attempt route(JdbcLlmQuotaSnapshot snapshot) {
        return new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                .withQuotas(snapshot);
    }

    private static boolean begin(
            LlmAsyncUsageStore store,
            LlmRequestQuota.Ticket ticket,
            LlmUsageStore.Key key,
            LlmRoutingSignal.Attempt route,
            String caller,
            LlmRegistry.Model model) {
        return store.beginRoutedAdmission(key, caller, model, false, 1, 60000, false, route, null, ticket)
                .admitted();
    }

    private static void step(
            LlmAsyncUsageStore store, LlmRequestQuota request, int index, JdbcLlmQuotaSnapshot limits) {
        var k = key(index);
        assertThat(begin(store, request.issue(k), k, route(limits), "caller", MODEL))
                .isTrue();
        assertThat(store.finish(k, SUCCESS, TWO, 10, null)).isTrue();
    }

    @FunctionalInterface
    private interface Exercise {
        void check(LlmAsyncUsageStore store, AtomicLong now) throws Exception;
    }

    private static HikariConfig dbConfig() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return config;
    }

    private static void local(Exercise exercise) throws Exception {
        var clock = new AtomicLong(1_000);
        try (var db = new HikariDataSource(dbConfig());
                var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(durable)) {
                var accounting =
                        new LlmLocalAccounting(durable, queue, prices, ignored -> true, LlmBillingHealth.fromSystem());
                try (var store = new LlmAsyncUsageStore(
                        durable, queue, accounting, null, accounting.publisher(), 32, clock::get)) {
                    exercise.check(store, clock);
                }
            }
        }
    }

    @Test
    void aReceiptCannotBeRedeemedTwiceOrByAnotherKeyThreadOrInvocation() throws Exception {
        var limits = settings(0, ONE);
        var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
        assertThat(LlmRequestQuota.forRequest(null, TEAM, REQUEST)).isNull();
        assertThat(LlmRequestQuota.forRequest(limits, "unrelated", REQUEST)).isNull();
        var legacy = new LlmQuotaPolicy(
                "legacy",
                0,
                LlmQuotaPolicy.fromJson(
                        """
            {"name":"fixed","window":"minute","max_requests":1}
            """));
        var ordinary = new LlmQuotaPolicy(
                "standard",
                0,
                LlmQuotaPolicy.fromJson("""
            {"name":"normal","limits":{"rpd":1}}
            """));
        var old = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(legacy, ordinary)), Map.of());
        assertThat(LlmRequestQuota.forRequest(old, TEAM, REQUEST)).isNull();
        var first = key(1);
        assertThat(request.issue(new LlmUsageStore.Key("another", 1))).isNull();
        var crossThread = new java.util.concurrent.FutureTask<>(() -> request.issue(first));
        Thread.startVirtualThread(crossThread);
        assertThat(crossThread.get(5, java.util.concurrent.TimeUnit.SECONDS)).isNull();
        var sameValue = request.issue(first);
        assertThat(sameValue.claim(key(1))).isNull();
        assertThat(sameValue.claim(first)).isNull();
        var foreign = request.issue(first);
        Thread.startVirtualThread(() -> foreign.claim(first)).join();
        assertThat(foreign.claim(first)).isNull();
        var ticket = request.issue(first);
        assertThat(ticket.claim(first)).isNotNull();
        assertThat(ticket.claim(first)).isNull();
        local((store, now) -> {
            var stale = request.issue(first);
            step(store, request, 1, limits);
            assertThat(request.issue(first)).isNull();
            assertThat(stale.claim(first)).isNull();
            var retry = key(2);
            var once = request.issue(retry);
            assertThat(begin(store, once, retry, route(limits), "caller", MODEL))
                    .isTrue();
            assertThat(store.finish(retry, SUCCESS, TWO, 1, null)).isTrue();
            // Neither a reused ticket nor the same request-id text constitutes another admission.
            assertThatThrownBy(() -> begin(store, once, retry, route(limits), "caller", MODEL))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThatThrownBy(() -> step(store, LlmRequestQuota.forRequest(limits, TEAM, REQUEST), 3, limits))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    @Test
    void scopeRemainsBoundToCallerModelAndVersionWhenWindowsAdvance() throws Exception {
        local((store, now) -> {
            var limits = settings(0, ONE);
            var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
            step(store, request, 1, limits);
            var second = key(2);
            // The new attempt must still be admitted with the same model and member.
            assertThatThrownBy(() -> begin(store, request.issue(second), second, route(limits), "other", MODEL))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            var other = new LlmRegistry.Model("other", TEAM, "other", "provider", "native", true, 1);
            assertThatThrownBy(() -> begin(store, request.issue(second), second, route(limits), "caller", other))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            step(store, request, 2, limits);
            now.set(60_000);
            step(store, request, 3, limits);
            step(store, LlmRequestQuota.forRequest(limits, TEAM, REQUEST), 4, limits);
            step(store, request, 5, limits);
            now.set(59_999);
            assertThatThrownBy(() -> step(store, request, 6, limits))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            now.set(60_001);
            assertThatThrownBy(() -> step(store, request, 6, settings(1, ONE)))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThatThrownBy(() -> step(store, request, 6, limits))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            now.set(120_000);
            assertThatThrownBy(() -> step(store, request, 6, settings(2, "\"rpm\":0")))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    @Test
    void slidingRequestCountersDoNotExemptConcurrencyOrCompletionTokens() throws Exception {
        local((store, now) -> {
            var limits = settings(
                    0,
                    ONE
                            + ",\"rph\":1,\"rpd\":1,\"rps\":1,\"concurrency\":1,\"tpm\":3,\"token_accounting\":\"completion\",\"window_type\":\"sliding\"");
            var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
            step(store, request, 1, limits);
            var second = key(2);
            assertThat(begin(store, request.issue(second), second, route(limits), "caller", MODEL))
                    .isTrue();
            assertThatThrownBy(() -> step(store, request, 3, limits))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, denial -> assertThat(denial.retryAfter())
                            .isZero());
            assertThat(store.finish(second, SUCCESS, TWO, 10, null)).isTrue();
            assertThatThrownBy(() -> step(store, request, 3, limits))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, denial -> assertThat(denial.retryAfter())
                            .isBetween(1L, 70L));
        });
    }

    @Test
    void aBudgetRefusalCannotConfirmARefundedPolicyCharge() throws Exception {
        local((store, now) -> {
            var limits = settings(0, ONE);
            var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
            var k = key(1);
            var usd = LlmSpendStore.Currency.USD;
            var pricing = new LlmSpendStore.Pricing(
                    1, new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var spent = new LlmSpendStore.BudgetState(
                    new LlmSpendStore.Budget(1, usd, BigDecimal.ONE),
                    0,
                    86400000,
                    new LlmSpendStore.Totals(usd, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO));
            var priced = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, 1L, false, pricing)
                    .withQuotas(limits)
                    .withBudgets(new JdbcLlmBudgetSnapshot(Map.of(TEAM, spent), Map.of(), Map.of()));
            assertThatThrownBy(() -> begin(store, request.issue(k), k, priced, "caller", MODEL))
                    .isInstanceOf(LlmSpendStore.Exceeded.class);
            step(store, request, 1, limits);
            step(store, request, 2, limits);
            assertThatThrownBy(() -> step(store, LlmRequestQuota.forRequest(limits, TEAM, REQUEST), 3, limits))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    @Test
    void aJdbcAdmissionFailureLeavesNoReceiptOrLeakedCounter() throws Exception {
        class Failing extends HikariDataSource {
            boolean fail;

            Failing() {
                super(dbConfig());
            }

            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                if (fail) throw new java.sql.SQLException("controlled refusal");
                return super.getConnection();
            }
        }
        var metrics = PlatformRuntimeMetrics.disabled();
        try (var db = new Failing();
                var queue = new LlmUsageWriteQueue(metrics)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(durable);
                    var store = LlmAsyncUsageStore.database(durable, queue, prices)) {
                var limits = settings(0, "\"rpd\":1");
                var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
                var k = key(1);
                db.fail = true;
                assertThat(begin(store, request.issue(k), k, route(limits), "caller", MODEL))
                        .isFalse();
                db.fail = false;
                step(store, request, 1, limits);
                step(store, request, 2, limits);
                assertThatThrownBy(() -> step(store, LlmRequestQuota.forRequest(limits, TEAM, REQUEST), 3, limits))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);
                assertThat(durable.aggregate(TEAM, null, MODEL.id()).attempts()).isEqualTo(2);
            }
        }
    }

    @Test
    void concurrentInvocationsCannotBorrowTheWinnerEvenOnTheSamePolicy() throws Exception {
        local((store, now) -> {
            var settings = settings(0, ONE);
            try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var ready = new java.util.concurrent.CountDownLatch(12);
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 12; i++)
                    tasks.add(workers.submit(() -> {
                        var requestId = UUID.randomUUID().toString();
                        var request = LlmRequestQuota.forRequest(settings, TEAM, requestId);
                        ready.countDown();
                        assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                .isTrue();
                        for (int attempt = 1; attempt <= 3; attempt++) {
                            var k = new LlmUsageStore.Key(requestId, attempt);
                            try {
                                assertThat(begin(store, request.issue(k), k, route(settings), "caller", MODEL))
                                        .isTrue();
                            } catch (LlmQuotaStore.Exceeded full) {
                                assertThat(attempt).isOne();
                                return false;
                            }
                            assertThat(store.finish(k, SUCCESS, TWO, 1, null)).isTrue();
                        }
                        return true;
                    }));
                int won = 0;
                for (var task : tasks) if (task.get(8, java.util.concurrent.TimeUnit.SECONDS)) won++;
                assertThat(won).isOne();
            }
        });
    }

    @Test
    void aFullJournalCannotGiveTheNextAttemptFreeRequests(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var settings = Map.of(
                "CLEVER_LLM_USAGE_JOURNAL_DIR",
                dir.toRealPath().resolve("journal").toString(),
                "CLEVER_LLM_USAGE_JOURNAL_CAPACITY",
                "1",
                "CLEVER_LLM_USAGE_JOURNAL_KEY",
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        var metrics = PlatformRuntimeMetrics.disabled();
        var health = LlmBillingHealth.fromSystem();
        try (var db = new HikariDataSource(dbConfig());
                var queue = new LlmUsageWriteQueue(metrics)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var journal = LlmUsageJournal.open(settings, "db", ignored -> {}, health, metrics);
            try (var prices = new LlmPriceSnapshot(durable)) {
                var strategy = new LlmLocalAccounting(durable, queue, prices, null, health);
                try (var store = new LlmAsyncUsageStore(
                        durable, queue, strategy, journal, strategy.publisher(), 8, () -> 1_000L)) {
                    var limits = settings(0, ONE);
                    var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
                    assertThat(journal.reserve()).isTrue();
                    try {
                        assertThatThrownBy(() -> step(store, request, 1, limits))
                                .isInstanceOf(LlmBillingHealth.Unverified.class);
                    } finally {
                        journal.cancel();
                    }
                    step(store, request, 1, limits);
                    assertThatThrownBy(() -> step(store, LlmRequestQuota.forRequest(limits, TEAM, REQUEST), 2, limits))
                            .isInstanceOf(LlmQuotaStore.Exceeded.class);
                }
            }
        }
    }

    @Test
    void missingGroupsDoNotPrepayOtherCredentialTagsAndFallbackKeepsTheSameGroup() throws Exception {
        local((store, now) -> {
            var policy = new LlmQuotaPolicy(
                    "tagged",
                    1,
                    LlmQuotaPolicy.fromJson(
                            """
                {"name":"tenant","group_by":["caller_tag:tenant","model"],
                 "limits":{"rpm":1,"request_accounting":"request"}}
                """));
            var limits = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(policy)), Map.of());
            var request = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
            var east = MODEL.withBudgetTags(new LlmBudgetTags(Map.of("tenant", "east"), Map.of(), Map.of()));
            var west = MODEL.withBudgetTags(new LlmBudgetTags(Map.of("tenant", "west"), Map.of(), Map.of()));
            var secondary = new LlmRegistry.Model("model", TEAM, "chat", "backup", "other", true, 1)
                    .withBudgetTags(east.budgetTags());
            // The missing dimension on attempt one leaves both real buckets unpaid.
            int ordinal = 0;
            for (var model : List.of(MODEL, east, secondary, west)) {
                var k = key(++ordinal);
                assertThat(begin(store, request.issue(k), k, route(limits), "caller", model))
                        .isTrue();
                assertThat(store.finish(k, SUCCESS, TWO, 1, null)).isTrue();
            }
            var next = key(++ordinal);
            for (var model : List.of(east, west)) {
                var fresh = LlmRequestQuota.forRequest(limits, TEAM, REQUEST);
                assertThatThrownBy(() -> begin(store, fresh.issue(next), next, route(limits), "caller", model))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);
            }
            var newVersion = new LlmRegistry.Model("model", TEAM, "chat", "backup", "other", true, 2)
                    .withBudgetTags(east.budgetTags());
            assertThatThrownBy(() -> begin(store, request.issue(next), next, route(limits), "caller", newVersion))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    @Test
    void requestUnitsAreOptInAndRequireAtLeastOneRequestDimension() {
        var base =
                """
                {"name":"test","limits":{"rpm":2,"token_accounting":"completion","tpd":12,"concurrency":1}}
                """;
        var ordinary = LlmQuotaPolicy.fromJson(base);
        var explicit = LlmQuotaPolicy.fromJson(base.replace("\"rpm\":", "\"request_accounting\":\"attempt\",\"rpm\":"));
        assertThat(ordinary).isEqualTo(explicit);
        assertThat(explicit.toJson().at("/limits").has("request_accounting")).isFalse();
        for (String dimension : List.of("rps", "rpm", "rph", "rpd")) {
            var value = JSON.readTree(base);
            var limits = (tools.jackson.databind.node.ObjectNode) value.get("limits");
            limits.remove("rpm");
            limits.put(dimension, 0);
            limits.put("request_accounting", "request");
            var policy = LlmQuotaPolicy.parse(value);
            assertThat(policy.toJson().at("/limits/request_accounting").textValue())
                    .isEqualTo("request");
            assertThat(policy.toJson().at("/limits/token_accounting").textValue())
                    .isEqualTo("completion");
            assertThat(LlmQuotaPolicy.fromJson(policy.toJson().toString())).isEqualTo(policy);
        }
        for (String invalid :
                List.of("false", "true", "null", "0", "{}", "[]", "\"\"", "\"Request\"", "\"request \"", "\"once\""))
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmQuotaPolicy.fromJson(
                            "{\"name\":\"policy\",\"limits\":{\"rpd\":1,\"request_accounting\":" + invalid + "}}"));
        for (String mode : List.of("request", "attempt", "ccr_turn"))
            for (String limits : List.of("\"concurrency\":1", "\"tpd\":3", "\"tpm\":0"))
                assertThatIllegalArgumentException()
                        .isThrownBy(() -> LlmQuotaPolicy.fromJson("{\"name\":\"policy\",\"limits\":{" + limits
                                + ",\"request_accounting\":\"" + mode + "\"}}"));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> LlmQuotaPolicy.fromJson(
                                """
            {"name":"old","max_requests":2,"window":"minute","request_accounting":"request"}
            """));
    }

    @Test
    void aTurnReceiptBelongsOnlyToTheOriginalRootAndAuthorizedVersion() {
        var policy = new LlmQuotaPolicy(
                "turn",
                1,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"turn","limits":{"rpm":1,"request_accounting":"ccr_turn"}}
                """));
        var retry = settings(0, ONE).policies().get(TEAM).getFirst();
        var rules = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(retry, policy)), Map.of());
        var request = LlmRequestQuota.forRequest(rules, TEAM, REQUEST);
        var root = key(1);
        var second = key(2);
        var first = request.issue(root).claim(root);
        assertThat(first.alreadyPaid(policy, "group", "caller", MODEL)).isFalse();
        assertThat(first.alreadyPaid(retry, "group", "caller", MODEL)).isFalse();
        assertThat(request.redrive(root, second)).isNull();
        first.confirm();
        assertThat(request.redrive(key(1), second)).isNull();
        assertThat(request.forDispatch(root, second, false)).isNull();
        assertThat(request.redrive(root, key(3))).isNull();
        assertThat(request.redrive(root, new LlmUsageStore.Key("other", 2))).isNull();
        var ticket = request.redrive(root, second);
        var next = ticket.claim(second);
        assertThat(ticket.claim(second)).isNull();
        assertThat(next.alreadyPaid(policy, "group", "caller", MODEL)).isTrue();
        assertThat(next.alreadyPaid(retry, "group", "caller", MODEL)).isFalse();
        assertThat(next.alreadyPaid(policy, "group", "other", MODEL)).isFalse();
        assertThat(next.alreadyPaid(policy, "other", "caller", MODEL)).isFalse();
        var replacement = new LlmQuotaPolicy("turn", 2, policy.definition());
        assertThat(next.alreadyPaid(replacement, "group", "caller", MODEL)).isFalse();
        for (var changed : List.of(
                new LlmRegistry.Model("model", TEAM, "chat", "provider", "native", true, 2),
                new LlmRegistry.Model("model", TEAM, "chat", "backup", "native", true, 1),
                new LlmRegistry.Model("model", TEAM, "chat", "provider", "other", true, 1),
                new LlmRegistry.Model(
                        "model",
                        TEAM,
                        "chat",
                        "provider",
                        "native",
                        true,
                        1,
                        MODEL.capability(),
                        null,
                        null,
                        Map.of(),
                        "backup",
                        Map.of(),
                        null),
                MODEL.withBudgetTags(new LlmBudgetTags(Map.of(), Map.of("tier", "silver"), Map.of()))))
            assertThat(next.alreadyPaid(policy, "group", "caller", changed)).isFalse();
        next.confirm();
        var third = key(3);
        var follow = request.redrive(root, third).claim(third);
        assertThat(follow.alreadyPaid(policy, "group", "caller", MODEL)).isTrue();
        assertThat(follow.alreadyPaid(replacement, "group", "caller", MODEL)).isFalse();
        follow.confirm();
        var fourth = key(4);
        var ordinary = request.issue(fourth).claim(fourth);
        assertThat(ordinary.alreadyPaid(policy, "group", "caller", MODEL)).isFalse();
        assertThat(ordinary.alreadyPaid(retry, "group", "caller", MODEL)).isTrue();
        ordinary.confirm();
        assertThat(request.redrive(root, key(5))).isNull();
    }

    @Test
    void aTurnDoesNotExemptConcurrencyOrPayTheNextOrdinaryAttempt() throws Exception {
        local((store, now) -> {
            var policy = new LlmQuotaPolicy(
                    "turn",
                    1,
                    LlmQuotaPolicy.fromJson(
                            """
                    {"name":"turn","limits":{"rpd":1,"concurrency":1,"request_accounting":"ccr_turn"}}
                    """));
            var rules = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(TEAM, List.of(policy)), Map.of());
            var request = LlmRequestQuota.forRequest(rules, TEAM, REQUEST);
            var root = key(1);
            var second = key(2);
            assertThat(begin(store, request.issue(root), root, route(rules), "caller", MODEL))
                    .isTrue();
            assertThatThrownBy(() -> begin(store, request.redrive(root, second), second, route(rules), "caller", MODEL))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThat(store.finish(root, SUCCESS, TWO, 10, null)).isTrue();
            assertThat(begin(store, request.redrive(root, second), second, route(rules), "caller", MODEL))
                    .isTrue();
            assertThat(store.finish(second, SUCCESS, TWO, 10, null)).isTrue();
            assertThatThrownBy(() -> step(store, request, 3, rules)).isInstanceOf(LlmQuotaStore.Exceeded.class);
        });
    }

    @Test
    void ccrTurnAcceptsModelTagsAndRejectsProviderSelectorsEvenInNestedGroups() {
        var caps = Map.of(LlmQuotaLimits.Metric.RPD, 1L);
        assertThat(new LlmQuotaLimits(caps, false, false, true).perRequest()).isTrue();
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmQuotaLimits(caps, false, false, null));
        var raw =
                """
                {"name":"turn","limits":{"rpd":1,"request_accounting":"ccr_turn"},"group_by":["model","api_key"],
                 "conditions":[{"logic":"or","negate":true,"children":[
                    {"dimension":"model_tag:tier","operator":"~=","value":"gold"}]}]}
                """;
        var policy = LlmQuotaPolicy.fromJson(raw);
        assertThat(policy.toJson().at("/limits/request_accounting").textValue()).isEqualTo("ccr_turn");
        assertThat(LlmQuotaPolicy.fromJson(policy.toJson().toString())).isEqualTo(policy);
        for (String invalid : List.of(
                raw.replace("ccr_turn", "request"),
                raw.replace("ccr_turn", "CCR_turn"),
                raw.replace("api_key", "tag:tier"),
                raw.replace("api_key", "provider"),
                raw.replace("api_key", "provider_key"),
                raw.replace("model_tag:tier", "provider_key_tag:tier"),
                raw.replace("model_tag:tier", "provider"),
                raw.replace("\"name\":", "\"match\":{\"provider_id\":\"provider\"},\"name\":")))
            assertThatIllegalArgumentException().isThrownBy(() -> LlmQuotaPolicy.fromJson(invalid));
    }

    @Test
    void aTargetDependentLeafCannotHideInAMatchedOrUnderNegation() {
        var base =
                """
            {"name":"one","limits":{"rpm":3,"request_accounting":"request"},"group_by":["caller_tag:tenant","model","member"],
             "conditions":[{"logic":"or","children":[{"dimension":"api_key","operator":"==","value":"caller"},
                         {"dimension":"tag:region","operator":"~=","value":"north","negate":true}]}]}
            """;
        var valid = LlmQuotaPolicy.fromJson(base);
        assertThat(valid.targetOnly()).isFalse();
        for (String invalid : List.of(
                base.replace("caller_tag:tenant", "tag:tenant"),
                base.replace("caller_tag:tenant", "provider"),
                base.replace("caller_tag:tenant", "provider_key"),
                base.replace("\"name\":", "\"match\":{\"provider_id\":\"target\"},\"name\":"),
                base.replace("tag:region", "model_tag:region"),
                base.replace("tag:region", "provider_key_tag:region"),
                base.replace("tag:region", "provider"))) {
            assertThatIllegalArgumentException().isThrownBy(() -> LlmQuotaPolicy.fromJson(invalid));
            var legacy = LlmQuotaPolicy.fromJson(invalid.replace("\"request\"", "\"attempt\""));
            assertThat(legacy.targetOnly()).isTrue();
        }
    }
}
