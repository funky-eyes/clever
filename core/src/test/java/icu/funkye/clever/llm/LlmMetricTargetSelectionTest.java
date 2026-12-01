package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.LlmRegistry.RoutingStrategy.*;
import static icu.funkye.clever.llm.LlmSpendStore.Currency.EUR;
import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static org.assertj.core.api.Assertions.*;

class LlmMetricTargetSelectionTest {
    private final LlmTargetSelection selection = new LlmTargetSelection();

    @Test
    void usesExactEstimatedCostAndRejectsIncomparableQuotes() {
        var a = route("a", 0, LEAST_COST, 1);
        var b = route("b", 1, LEAST_COST, 1);
        var routes = List.of(a, b);
        var signals = Map.of("a", quote(USD, 1, 9), "b", quote(USD, 9, 1));
        assertThat(selection.order(routes, "caller", List.of(), signals, 20, 1)).containsExactly(a, b);
        assertThat(selection.order(routes, "caller", List.of(), signals, 1, 20)).containsExactly(b, a);
        assertThat(selection.order(routes, "caller", List.of(), signals, 1, 1)).containsExactly(a, b);
        assertThat(selection.order(routes, "caller", List.of(), Map.of("b", quote(USD, 1, 1)), 1, 1))
                .containsExactly(b);
        assertThatThrownBy(() -> selection.order(
                        routes, "caller", List.of(), Map.of("a", quote(USD, 1, 1), "b", quote(EUR, 1, 1)), 1, 1))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("routing_price_unavailable"));
        assertThatThrownBy(() -> selection.order(routes, "caller", List.of(), Map.of(), 1, 1))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                        .isEqualTo("routing_price_unavailable"));
    }

    @Test
    void prefersMeasuredLatencyAndUsesOrderedTiesForWeightedLoad() {
        var a = route("a", 0, LEAST_LATENCY, 1);
        var b = route("b", 1, LEAST_LATENCY, 1);
        assertThat(selection.order(
                        List.of(a, b), "caller", List.of(), Map.of("b", new LlmRoutingSignal(null, 10.0, 0)), 0, 0))
                .containsExactly(b, a);
        assertThat(selection.order(List.of(a, b), "caller", List.of(), Map.of(), 0, 0))
                .containsExactly(a, b);
        var primary = route("a", 0, LEAST_BUSY, 2);
        var backup = route("b", 1, LEAST_BUSY, 1);
        var routes = List.of(primary, backup);
        assertThat(selection.order(routes, "caller", List.of(), Map.of("a", new LlmRoutingSignal(null, null, 1)), 0, 0))
                .containsExactly(primary, backup);
        assertThat(selection.order(routes, "caller", List.of(), Map.of("a", new LlmRoutingSignal(null, null, 2)), 0, 0))
                .containsExactly(backup, primary);
    }

    private static LlmRegistry.Route route(String id, int priority, LlmRegistry.RoutingStrategy strategy, int weight) {
        return new LlmRegistry.Route(
                "team",
                "alias",
                "model",
                1,
                id,
                0,
                "https://example.invalid/v1",
                priority,
                "openai",
                strategy,
                weight,
                LlmRetryPolicy.DEFAULT);
    }

    private static LlmRoutingSignal quote(LlmSpendStore.Currency currency, int input, int output) {
        var price = new LlmSpendStore.Price(
                currency, BigDecimal.valueOf(input), null, BigDecimal.valueOf(output), BigDecimal.ONE);
        return new LlmRoutingSignal(new LlmSpendStore.Pricing(2, price), null, 0);
    }
}
