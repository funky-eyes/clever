package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LlmLocalRoutingSignalsTest {
    @Test
    void liveAttemptsAndSuccessfulLatencyAreScopedAndExpire() {
        var signals = new LlmLocalRoutingSignals();
        var model = new LlmRegistry.Model("model", "team", "alias", "provider", "upstream", true, 1);
        var attempt = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 4, 1000, null);
        var pending = new LlmLocalRoutingSignals.Pending(model, attempt, true, 10_000);
        var route = route("team", "provider", 4);
        var other = route("other-team", "other", 4);

        var during = signals.read(
                List.of(route, other),
                LlmRoutingSignal.Kind.RESPONSES,
                false,
                List.of(pending),
                ignored -> null,
                10_100);
        assertThat(during.get("provider").inFlight()).isOne();
        assertThat(during.get("other").inFlight()).isZero();
        assertThat(signals.read(
                                List.of(route),
                                LlmRoutingSignal.Kind.CHAT,
                                true,
                                List.of(pending),
                                ignored -> null,
                                11_000)
                        .get("provider")
                        .inFlight())
                .isZero();

        signals.completed(pending, LlmStreamOutcome.SUCCESS, 200, 50L);
        signals.completed(
                new LlmLocalRoutingSignals.Pending(model, attempt, true, 10_001), LlmStreamOutcome.SUCCESS, 400, 150L);
        signals.completed(pending, LlmStreamOutcome.UPSTREAM_ERROR, 1, 1L);
        assertThat(signals.read(List.of(route), LlmRoutingSignal.Kind.CHAT, true, List.of(), ignored -> null, 10_500)
                        .get("provider")
                        .latencyNanos())
                .isEqualTo(100.0);
        assertThat(signals.read(List.of(route), LlmRoutingSignal.Kind.CHAT, false, List.of(), ignored -> null, 10_500)
                        .get("provider")
                        .latencyNanos())
                .isNull();
        assertThat(signals.read(List.of(route), LlmRoutingSignal.Kind.CHAT, true, List.of(), ignored -> null, 70_002)
                        .get("provider")
                        .latencyNanos())
                .isNull();
        assertThat(signals.read(
                                List.of(route("team", "provider", 5)),
                                LlmRoutingSignal.Kind.CHAT,
                                true,
                                List.of(),
                                ignored -> null,
                                10_500)
                        .get("provider")
                        .latencyNanos())
                .isNull();
    }

    @Test
    void retainsNewestEightStartsIncludingOutOfOrderCompletionsAndTies() {
        var signals = new LlmLocalRoutingSignals();
        var model = new LlmRegistry.Model("model", "team", "alias", "provider", "upstream", true, 1);
        var attempt = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 4, 1000, null);
        for (int start : new int[] {2, 5, 9, 3, 7, 4, 8, 1, 6}) {
            signals.completed(
                    new LlmLocalRoutingSignals.Pending(model, attempt, false, start),
                    LlmStreamOutcome.SUCCESS,
                    start,
                    null);
        }
        signals.completed(
                new LlmLocalRoutingSignals.Pending(model, attempt, false, 2), LlmStreamOutcome.SUCCESS, 99, null);
        assertThat(signals.read(
                                List.of(route("team", "provider", 4)),
                                LlmRoutingSignal.Kind.CHAT,
                                false,
                                List.of(),
                                ignored -> null,
                                10)
                        .get("provider")
                        .latencyNanos())
                .isEqualTo(5.5);
    }

    private static LlmRegistry.Route route(String team, String provider, long version) {
        return new LlmRegistry.Route(
                team,
                "alias",
                "model",
                1,
                provider,
                version,
                "https://example.invalid/v1",
                0,
                "openai",
                LlmRegistry.RoutingStrategy.LEAST_BUSY,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "upstream",
                LlmRegistry.Capability.CHAT,
                0);
    }
}
