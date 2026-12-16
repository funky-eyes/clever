package icu.funkye.clever.llm;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real database storage for #472 team-member spend budgets: one {@code team_member} policy per team
 * gives each verified member an independent balance shared across that member's tokens, and the same
 * person in another team has a separate balance that is kept distinct in the published snapshot. The
 * existing unit tests only exercise the in-memory admission object with synthetic snapshots; this
 * drives the real JDBC spend and usage stores over H2 so the durable {@code u.member_id} attribution,
 * the per-team member grouping in {@code loadScopedTotals}, the token-scoped totals and the persisted
 * spend are all really exercised. It also pins two budget safety boundaries exercised through the same
 * stores: a stale price version must never overwrite the current configuration, and a zero provisional
 * hold may not accompany a positive rate.
 */
class LlmMemberBudgetJdbcIntegrationTest {
    private static final LlmSpendStore.Currency USD = LlmSpendStore.Currency.USD;
    private static final BigDecimal ZERO = BigDecimal.ZERO;
    // One dollar per million input and output tokens, one dollar provisional hold (as in the unit suites).
    private static final LlmSpendStore.Price PRICE =
            new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
    private static final LlmUsageStore.Counts ONE_DOLLAR = new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000);
    // Half a million input tokens settle to half a dollar under the same price, so the two teams differ.
    private static final LlmUsageStore.Counts HALF_DOLLAR = new LlmUsageStore.Counts(500_000, 0, null, 500_000);

    @Test
    void theSameMemberHasIndependentDurableBalancesPerTeamAndTwoTokensShareOneBalance() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            var alice = identities.createUser("alice-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            var teamA = identities
                    .createTeam(
                            "team-a-" + UUID.randomUUID(), "", null, List.of(new MemberSeed(alice.id(), "developer")))
                    .id();
            var teamB = identities
                    .createTeam(
                            "team-b-" + UUID.randomUUID(), "", null, List.of(new MemberSeed(alice.id(), "developer")))
                    .id();

            String providerA = UUID.randomUUID().toString();
            String providerB = UUID.randomUUID().toString();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            providerA, teamA, "provider-a", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            providerB, teamB, "provider-b", "https://example.invalid/v1", "openai", true, false, 0),
                    null);

            var usage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = usage.spend();
            spend.replacePricing(providerA, "native", 0, PRICE);
            spend.replacePricing(providerB, "native", 0, PRICE);

            // One team_member policy per team, each with a one-dollar limit and no separate per-member row.
            var memberPolicy =
                    new LlmSpendStore.ScopedBudget(0, USD, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
            spend.replaceScopedBudget(teamA, LlmSpendStore.Scope.MEMBER, teamA, memberPolicy);
            spend.replaceScopedBudget(teamB, LlmSpendStore.Scope.MEMBER, teamB, memberPolicy);

            var modelA = memberModel(teamA, providerA, alice.id());
            var modelB = memberModel(teamB, providerB, alice.id());

            // Token one of alice in team A is admitted and settles a full one-dollar charge.
            var tokenOne = attempt();
            assertThat(usage.begin(tokenOne, "token-one", modelA, false, 0)).isTrue();
            assertThat(usage.finish(tokenOne, LlmStreamOutcome.SUCCESS, ONE_DOLLAR, 10, null))
                    .isTrue();

            // The database attributes the charge to alice's member id, not the token, and the team-A balance
            // is exhausted, so a second token of the same member in team A shares the balance and is refused.
            try (var c = DriverManager.getConnection(url, "sa", "");
                    var query = c.prepareStatement(
                            "SELECT member_id,team_id FROM clever_llm_usage WHERE request_id=? AND attempt_no=?")) {
                query.setString(1, tokenOne.requestId());
                query.setInt(2, tokenOne.attempt());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo(alice.id());
                    assertThat(row.getString(2)).isEqualTo(teamA);
                }
            }
            var tokenTwo = attempt();
            assertThatThrownBy(() -> usage.begin(tokenTwo, "token-two", modelA, false, 0))
                    .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, denied -> {
                        assertThat(denied).hasMessageContaining("team member");
                        assertThat(denied.targetOnly()).isFalse();
                    });

            // The same person in team B is a different durable balance and settles a different amount (0.5).
            var tokenThree = attempt();
            assertThat(usage.begin(tokenThree, "token-one", modelB, false, 0)).isTrue();
            assertThat(usage.finish(tokenThree, LlmStreamOutcome.SUCCESS, HALF_DOLLAR, 10, null))
                    .isTrue();

            // The published snapshot keeps the per-team buckets distinct: each member key is scoped by its
            // team id, so team A's dollar never lands on team B. The values must differ (not a mixed total).
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var budgets = loader.load().budgets();
            BigDecimal memberA = memberTotal(budgets, teamA, alice.id());
            BigDecimal memberB = memberTotal(budgets, teamB, alice.id());
            assertThat(memberA).isEqualByComparingTo("1");
            assertThat(memberB).isEqualByComparingTo("0.5");
            assertThat(memberA).isNotEqualByComparingTo(memberB);

            // Token filtering: totals() filters on u.caller_id (the credential), so the refused token has no
            // charge at all, the admitted token carries its own settled amount, and the team aggregate sums.
            assertThat(tokenSpend(spend, teamA, "token-one", providerA)).isEqualByComparingTo("1");
            assertThat(tokenSpend(spend, teamA, "token-two", providerA)).isEqualByComparingTo("0");
            assertThat(tokenSpend(spend, teamA, null, providerA)).isEqualByComparingTo("1");
            assertThat(tokenSpend(spend, teamB, "token-one", providerB)).isEqualByComparingTo("0.5");
            assertThat(tokenSpend(spend, teamB, null, providerB)).isEqualByComparingTo("0.5");
        }
    }

    /**
     * A stale price-version writer must not overwrite the current pricing. {@code replacePricing} validates
     * the caller-supplied version against the row it locks, so an outdated edit is rejected; the stored
     * price, its version and a subsequent admission charge all remain those of the current version.
     */
    @Test
    void stalePriceVersionIsRejectedAndLeavesTheCurrentPriceAndChargeIntact() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            var team = identities
                    .createTeam("price-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            stores.require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, provider, "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var usage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = usage.spend();

            // Version 1 then the current version 2 (two dollars per million input).
            var v1 = new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            var current = new LlmSpendStore.Price(USD, BigDecimal.TWO, null, BigDecimal.TWO, BigDecimal.ONE);
            assertThat(spend.replacePricing(provider, "native", 0, v1).version())
                    .isOne();
            assertThat(spend.replacePricing(provider, "native", 1, current).version())
                    .isEqualTo(2);

            // A stale writer still holding version 1 must be refused rather than clobbering version 2.
            var stale =
                    new LlmSpendStore.Price(USD, BigDecimal.valueOf(9), null, BigDecimal.valueOf(9), BigDecimal.ONE);
            assertThatThrownBy(() -> spend.replacePricing(provider, "native", 1, stale))
                    .isInstanceOf(LlmRegistry.Conflict.class);

            // The stored configuration is untouched: still version 2 and the two-dollar rates, never nine.
            var stored = spend.pricing(provider, "native");
            assertThat(stored.version()).isEqualTo(2);
            assertThat(stored.price().input()).isEqualByComparingTo("2");
            assertThat(stored.price().hold()).isEqualByComparingTo("1");

            // A subsequent admitted attempt is charged the current two dollars, proving the stale price was
            // never applied to the ledger.
            var model = memberModel(team, provider, null);
            var key = attempt();
            assertThat(usage.begin(key, "after-stale", model, false, 0)).isTrue();
            assertThat(usage.finish(key, LlmStreamOutcome.SUCCESS, ONE_DOLLAR, 10, null))
                    .isTrue();
            assertThat(tokenSpend(spend, team, "after-stale", provider)).isEqualByComparingTo("2");
        }
    }

    /**
     * The {@link LlmSpendStore.Price} constructor refuses a zero provisional hold when any of the input,
     * output, cached-input or audio rate is positive: a positive rate with no hold would be admitted on a
     * zero reservation and mis-record the charge later. A genuinely free price (all rates and hold zero) is
     * still accepted, and stores/charges exactly zero.
     */
    @Test
    void zeroHoldWithAPositiveRateIsRejectedButAFreePriceIsAccepted() {
        // Each rate dimension independently requires a positive hold.
        assertThatThrownBy(() -> new LlmSpendStore.Price(USD, BigDecimal.ONE, null, ZERO, ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive provisional hold");
        assertThatThrownBy(() -> new LlmSpendStore.Price(USD, ZERO, null, BigDecimal.ONE, ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive provisional hold");
        assertThatThrownBy(() -> new LlmSpendStore.Price(USD, ZERO, BigDecimal.ONE, ZERO, ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive provisional hold");
        assertThatThrownBy(() -> new LlmSpendStore.Price(USD, ZERO, null, ZERO, ZERO, BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive provisional hold");
        // The control proves it is the zero-hold-plus-positive-rate combination that is refused, not zero
        // pricing itself: a completely free price is accepted.
        var free = new LlmSpendStore.Price(USD, ZERO, null, ZERO, ZERO);
        assertThat(free.input()).isEqualByComparingTo("0");
        assertThat(free.output()).isEqualByComparingTo("0");
        assertThat(free.hold()).isEqualByComparingTo("0");
    }

    @Test
    void aFreePriceIsStorableAndChargesNothing() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var team = stores.require(IdentityStore.class)
                    .createTeam("free-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            stores.require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, provider, "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var usage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var spend = usage.spend();
            spend.replacePricing(provider, "native", 0, new LlmSpendStore.Price(USD, ZERO, null, ZERO, ZERO));

            var key = attempt();
            assertThat(usage.begin(key, "free", memberModel(team, provider, null), false, 0))
                    .isTrue();
            assertThat(usage.finish(key, LlmStreamOutcome.SUCCESS, ONE_DOLLAR, 10, null))
                    .isTrue();
            // A free price reserves and settles nothing; no phantom charge is recorded.
            var totals = spend.budget(team).totals();
            assertThat(totals.held()).isEqualByComparingTo("0");
            assertThat(totals.uncertain()).isEqualByComparingTo("0");
            assertThat(totals.estimated()).isEqualByComparingTo("0");
        }
    }

    private static BigDecimal tokenSpend(LlmSpendStore store, String team, String caller, String provider)
            throws Exception {
        BigDecimal sum = ZERO;
        for (var totals : store.totals(team, caller, "model", provider)) sum = sum.add(totals.charged());
        return sum;
    }

    private static BigDecimal memberTotal(JdbcLlmBudgetSnapshot budgets, String team, String member) {
        var total = budgets.members()
                .get(new JdbcLlmBudgetSnapshot.ScopedKey(
                        team, LlmSpendStore.Scope.MEMBER, StableKeyHash.sha256(member)));
        return total == null ? null : total.estimated();
    }

    private static LlmRegistry.Model memberModel(String team, String provider, String member) {
        return new LlmRegistry.Model(
                "model",
                team,
                "chat",
                provider,
                "native",
                true,
                0,
                LlmRegistry.Capability.CHAT,
                null,
                null,
                Map.of(),
                null,
                Map.of(),
                member);
    }

    private static LlmUsageStore.Key attempt() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }
}
