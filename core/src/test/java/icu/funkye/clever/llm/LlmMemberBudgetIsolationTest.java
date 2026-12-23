package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Per-team-member spend isolation that the broader admission suite does not pin: raising the policy
 * limit lets a previously blocked member proceed, and the same person in two teams keeps independent
 * balances.
 */
class LlmMemberBudgetIsolationTest {
    private static final LlmSpendStore.Currency USD = LlmSpendStore.Currency.USD;
    // One dollar per million tokens in and out, one dollar provisional hold (matches the admission suite).
    private static final LlmSpendStore.Price PRICE =
            new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
    private static final LlmSpendStore.Pricing PRICING = new LlmSpendStore.Pricing(1, PRICE);

    @Test
    void raisingThePolicyLimitLetsAPreviouslyBlockedMemberProceed() {
        var admission = new LlmLocalBudgetAdmission();
        // Policy v1, limit 1: the first request fits, settles a normal 1-dollar charge and exhausts the limit.
        var oneDollar = memberSnapshot("team", "alice", BigDecimal.ONE, 1);
        var first = reserve(admission, oneDollar, "team", "alice", "t1", 1);
        admission.finish(first, settled(), null, false);
        assertThatThrownBy(() -> reserve(admission, oneDollar, "team", "alice", "t2", 2))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        // The operator raises the member limit to 2 as a new policy version.
        var twoDollars = memberSnapshot("team", "alice", BigDecimal.TWO, 2);
        // The request refused under v1 now fits under v2 and settles a normal 1-dollar charge, so total 2.
        var third = reserve(admission, twoDollars, "team", "alice", "t3", 3);
        admission.finish(third, settled(), null, false);
        // This refusal is the meaningful assertion: it proves raising the limit did not discard the
        // already-settled 1 dollar. Total would be 3 against the new limit of 2, so admission must deny.
        // If the policy change dropped the settled estimate, this fourth request would be wrongly admitted.
        assertThatThrownBy(() -> reserve(admission, twoDollars, "team", "alice", "t4", 4))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, denied -> {
                    // The denial must be the team-member budget, not a stale or target-only refusal.
                    assertThat(denied).hasMessageContaining("team member");
                    assertThat(denied.targetOnly()).isFalse();
                });
    }

    @Test
    void theSameMemberInTwoTeamsKeepsIndependentBalances() {
        var admission = new LlmLocalBudgetAdmission();
        var teamA = memberSnapshot("team-a", "alice", BigDecimal.ONE, 1);
        var teamB = memberSnapshot("team-b", "alice", BigDecimal.ONE, 1);
        // Exhaust alice's balance in team A.
        var first = reserve(admission, teamA, "team-a", "alice", "t1", 1);
        admission.finish(first, settled(), null, false);
        assertThatThrownBy(() -> reserve(admission, teamA, "team-a", "alice", "t2", 2))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, denied -> {
                    // A member denial must stay request-wide, never a target-only routing hint.
                    assertThat(denied.targetOnly()).isFalse();
                });
        // The same member id in another team is a different balance and remains usable.
        reserve(admission, teamB, "team-b", "alice", "t3", 3);
    }

    @Test
    void aRefundOnlyRestoresTheHoldingMembersBalanceOnce() {
        var admission = new LlmLocalBudgetAdmission();
        var alice = memberSnapshot("team", "alice", BigDecimal.ONE, 1);
        var bob = memberSnapshot("team", "bob", BigDecimal.ONE, 1);
        var first = reserve(admission, alice, "team", "alice", "first", 1);
        var other = reserve(admission, bob, "team", "bob", "other", 2);
        admission.finish(other, null, null, true);
        assertThatThrownBy(() -> reserve(admission, alice, "team", "alice", "blocked", 3))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.finish(first, null, null, true);
        var retry = reserve(admission, alice, "team", "alice", "retry", 4);
        admission.finish(first, null, null, true);
        assertThatThrownBy(() -> reserve(admission, alice, "team", "alice", "duplicate", 5))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        admission.finish(retry, settled(), null, false);
        assertThatThrownBy(() -> reserve(admission, alice, "team", "alice", "spent", 6))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    private static LlmUsageStore.Counts settled() {
        return new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000);
    }

    /** One MEMBER policy whose subject (target key) is the team id, plus this member's loaded baseline. */
    private static JdbcLlmBudgetSnapshot memberSnapshot(String team, String member, BigDecimal limit, long version) {
        var policyKey =
                new JdbcLlmBudgetSnapshot.ScopedKey(team, LlmSpendStore.Scope.MEMBER, StableKeyHash.sha256(team));
        var policy = new LlmSpendStore.ScopedBudget(version, USD, limit, LlmSpendStore.Enforcement.BLOCK, List.of());
        var zero = new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        var memberKey =
                new JdbcLlmBudgetSnapshot.ScopedKey(team, LlmSpendStore.Scope.MEMBER, StableKeyHash.sha256(member));
        return new JdbcLlmBudgetSnapshot(
                Map.of(),
                Map.of(policyKey, new LlmSpendStore.ScopedBudgetState(policy, 0, 86_400_000, zero)),
                Map.of(),
                Map.of(memberKey, zero),
                Map.of());
    }

    private static LlmRegistry.Model member(String team, String id) {
        return new LlmRegistry.Model(
                "model",
                team,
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

    private static LlmUsageStore.Key reserve(
            LlmLocalBudgetAdmission admission,
            JdbcLlmBudgetSnapshot snapshot,
            String team,
            String member,
            String requestId,
            long now) {
        var key = new LlmUsageStore.Key(requestId, 1);
        assertThat(admission.begin(
                        snapshot,
                        key,
                        "token-" + requestId,
                        member(team, member),
                        PRICING,
                        LlmRoutingSignal.Kind.CHAT,
                        now,
                        10_000))
                .isTrue();
        return key;
    }
}
