package icu.funkye.clever.llm;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader.Snapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmBudgetPublicationTest {
    @Test
    void publishesPeerSpendWithoutInvalidatingTheActivePolicy() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var config = LlmSnapshotCallerTest.config(url);
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var writer = new JdbcStorageBackend(config, cipher);
                var reader = new JdbcStorageBackend(config, cipher)) {
            var stores = writer.stores();
            String team = stores.require(IdentityStore.class)
                    .createTeam("budget", "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            var usage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            var pricing = new LlmSpendStore.Pricing(1, price);
            usage.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(reader.stores());
            // A second publication callback guarantees that the previous CAS has completed.
            var warm = new CountDownLatch(2);
            var billed = new CountDownLatch(2);
            try (var peer = new BoundedSnapshot<>(
                    loader::load,
                    Duration.ofMillis(20),
                    Duration.ofSeconds(30),
                    Snapshot::sameData,
                    Duration.ofHours(1),
                    (previous, next) -> {
                        Snapshot.preparePublication(previous, next);
                        warm.countDown();
                        var totals = next.budgets().teams().get(team).totals();
                        if (totals.estimated().signum() > 0) billed.countDown();
                    })) {
                peer.start();
                assertThat(warm.await(5, TimeUnit.SECONDS)).isTrue();
                var initial = peer.get();
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                usage.recordDeferred(
                        key, "caller", model, false, System.currentTimeMillis(), 1000, false, null, null, pricing);
                usage.finish(
                        key,
                        LlmStreamOutcome.SUCCESS,
                        new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000),
                        10,
                        null);
                assertThat(billed.await(5, TimeUnit.SECONDS)).isTrue();
                var refreshed = peer.get();
                assertThat(refreshed.samePolicyGeneration(initial)).isTrue();
                assertThat(refreshed.budgets().teams().get(team).totals().charged())
                        .isEqualByComparingTo("1");
                var admission = new LlmLocalBudgetAdmission();
                assertThatThrownBy(() -> admission.begin(
                                refreshed.budgets(),
                                new LlmUsageStore.Key("peer", 1),
                                "caller",
                                model,
                                pricing,
                                LlmRoutingSignal.Kind.CHAT,
                                System.currentTimeMillis(),
                                1000))
                        .isInstanceOf(LlmSpendStore.Exceeded.class);
                usage.spend().replaceBudget(team, new LlmSpendStore.Budget(1, usd, BigDecimal.TEN));
                var edited = loader.load();
                Snapshot.preparePublication(refreshed, edited);
                assertThat(edited.samePolicyGeneration(refreshed)).isFalse();
            }
        }
    }
}
