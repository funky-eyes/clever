package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Conditional tag matching across alias and per-target resolution, including the failover contract:
 * a {@code model_tag} supplied only by one target must exclude that candidate without denying the whole
 * request, while a {@code tag:} caller condition and an alias-wide {@code model_tag} apply to every target.
 */
class LlmBudgetTagMatchingTest {
    private static final LlmSpendStore.Currency USD = LlmSpendStore.Currency.USD;

    private static LlmRegistry.Model target(String providerId) {
        return new LlmRegistry.Model("model", "team", "chat", providerId, "native", true, 0);
    }

    private static LlmSpendStore.ConditionalSelectors selectors(
            Map<String, String> callerTags, Map<String, String> modelTags) {
        return new LlmSpendStore.ConditionalSelectors(
                new LlmQuotaPolicy.Match(null, null, null), Map.of(), null, Map.of(), null, callerTags, modelTags);
    }

    private static LlmSpendStore.ConditionalBudgetState blocked(
            String id, LlmSpendStore.ConditionalSelectors selectors) {
        var terms = new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ZERO, LlmSpendStore.Period.DAY, "UTC");
        var totals = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        return new LlmSpendStore.ConditionalBudgetState(
                new LlmSpendStore.ConditionalBudget(id, 1, selectors, terms), 0, 86_400_000, totals);
    }

    private static JdbcLlmBudgetSnapshot snapshot(LlmSpendStore.ConditionalBudgetState... states) {
        return new JdbcLlmBudgetSnapshot(Map.of(), Map.of(), Map.of("team", List.of(states)));
    }

    private static LlmRegistry.Model resolved(
            LlmRegistry.Model model, Map<LlmBudgetTags.Key, LlmBudgetTags.Assignment> bindings) {
        return LlmBudgetTags.resolve(bindings, "token", model);
    }

    @Test
    void callerTagRuleAppliesToEveryTarget() {
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "team/team"), new LlmBudgetTags.Assignment(1, Map.of("region", "west")));
        var rule = selectors(Map.of("region", "west"), Map.of());
        var primary = resolved(target("primary"), bindings);
        var backup = resolved(target("backup"), bindings);
        assertThat(rule.matches("token", primary)).isTrue();
        assertThat(rule.matches("token", backup)).isTrue();
        // A caller tag is identical for every target, so a denial is request-wide, never target-only.
        assertThat(rule.targetOnly(primary)).isFalse();
        assertThat(rule.targetOnly(backup)).isFalse();
        var admission = new LlmLocalBudgetAdmission();
        var policies = snapshot(blocked("caller-rule", rule));
        assertThatThrownBy(() -> reserve(admission, policies, "primary", primary))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
        assertThatThrownBy(() -> reserve(admission, policies, "backup", backup))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
        // The preview must not mark an individual provider blocked for a request-wide denial.
        assertThat(admission.excluded(policies, "token", primary, null, 1)).isFalse();
        assertThat(admission.excluded(policies, "token", backup, null, 1)).isFalse();
    }

    @Test
    void modelTagOnOneTargetDeniesOnlyThatCandidate() {
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "target/model:primary"),
                new LlmBudgetTags.Assignment(1, Map.of("pool", "primary")));
        var rule = selectors(Map.of(), Map.of("pool", "primary"));
        var primary = resolved(target("primary"), bindings);
        var backup = resolved(target("backup"), bindings);
        assertThat(rule.matches("token", primary)).isTrue();
        // The backup target does not carry the tag, so the rule does not apply to it at all.
        assertThat(rule.matches("token", backup)).isFalse();
        assertThat(rule.targetOnly(primary)).isTrue();
        var admission = new LlmLocalBudgetAdmission();
        var policies = snapshot(blocked("model-rule", rule));
        assertThat(admission.excluded(policies, "token", primary, null, 1)).isTrue();
        assertThat(admission.excluded(policies, "token", backup, null, 1)).isFalse();
        // Denying one candidate reports target-only so the router may advance to the backup.
        assertThatThrownBy(() -> reserve(admission, policies, "primary", primary))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isTrue());
        // The other target is admitted, so the request can still be served after failover.
        assertThat(admission.begin(
                        policies,
                        new LlmUsageStore.Key("backup", 1),
                        "token",
                        backup,
                        null,
                        LlmRoutingSignal.Kind.CHAT,
                        1,
                        1000))
                .isTrue();
    }

    @Test
    void twoEligiblePreviewsContendForOneTargetHoldAndTheLoserCanUseTheBackup() throws Exception {
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "target/model:primary"),
                new LlmBudgetTags.Assignment(1, Map.of("pool", "primary")));
        var rule = selectors(Map.of(), Map.of("pool", "primary"));
        var primary = resolved(target("primary"), bindings);
        var backup = resolved(target("backup"), bindings);
        var admission = new LlmLocalBudgetAdmission();
        var terms = new LlmSpendStore.ConditionalTerms(USD, BigDecimal.ONE, LlmSpendStore.Period.DAY, "UTC");
        var policies = snapshot(new LlmSpendStore.ConditionalBudgetState(
                new LlmSpendStore.ConditionalBudget("pool", 1, rule, terms),
                0,
                86_400_000,
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO)));
        var price = new LlmSpendStore.Pricing(
                1, new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var previewed = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = IntStream.range(0, 2)
                    .mapToObj(i -> workers.submit(() -> {
                        var key = new LlmUsageStore.Key("request-" + i, 1);
                        assertThat(admission.excluded(policies, "token", primary, price, 1))
                                .isFalse();
                        previewed.await(5, TimeUnit.SECONDS);
                        try {
                            assertThat(admission.begin(
                                            policies,
                                            key,
                                            "token",
                                            primary,
                                            price,
                                            LlmRoutingSignal.Kind.CHAT,
                                            1,
                                            1000))
                                    .isTrue();
                            return primary;
                        } catch (LlmSpendStore.Exceeded denied) {
                            assertThat(denied.targetOnly()).isTrue();
                            assertThat(admission.excluded(policies, "token", backup, price, 1))
                                    .isFalse();
                            assertThat(admission.begin(
                                            policies, key, "token", backup, price, LlmRoutingSignal.Kind.CHAT, 1, 1000))
                                    .isTrue();
                            return backup;
                        }
                    }))
                    .toList();
            assertThat(List.of(
                            attempts.getFirst().get(10, TimeUnit.SECONDS),
                            attempts.getLast().get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(primary, backup);
        }
        assertThat(admission.excluded(policies, "token", primary, price, 2)).isTrue();
        for (int i = 0; i < 2; i++) admission.finish(new LlmUsageStore.Key("request-" + i, 1), null, null, true);
        assertThat(admission.excluded(policies, "token", primary, price, 3)).isFalse();
    }

    @Test
    void aliasModelTagIsSharedAcrossEveryTarget() {
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "model/model"),
                new LlmBudgetTags.Assignment(1, Map.of("pool", "primary")));
        var rule = selectors(Map.of(), Map.of("pool", "primary"));
        var primary = resolved(target("primary"), bindings);
        var backup = resolved(target("backup"), bindings);
        assertThat(rule.matches("token", primary)).isTrue();
        assertThat(rule.matches("token", backup)).isTrue();
        // The alias alone satisfies the tag, so the denial applies to every target (request-wide).
        assertThat(rule.targetOnly(primary)).isFalse();
        assertThat(rule.targetOnly(backup)).isFalse();
        var admission = new LlmLocalBudgetAdmission();
        var policies = snapshot(blocked("alias-rule", rule));
        assertThatThrownBy(() -> reserve(admission, policies, "backup", backup))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
    }

    @Test
    void callerTokenLayerOverridesTeamForTagMatching() {
        var bindings = Map.of(
                new LlmBudgetTags.Key("team", "team/team"),
                new LlmBudgetTags.Assignment(1, Map.of("region", "west")),
                new LlmBudgetTags.Key("team", "caller/token"),
                new LlmBudgetTags.Assignment(1, Map.of("region", "east")));
        var primary = resolved(target("primary"), bindings);
        assertThat(primary.budgetTags().caller()).containsEntry("region", "east");
        // The rule requires west; the caller token layer overrode the team value, so it must not match.
        var rule = selectors(Map.of("region", "west"), Map.of());
        assertThat(rule.matches("token", primary)).isFalse();
        var admission = new LlmLocalBudgetAdmission();
        assertThat(admission.begin(
                        snapshot(blocked("precedence-rule", rule)),
                        new LlmUsageStore.Key("precedence", 1),
                        "token",
                        primary,
                        null,
                        LlmRoutingSignal.Kind.CHAT,
                        1,
                        1000))
                .isTrue();
    }

    private static boolean reserve(
            LlmLocalBudgetAdmission admission,
            JdbcLlmBudgetSnapshot policies,
            String requestId,
            LlmRegistry.Model model) {
        return admission.begin(
                policies,
                new LlmUsageStore.Key(requestId, 1),
                "token",
                model,
                null,
                LlmRoutingSignal.Kind.CHAT,
                1,
                1000);
    }
}
