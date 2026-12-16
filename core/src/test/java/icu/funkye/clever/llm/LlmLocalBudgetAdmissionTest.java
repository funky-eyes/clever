package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalBudgetAdmissionTest {
    private static final LlmSpendStore.Currency USD = LlmSpendStore.Currency.USD;
    private static final LlmSpendStore.Price PRICE =
            new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", "team", "chat", "provider", "native", true, 0);

    @Test
    void administrativeTagsResolvePerKeyAcrossTheAuthenticatedPath() {
        var assignment = new LlmBudgetTags.Assignment(1, Map.of("region", "east", "tier", "basic"));
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "member/alice"),
                assignment,
                new LlmBudgetTags.Key("team", "team/team"),
                new LlmBudgetTags.Assignment(2, Map.of("tier", "team", "zone", "us")),
                new LlmBudgetTags.Key("team", "caller/token"),
                new LlmBudgetTags.Assignment(2, Map.of("zone", "eu")),
                new LlmBudgetTags.Key("foreign", "caller/token"),
                assignment,
                new LlmBudgetTags.Key("team", "model/model"),
                assignment,
                new LlmBudgetTags.Key("team", "target/model:provider"),
                new LlmBudgetTags.Assignment(1, Map.of("region", "west")));
        var tags = LlmBudgetTags.resolve(bindings, "token", member("alice")).budgetTags();
        assertThat(tags.caller())
                .containsExactlyInAnyOrderEntriesOf(Map.of("region", "east", "tier", "team", "zone", "eu"));
        assertThat(tags.matches(Map.of("tier", "team"), Map.of("tier", "basic", "region", "west")))
                .isTrue();
        assertThat(tags.matches(Map.of(), Map.of("region", "east"))).isTrue();
        assertThat(tags.matches(Map.of(), Map.of("region", "East"))).isFalse();
        assertThat(tags.matches(Map.of("missing", "x"), Map.of())).isFalse();
        assertThat(LlmBudgetTags.resolve(bindings, "unassigned", MODEL)
                        .budgetTags()
                        .caller())
                .containsExactlyInAnyOrderEntriesOf(Map.of("tier", "team", "zone", "us"));
    }

    private static LlmRegistry.Model member(String id) {
        return new LlmRegistry.Model(
                "model",
                "team",
                "chat",
                "provider",
                "native",
                true,
                0,
                LlmRegistry.Capability.CHAT,
                null,
                null,
                Map.of(),
                null,
                Map.of(),
                id);
    }

    @Test
    void modelWideTagDenialCannotBeMistakenForATargetDenial() {
        assertThatThrownBy(() -> new LlmSpendStore.ConditionalSelectors(
                        new LlmQuotaPolicy.Match(null, null, null), Map.of(), null, Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        var values = Map.of("pool", "east");
        var selectors = new LlmSpendStore.ConditionalSelectors(
                new LlmQuotaPolicy.Match(null, null, null), Map.of(), null, Map.of(), null, Map.of(), values);
        var terms = new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, LlmSpendStore.Period.DAY, "UTC");
        var policy = new LlmSpendStore.ConditionalBudget("model-rule", 1, selectors, terms);
        var totals = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        var state = new LlmSpendStore.ConditionalBudgetState(policy, 0, 86400000, totals);
        var snapshot = new JdbcLlmBudgetSnapshot(Map.of(), Map.of(), Map.of("team", List.of(state)));
        var admission = new LlmLocalBudgetAdmission();
        var alias = MODEL.withBudgetTags(new LlmBudgetTags(Map.of(), values, Map.of("pool", "west")));
        var target = MODEL.withBudgetTags(new LlmBudgetTags(Map.of(), Map.of(), values));
        assertThat(admission.excluded(snapshot, "token", target, null, 1)).isTrue();
        assertThat(admission.excluded(snapshot, "token", alias, null, 1)).isFalse();
        assertThatThrownBy(() -> admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("a", 1),
                        "token",
                        alias,
                        null,
                        LlmRoutingSignal.Kind.CHAT,
                        1,
                        1000))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
    }

    @Test
    void previewTracksTargetHoldsAndNeverConsumesThem() {
        var key = new JdbcLlmBudgetSnapshot.ScopedKey(
                "team", LlmSpendStore.Scope.PROVIDER, StableKeyHash.sha256("provider"));
        var zero = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        var policy = new LlmSpendStore.ScopedBudget(1, USD, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
        var snapshot = new JdbcLlmBudgetSnapshot(
                Map.of(), Map.of(key, new LlmSpendStore.ScopedBudgetState(policy, 0, 86400000, zero)), Map.of());
        var admission = new LlmLocalBudgetAdmission();
        var price = new LlmSpendStore.Pricing(1, PRICE);
        assertThat(admission.excluded(snapshot, "token", MODEL, null, 1)).isFalse();
        var foreign = new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.EUR, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        assertThat(admission.excluded(snapshot, "token", MODEL, foreign, 1)).isFalse();
        assertThat(admission.excluded(snapshot, "token", MODEL, price, 1)).isFalse();
        var held = reserve(admission, snapshot, "one", 2);
        assertThat(admission.excluded(snapshot, "token", MODEL, price, 3)).isTrue();
        assertThat(admission.excluded(snapshot, "token", MODEL, price, 86400000))
                .isFalse();
        assertThat(admission.excluded(snapshot, "token", MODEL, price, 4)).isTrue();
        admission.cancel(held);
        assertThat(admission.excluded(snapshot, "token", MODEL, price, 5)).isFalse();
    }

    @Test
    void memberBalancesUseTheVerifiedMemberAndTheAdmissionWindow() throws Exception {
        var key = new JdbcLlmBudgetSnapshot.ScopedKey("team", LlmSpendStore.Scope.MEMBER, StableKeyHash.sha256("team"));
        var zero = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        var policy = new LlmSpendStore.ScopedBudget(1, USD, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
        var snapshot = new JdbcLlmBudgetSnapshot(
                Map.of(), Map.of(key, new LlmSpendStore.ScopedBudgetState(policy, 0, 86400000, zero)), Map.of());
        var admission = new LlmLocalBudgetAdmission();
        var price = new LlmSpendStore.Pricing(1, PRICE);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = java.util.stream.IntStream.range(0, 8)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        try {
                            return admission.begin(
                                    snapshot,
                                    new LlmUsageStore.Key("req" + i, 1),
                                    "token" + i,
                                    member("alice"),
                                    price,
                                    LlmRoutingSignal.Kind.CHAT,
                                    1,
                                    1000);
                        } catch (LlmSpendStore.Exceeded denied) {
                            assertThat(denied.targetOnly()).isFalse();
                            return false;
                        }
                    }))
                    .toList();
            start.countDown();
            int admitted = 0;
            for (var request : requests) if (request.get(5, java.util.concurrent.TimeUnit.SECONDS)) admitted++;
            assertThat(admitted).isOne();
        }
        assertThat(admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("b", 1),
                        "other",
                        member("bob"),
                        price,
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        1000))
                .isTrue();
        assertThat(admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("c", 1),
                        "service",
                        MODEL,
                        null,
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        1000))
                .isTrue();
        assertThat(admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("d", 1),
                        "new",
                        member("alice"),
                        price,
                        LlmRoutingSignal.Kind.CHAT,
                        86400000,
                        1000))
                .isTrue();
    }

    @Test
    void onlyTargetSelectorsAllowAnotherCandidate() {
        var shared = new LlmQuotaPolicy.Match("caller", "model", null);
        var target = new LlmQuotaPolicy.Match("caller", "model", "provider");
        var tags = Map.of("region", "east");
        Map<String, String> none = Map.of();
        for (var selector : List.of(
                new LlmSpendStore.ConditionalSelectors(target, none, null, none, null),
                new LlmSpendStore.ConditionalSelectors(shared, tags, null, none, null),
                new LlmSpendStore.ConditionalSelectors(shared, none, "key", none, null),
                new LlmSpendStore.ConditionalSelectors(shared, none, null, tags, "member"))) {
            assertThat(LlmSpendStore.Exceeded.conditional(1, LlmSpendStore.Period.DAY, 1000, selector)
                            .targetOnly())
                    .isTrue();
        }
        var member = new LlmSpendStore.ConditionalSelectors(shared, none, null, none, "member");
        assertThat(LlmSpendStore.Exceeded.conditional(1, LlmSpendStore.Period.DAY, 1000, member)
                        .targetOnly())
                .isFalse();
        assertThat(LlmSpendStore.Exceeded.conditional(1, LlmSpendStore.Period.DAY, 1000)
                        .targetOnly())
                .isFalse();
        assertThat(new LlmSpendStore.Exceeded(1).targetOnly()).isFalse();
        assertThat(new LlmSpendStore.Exceeded(1, LlmSpendStore.Scope.CALLER).targetOnly())
                .isFalse();
        assertThat(new LlmSpendStore.Exceeded(1, LlmSpendStore.Scope.PROVIDER).targetOnly())
                .isTrue();
    }

    @Test
    void sharedDenialWinsOverAnEarlierTargetRule() {
        var target = new LlmQuotaPolicy.Match(null, null, "provider");
        var shared = new LlmQuotaPolicy.Match("caller", "model", null);
        var snapshot = new JdbcLlmBudgetSnapshot(
                Map.of(), Map.of(), Map.of("team", List.of(blocked("first", target), blocked("second", shared))));
        assertThatThrownBy(() -> reserve(new LlmLocalBudgetAdmission(), snapshot, "request", 1_000))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, denied -> assertThat(denied.targetOnly())
                        .isFalse());
    }

    private static LlmSpendStore.ConditionalBudgetState blocked(String id, LlmQuotaPolicy.Match match) {
        var terms = new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, LlmSpendStore.Period.DAY, "UTC");
        var totals = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        return new LlmSpendStore.ConditionalBudgetState(
                new LlmSpendStore.ConditionalBudget(id, 1, match, Map.of(), terms), 0, 86_400_000, totals);
    }

    @Test
    void retainsHoldsWhenCalendarPeriodIsExtended() {
        // Monday 1970-01-05 is both a daily and a weekly start.
        long monday = 4 * 86_400_000L;
        long tuesday = monday + 86_400_000L;
        var daily = calendar(LlmSpendStore.Period.DAY, monday, 0);
        var weekly = calendar(LlmSpendStore.Period.WEEK, monday, 0);
        var admission = new LlmLocalBudgetAdmission();
        var active = reserve(admission, daily, "active", monday);
        var mondayRequest = reserve(admission, weekly, "monday", monday + 1);
        assertThatThrownBy(() -> reserve(admission, weekly, "third", monday + 2))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.cancel(active);
        admission.cancel(mondayRequest);
        var tuesdayRequest = reserve(admission, weekly, "tuesday", tuesday);
        admission.finish(tuesdayRequest, new LlmUsageStore.Counts(2_000_000, 0, null, 2_000_000), null, false);
        assertThatThrownBy(() -> reserve(admission, weekly, "beyond", tuesday + 1))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void ignoresStaleBaselinesAndLateSettlementAcrossMidnight() {
        long midnight = 86_400_000L;
        var admission = new LlmLocalBudgetAdmission();
        var yesterday = calendar(LlmSpendStore.Period.DAY, midnight - 1, 1);
        var old = reserve(admission, yesterday, "yesterday", midnight - 1);
        // A still-valid outage snapshot has yesterday's baseline, not today's.
        reserve(admission, yesterday, "today", midnight);
        admission.finish(old, new LlmUsageStore.Counts(2_000_000, 0, null, 2_000_000), null, false);
        var today = calendar(LlmSpendStore.Period.DAY, midnight, 0);
        reserve(admission, today, "today-2", midnight + 1);
        assertThatThrownBy(() -> reserve(admission, today, "over", midnight + 2))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void doesNotCarryAnOutstandingHoldAcrossCurrencies() {
        var admission = new LlmLocalBudgetAdmission();
        var old = reserve(admission, calendar(LlmSpendStore.Period.DAY, 0, 0), "old", 1);
        var eur = LlmSpendStore.Currency.EUR;
        var policy = new LlmSpendStore.Budget(2, eur, BigDecimal.ONE);
        var state = new LlmSpendStore.BudgetState(
                policy,
                0,
                86_400_000,
                new LlmSpendStore.Totals(eur, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
        var snapshot = new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
        var price = new LlmSpendStore.Price(eur, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
        var pricing = new LlmSpendStore.Pricing(2, price);
        assertThat(admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("new", 1),
                        "caller",
                        MODEL,
                        pricing,
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        10_000))
                .isTrue();
        admission.cancel(old);
        assertThatThrownBy(() -> admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("over", 1),
                        "caller",
                        MODEL,
                        pricing,
                        LlmRoutingSignal.Kind.CHAT,
                        3,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void releasesRefundedDatabaseHolds() {
        var admission = new LlmLocalBudgetAdmission();
        var daily = calendar(LlmSpendStore.Period.DAY, 0, 0);
        var policy = daily.teams().get("team").budget();
        for (var pending : List.of(
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.TWO, BigDecimal.ZERO),
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TWO))) {
            var held = new LlmSpendStore.BudgetState(policy, 0, 86_400_000, pending);
            var peer = new JdbcLlmBudgetSnapshot(Map.of("team", held), Map.of(), Map.of());
            assertThatThrownBy(() -> reserve(admission, peer, "blocked", 1)).isInstanceOf(LlmSpendStore.Exceeded.class);
        }
        var a = reserve(admission, daily, "first", 2);
        admission.finish(a, null, null, false);
        var b = reserve(admission, daily, "second", 3);
        admission.finish(b, new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000), null, false);
        assertThatThrownBy(() -> reserve(admission, daily, "beyond", 4)).isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void reconcilesOverlappingWindows() {
        long tuesday = 5 * 86_400_000L;
        var admission = new LlmLocalBudgetAdmission();
        var daily = calendar(LlmSpendStore.Period.DAY, tuesday, 0);
        var weekly = calendar(LlmSpendStore.Period.WEEK, tuesday, 1);
        var a = reserve(admission, daily, "active", tuesday);
        assertThatThrownBy(() -> reserve(admission, weekly, "blocked", tuesday + 1))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.cancel(a);
        reserve(admission, weekly, "replacement", tuesday + 2);
        assertThatThrownBy(() -> reserve(admission, weekly, "expired", tuesday + 20_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void aLateCompletionReplacesItsOwnHoldWhenAnotherRequestAlreadyCheckedTheBalance() {
        var budget = calendar(LlmSpendStore.Period.DAY, 0, 0);
        var admission = new LlmLocalBudgetAdmission();
        var slow = reserve(admission, budget, "stream", 1);
        var other = reserve(admission, budget, "other", 20_000);
        assertThatThrownBy(() -> reserve(admission, budget, "beyond", 20_001))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.finish(slow, new LlmUsageStore.Counts(0, 0, null, 0), null, false);
        reserve(admission, budget, "replacement", 20_002);
        admission.cancel(other);
    }

    @Test
    void pressureReclaimsExpiredEntriesButPreservesTheirUnknownCost() {
        var budget = new LlmSpendStore.Budget(1, USD, BigDecimal.valueOf(8193));
        var state = new LlmSpendStore.BudgetState(
                budget,
                0,
                86_400_000,
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
        var snapshot = new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
        var admission = new LlmLocalBudgetAdmission();
        for (int i = 0; i < 8192; i++) reserve(admission, snapshot, "attempt-" + i, 1);
        assertThatThrownBy(() -> reserve(admission, snapshot, "busy", 2))
                .isInstanceOf(LlmBillingHealth.Unverified.class);
        reserve(admission, snapshot, "final", 20_000);
        assertThatThrownBy(() -> reserve(admission, snapshot, "over", 20_001))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void queuedUnknownCostIsSeparateFromAnExistingPeerHold() {
        var daily = calendar(LlmSpendStore.Period.DAY, 0, 0);
        var policy = daily.teams().get("team").budget();
        for (var remote : List.of(
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO),
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE))) {
            var admission = new LlmLocalBudgetAdmission();
            var peer = new JdbcLlmBudgetSnapshot(
                    Map.of("team", new LlmSpendStore.BudgetState(policy, 0, 86_400_000, remote)), Map.of(), Map.of());
            var local = reserve(admission, peer, "unknown", 1);
            admission.finish(local, null, null, false, true);
            assertThatThrownBy(() -> reserve(admission, peer, "over", 2)).isInstanceOf(LlmSpendStore.Exceeded.class);
            admission.writing(local);
            admission.writing(local);
            var replacement = reserve(admission, daily, "replacement", 3);
            admission.finish(replacement, null, null, true, true);
            reserve(admission, daily, "refunded", 4);
        }
    }

    @Test
    void aPendingChargeFollowsItsAttemptIntoAnOverlappingWindow() {
        long tuesday = 5 * 86_400_000L;
        var daily = calendar(LlmSpendStore.Period.DAY, tuesday, 0);
        var weekly = calendar(LlmSpendStore.Period.WEEK, tuesday, 0);
        var admission = new LlmLocalBudgetAdmission();
        var local = reserve(admission, daily, "completed", tuesday);
        admission.finish(local, new LlmUsageStore.Counts(2_000_000, 0, null, 2_000_000), null, false, true);
        assertThatThrownBy(() -> reserve(admission, weekly, "over", tuesday + 1))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.writing(local);
        assertThatThrownBy(() -> reserve(admission, weekly, "over", tuesday + 2))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void preservesHoldsOnPeerRefresh() {
        var admission = new LlmLocalBudgetAdmission();
        var daily = calendar(LlmSpendStore.Period.DAY, 0, 0);
        var peer = calendar(LlmSpendStore.Period.DAY, 0, 1);
        var pending = reserve(admission, daily, "pending", 1);
        assertThatThrownBy(() -> reserve(admission, peer, "beyond", 2)).isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.cancel(pending);
        reserve(admission, peer, "replacement", 3);
        assertThatThrownBy(() -> reserve(admission, peer, "beyond", 4)).isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    private static JdbcLlmBudgetSnapshot calendar(LlmSpendStore.Period period, long instant, int charged) {
        var window = period.window(instant, "UTC");
        var budget = new LlmSpendStore.Budget(1, USD, BigDecimal.valueOf(2), period, "UTC");
        var state = new LlmSpendStore.BudgetState(
                budget,
                window.startsAtMs(),
                window.resetsAtMs(),
                new LlmSpendStore.Totals(USD, BigDecimal.valueOf(charged), BigDecimal.ZERO, BigDecimal.ZERO));
        return new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
    }

    private static LlmUsageStore.Key reserve(
            LlmLocalBudgetAdmission admission, JdbcLlmBudgetSnapshot snapshot, String id, long now) {
        var key = new LlmUsageStore.Key(id, 1);
        assertThat(admission.begin(
                        snapshot,
                        key,
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        now,
                        10_000))
                .isTrue();
        return key;
    }

    @Test
    void concurrentRequestsCannotReservePastTheNodeBudget() throws Exception {
        var budget = new LlmSpendStore.Budget(1, USD, BigDecimal.TEN);
        var state = new LlmSpendStore.BudgetState(
                budget,
                0,
                86_400_000,
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
        var snapshot = new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
        var admission = new LlmLocalBudgetAdmission();
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(16)) {
            var jobs = java.util.stream.IntStream.range(0, 32)
                    .mapToObj(index -> workers.submit(() -> {
                        start.await();
                        try {
                            return admission.begin(
                                    snapshot,
                                    new LlmUsageStore.Key("request-" + index, 1),
                                    "caller",
                                    MODEL,
                                    new LlmSpendStore.Pricing(1, PRICE),
                                    LlmRoutingSignal.Kind.CHAT,
                                    1000,
                                    10_000);
                        } catch (LlmSpendStore.Exceeded expected) {
                            return false;
                        }
                    }))
                    .toList();
            start.countDown();
            int accepted = 0;
            for (var job : jobs) if (job.get()) accepted++;
            assertThat(accepted).isEqualTo(10);
        } finally {
            start.countDown();
        }
    }

    @Test
    void reservesAndSettlesHoldsWithoutDatabaseAndRetainsUncertainCosts() {
        var budget = new LlmSpendStore.Budget(1, USD, BigDecimal.TEN);
        var state = new LlmSpendStore.BudgetState(
                budget,
                0,
                86_400_000,
                new LlmSpendStore.Totals(USD, BigDecimal.valueOf(8), BigDecimal.ZERO, BigDecimal.ZERO));
        var snapshot = new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
        var admission = new LlmLocalBudgetAdmission();
        var first = new LlmUsageStore.Key("one", 1);
        assertThat(admission.begin(
                        snapshot,
                        first,
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1000,
                        10_000))
                .isTrue();
        admission.finish(first, new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000), null, false);
        var second = new LlmUsageStore.Key("two", 1);
        assertThat(admission.begin(
                        snapshot,
                        second,
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1001,
                        10_000))
                .isTrue();
        admission.finish(second, null, null, false);
        assertThatThrownBy(() -> admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("three", 1),
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1002,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    @Test
    void enforcesScopedAndConditionalBudgetsAndRequiresMatchingPrice() {
        var zero = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        var scoped = new LlmSpendStore.ScopedBudget(1, USD, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
        var scopedState = new LlmSpendStore.ScopedBudgetState(scoped, 0, 86_400_000, zero);
        var scope = new JdbcLlmBudgetSnapshot.ScopedKey(
                "team", LlmSpendStore.Scope.PROVIDER, StableKeyHash.sha256("provider"));
        var conditional = new LlmSpendStore.ConditionalBudget(
                "rule",
                1,
                new LlmQuotaPolicy.Match(null, "model", null),
                Map.of(),
                new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ONE, LlmSpendStore.Period.DAY, "UTC"));
        var snapshot = new JdbcLlmBudgetSnapshot(
                Map.of(),
                Map.of(scope, scopedState),
                Map.of("team", List.of(new LlmSpendStore.ConditionalBudgetState(conditional, 0, 86_400_000, zero))));
        var admission = new LlmLocalBudgetAdmission();
        assertThatThrownBy(() -> admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("missing", 1),
                        "caller",
                        MODEL,
                        null,
                        LlmRoutingSignal.Kind.CHAT,
                        1000,
                        10_000))
                .isInstanceOf(LlmSpendStore.PriceRequired.class);
        var first = new LlmUsageStore.Key("one", 1);
        assertThat(admission.begin(
                        snapshot,
                        first,
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1000,
                        10_000))
                .isTrue();
        assertThatThrownBy(() -> admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("two", 1),
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1000,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.cancel(first);
        assertThat(admission.begin(
                        snapshot,
                        new LlmUsageStore.Key("three", 1),
                        "caller",
                        MODEL,
                        new LlmSpendStore.Pricing(1, PRICE),
                        LlmRoutingSignal.Kind.CHAT,
                        1000,
                        10_000))
                .isTrue();
    }
}
