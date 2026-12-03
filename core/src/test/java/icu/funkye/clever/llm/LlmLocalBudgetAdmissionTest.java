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
