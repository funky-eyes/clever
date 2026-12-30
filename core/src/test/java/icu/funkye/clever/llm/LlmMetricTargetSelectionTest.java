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
    void reusesAnUnchangedImmutableTierWithoutChangingFallbackOrSessionValidation() {
        var a = route("a", 0, ROUND_ROBIN, 1);
        var b = route("b", 1, ROUND_ROBIN, 1);
        var c = route("c", 2, ROUND_ROBIN, 1);
        var tier = List.of(a, b, c);
        var trace = new LlmRequestExplanation("request", null);
        assertThat(trace.filter(tier, ignored -> true, "unused")).isSameAs(tier);
        assertThat(trace.filter(tier, route -> route != b, "blocked")).containsExactly(a, c);
        assertThat(trace.filter(tier, route -> false, "blocked")).isEmpty();
        assertThat(selection.order(tier, "caller", List.of())).isSameAs(tier);
        assertThat(selection.order(tier, "caller", List.of())).containsExactly(b, a, c);
        assertThat(selection.order(tier, "caller", List.of())).containsExactly(c, a, b);
        assertThat(tier).containsExactly(a, b, c);
        var singleton = List.of(route("only", 0, CONSISTENT_HASH, 1));
        assertThatThrownBy(() -> selection.order(singleton, "caller", List.of("invalid header")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(selection.order(singleton, "caller", List.of("ok"))).isSameAs(singleton);
    }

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

    @Test
    void cyclicOrderRotatesOnlyWithinTheSelectedTierAndKeepsWeightedPicks() {
        var options =
                LlmRoutingOptions.fromStorage("""
            {"fallback_order":"cyclic","targets":{}}
            """);
        var a = route("a", 0, ROUND_ROBIN, 1, 0, options);
        var b = route("b", 1, ROUND_ROBIN, 3, 0, options);
        var c = route("c", 2, ROUND_ROBIN, 1, 0, options);
        var pool = List.of(a, b, c);
        for (var expected : List.of(List.of(b, c, a), pool, List.of(b, c, a), List.of(c, a, b), List.of(b, c, a))) {
            assertThat(selection.order(pool, "caller", List.of(), Map.of(), 1, 1))
                    .containsExactlyElementsOf(expected);
        }
        var lower = route("c", 2, ROUND_ROBIN, 100, -1, options);
        assertThat(selection.order(List.of(a, b, lower), "caller", List.of(), Map.of(), 1, 1))
                .containsExactly(b, a, lower);
        var registered =
                List.of(route("a", 0, ROUND_ROBIN, 1), route("b", 1, ROUND_ROBIN, 3), route("c", 2, ROUND_ROBIN, 1));
        assertThat(selection.order(registered, "caller", List.of(), Map.of(), 1, 1))
                .extracting(LlmRegistry.Route::providerId)
                .containsExactly("b", "a", "c");
    }

    @Test
    void higherTiersComeFirstWithEveryStrategyAndUnpricedTargetsAreStillExcluded() {
        var signals = Map.of(
                "earlier", new LlmRoutingSignal(quote(USD, 1, 1).price(), 1.0, 0),
                "preferred", new LlmRoutingSignal(quote(USD, 100, 100).price(), 100.0, 100));
        for (var strategy : LlmRegistry.RoutingStrategy.values()) {
            var earlier = route("earlier", 0, strategy, 100, -5);
            var preferred = route("preferred", 1, strategy, 1, 0);
            assertThat(selection.order(List.of(earlier, preferred), "caller", List.of("session"), signals, 1, 1))
                    .as(strategy.wireName())
                    .containsExactly(preferred, earlier);
        }
        var earlier = route("earlier", 0, LEAST_COST, 1, -5);
        var preferred = route("preferred", 1, LEAST_COST, 1, 0);
        assertThat(selection.order(
                        List.of(earlier, preferred),
                        "caller",
                        List.of(),
                        Map.of("earlier", signals.get("earlier")),
                        1,
                        1))
                .containsExactly(earlier);
    }

    private static LlmRegistry.Route route(String id, int priority, LlmRegistry.RoutingStrategy strategy, int weight) {
        return route(id, priority, strategy, weight, 0);
    }

    private static LlmRegistry.Route route(
            String id, int priority, LlmRegistry.RoutingStrategy strategy, int weight, int priorityTier) {
        return route(id, priority, strategy, weight, priorityTier, LlmRoutingOptions.DEFAULT);
    }

    private static LlmRegistry.Route route(
            String id,
            int priority,
            LlmRegistry.RoutingStrategy strategy,
            int weight,
            int priorityTier,
            LlmRoutingOptions options) {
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
                LlmRetryPolicy.DEFAULT,
                null,
                null,
                LlmRegistry.Capability.CHAT,
                priorityTier,
                LlmRoutingTags.EMPTY,
                "alias",
                LlmTargetTimeouts.DEFAULT,
                LlmModelNetworks.NONE,
                LlmResponsesSurface.AUTO,
                LlmEffortMapping.DEFAULT,
                LlmInstructionPolicy.LEGACY,
                options);
    }

    private static LlmRoutingSignal quote(LlmSpendStore.Currency currency, int input, int output) {
        var price = new LlmSpendStore.Price(
                currency, BigDecimal.valueOf(input), null, BigDecimal.valueOf(output), BigDecimal.ONE);
        return new LlmRoutingSignal(new LlmSpendStore.Pricing(2, price), null, 0);
    }
}
