package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalQuotaAdmissionTest {
    @Test
    void cancelledAdmissionReleasesBothDirectAndConditionalReservations() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.MODEL, "model");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var rule = new LlmQuotaPolicy(
                "rule",
                1,
                new LlmQuotaPolicy.Definition(
                        "rule",
                        true,
                        new LlmQuotaPolicy.Match(null, "model", null),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        1,
                        List.of()));
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of("team", List.of(rule)), Map.of());
        var first = new LlmUsageStore.Key("one", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 1000, true)
                        .admitted())
                .isTrue();
        quota.cancel(first);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("two", 1), "caller", model, 1000, 1000, true)
                        .admitted())
                .isTrue();
    }

    @Test
    void conditionalRuleUsesPersistedBaselineAndResetsItsWindow() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var rule = new LlmQuotaPolicy(
                "policy",
                1,
                new LlmQuotaPolicy.Definition(
                        "rule",
                        true,
                        new LlmQuotaPolicy.Match(null, null, "provider"),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        2,
                        List.of()));
        var key = new JdbcLlmQuotaSnapshot.CounterKey("policy", "team");
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(), Map.of("team", List.of(rule)), Map.of(key, new JdbcLlmQuotaSnapshot.Counter(0, 1)));
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("one", 1), "caller", model, 1000, 100, true)
                        .admitted())
                .isTrue();
        assertThatThrownBy(
                        () -> quota.begin(snapshot, new LlmUsageStore.Key("two", 1), "caller", model, 1001, 100, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class)
                .satisfies(error -> assertThat(((LlmQuotaStore.Exceeded) error).targetOnly())
                        .isTrue());
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next", 1), "caller", model, 61_000, 100, true)
                        .admitted())
                .isTrue();
    }

    @Test
    void enforcesLocalConcurrencyAndMinuteLimitsAndReconcilesTokens() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(3L, 1L, 5L, 20L), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
        var first = new LlmUsageStore.Key("first", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 10_000, true)
                        .admitted())
                .isTrue();
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("second", 1), "caller", model, 1001, 10_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        quota.finish(first, new LlmUsageStore.Counts(4, 2, null, 6));
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("third", 1), "caller", model, 1002, 10_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next-minute", 1), "caller", model, 61_000, 10_000, true)
                        .admitted())
                .isTrue();
    }

    @Test
    void duplicateAttemptsAndExpiredLeasesDoNotBlockForever() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.MODEL, "model");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(null, 1L, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
        var first = new LlmUsageStore.Key("first", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 100, true)
                        .admitted())
                .isTrue();
        assertThat(quota.begin(snapshot, first, "caller", model, 1001, 100, true)
                        .admitted())
                .isFalse();
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next", 1), "caller", model, 1100, 100, true)
                        .admitted())
                .isTrue();
    }
}
