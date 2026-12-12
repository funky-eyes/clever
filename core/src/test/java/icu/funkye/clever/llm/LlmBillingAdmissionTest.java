package icu.funkye.clever.llm;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;

class LlmBillingAdmissionTest {
    @Test
    void fullQueueStaysLocalAndARealDeliveryReleasesTheWatchdog() throws Exception {
        var clock = new AtomicLong(20);
        var health = new LlmBillingHealth(1000, clock::get);
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var store =
                new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), SecretCipher.fromBase64(Optional.empty()))) {
            var services = store.stores();
            String team = services.require(IdentityStore.class)
                    .createTeam("budget", "", null, List.of())
                    .id();
            var durable = (JdbcLlmUsageStore) services.require(LlmUsageStore.class);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            var price = new LlmSpendStore.Pricing(
                    1,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, 1L, null, price);
            var plain = route.withBudgets(new JdbcLlmBudgetSnapshot(Map.of(), Map.of(), Map.of()));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(services);
            durable.spend()
                    .replaceBudget(team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.ONE));
            var capped = route.withBudgets(loader.load().budgets());
            durable.spend()
                    .replaceBudget(team, new LlmSpendStore.Budget(1, LlmSpendStore.Currency.USD, BigDecimal.TEN));
            var raised = route.withBudgets(loader.load().budgets());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 1, Duration.ofSeconds(3));
                    var async = new LlmAsyncUsageStore(durable, queue, prices, null, health, null)) {
                var unblock = new CountDownLatch(1);
                try {
                    assertThat(queue.submit(() -> {
                                try {
                                    unblock.await(10, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }))
                            .isTrue();
                    complete(async, model, capped);
                    clock.addAndGet(999);
                    health.requireVerified();
                    clock.incrementAndGet();
                    assertThatThrownBy(health::requireVerified).isInstanceOf(LlmBillingHealth.Unverified.class);
                    assertThatThrownBy(() -> complete(async, model, capped)).isInstanceOf(LlmSpendStore.Exceeded.class);
                    assertThatThrownBy(() -> complete(async, model, raised))
                            .isInstanceOf(LlmBillingHealth.Unverified.class);
                } finally {
                    unblock.countDown();
                }
                drain(queue);
                var unpriced = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, null, null);
                complete(async, model, unpriced);
                drain(queue);
                assertThatThrownBy(health::requireVerified).isInstanceOf(LlmBillingHealth.Unverified.class);
                var passthrough =
                        new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.PASSTHROUGH, 1, 60000, 1L, null, price);
                complete(async, model, passthrough);
                drain(queue);
                assertThatThrownBy(health::requireVerified).isInstanceOf(LlmBillingHealth.Unverified.class);
                complete(async, model, plain);
                drain(queue);
                health.requireVerified();
                complete(async, model, raised);
                drain(queue);
                assertThat(durable.aggregate(team, "caller", model.id()).attempts())
                        .isEqualTo(4);
            }
        }
    }

    @Test
    void aCompletedAttemptWaitingInTheQueueIsAdditionalToPeerSpend() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var config = LlmSnapshotCallerTest.config(url);
        var release = new CountDownLatch(1);
        try (var backend = new JdbcStorageBackend(config, SecretCipher.fromBase64(Optional.empty()))) {
            var stores = backend.stores();
            String team = stores.require(IdentityStore.class)
                    .createTeam("budget", "", null, List.of())
                    .id();
            var durable = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Pricing(
                    1, new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, 1L, null, price);
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.TWO));
            var initial = route.withBudgets(loader.load().budgets());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled(), 16, Duration.ofSeconds(3));
                    var async = LlmAsyncUsageStore.fromSystem(
                            durable, queue, prices, config, PlatformRuntimeMetrics.disabled())) {
                var busy = new CountDownLatch(4);
                try {
                    for (int i = 0; i < 4; i++) {
                        assertThat(queue.submitLocal(i, () -> {
                                    busy.countDown();
                                    try {
                                        release.await(10, TimeUnit.SECONDS);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }))
                                .isTrue();
                    }
                    assertThat(busy.await(5, TimeUnit.SECONDS)).isTrue();
                    complete(async, model, initial);
                    var peer = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    durable.recordDeferred(
                            peer, "peer", model, false, System.currentTimeMillis(), 60000, false, null, null, price);
                    durable.finish(
                            peer,
                            LlmStreamOutcome.SUCCESS,
                            new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000),
                            1,
                            null);
                    var refreshed = route.withBudgets(loader.load().budgets());
                    assertThat(refreshed.budgets().teams().get(team).totals().charged())
                            .isEqualByComparingTo("1");
                    assertThatThrownBy(() -> complete(async, model, refreshed))
                            .isInstanceOf(LlmSpendStore.Exceeded.class);
                } finally {
                    release.countDown();
                }
                drain(queue);
                durable.spend().replaceBudget(team, new LlmSpendStore.Budget(1, usd, BigDecimal.valueOf(3)));
                var settled = route.withBudgets(loader.load().budgets());
                assertThat(settled.budgets().teams().get(team).totals().charged())
                        .isEqualByComparingTo("2");
                complete(async, model, settled);
                drain(queue);
                assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(3);
            }
        }
    }

    private static void complete(LlmAsyncUsageStore store, LlmRegistry.Model model, LlmRoutingSignal.Attempt route) {
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(store.beginRoutedAdmission(
                                key, "caller", model, false, System.currentTimeMillis(), 60000, false, route, null)
                        .admitted())
                .isTrue();
        assertThat(store.finish(
                        key,
                        LlmStreamOutcome.SUCCESS,
                        new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000),
                        25,
                        null))
                .isTrue();
    }

    private static void drain(LlmUsageWriteQueue queue) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.queued() > 0 && System.nanoTime() < end) Thread.sleep(5);
        assertThat(queue.queued()).isZero();
    }
}
