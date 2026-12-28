package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A shared budget blocked by another connection must not drain the pool. */
final class PostgresLlmBudgetGuardScenario {
    private static final LlmUsageStore.Counts COUNTS = new LlmUsageStore.Counts(3, 2, null, 5);

    static void verify(DataSource db) throws Exception {
        coldStartAndPolicyChange(db);
        var hot = model(db);
        var independent = model(db);
        var borrowed = new CountDownLatch(2);
        var cancelledBorrows = new AtomicInteger();
        var usage = new JdbcLlmUsageStore(observe(db, borrowed, cancelledBorrows));
        var first = key();
        var second = key();
        var third = key();
        var cancelled = key();
        var other = key();
        // Learn the active shared balance through normal admissions on the same store.
        admit(usage, hot, first);
        admit(usage, hot, second);
        try (var pool = Executors.newFixedThreadPool(2);
                var blocker = db.getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock =
                    blocker.prepareStatement("SELECT team_id FROM clever_llm_team_budget WHERE team_id=? FOR UPDATE")) {
                lock.setString(1, hot.teamId());
                try (var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            var settlement = pool.submit(() -> usage.finish(first, SUCCESS, COUNTS, 1, null));
            var admission = pool.submit(() -> usage.begin(third, "caller", hot, false, 0));
            try {
                assertThat(borrowed.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(settlement.isDone()).isFalse();
                assertThat(admission.isDone()).isFalse();
                interrupted(() -> usage.begin(cancelled, "caller", hot, false, 0));
                interrupted(() -> usage.finish(second, SUCCESS, COUNTS, 1, null));
                assertThat(cancelledBorrows.get())
                        .as("cancelled calls must not borrow")
                        .isZero();
                admit(usage, independent, other);
                assertThat(usage.finish(other, SUCCESS, COUNTS, 1, null)).isTrue();
            } finally {
                blocker.rollback();
            }
            assertThat(admission.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(settlement.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(usage.finish(cancelled, SUCCESS, COUNTS, 1, null)).isFalse();
        assertThat(usage.finish(second, SUCCESS, COUNTS, 1, null)).isTrue();
        assertThat(usage.finish(third, SUCCESS, COUNTS, 1, null)).isTrue();
        assertThat(usage.finish(first, SUCCESS, COUNTS, 1, null)).isFalse();
        var totals = usage.spend().budget(hot.teamId()).totals();
        assertThat(totals.held()).isZero();
        assertThat(totals.uncertain()).isZero();
        assertThat(totals.estimated()).isEqualByComparingTo("0.000015");
        assertThat(usage.spend().budget(independent.teamId()).totals().estimated())
                .isEqualByComparingTo("0.000005");
    }

    private static void coldStartAndPolicyChange(DataSource db) throws Exception {
        var model = model(db);
        var peer = new JdbcLlmUsageStore(db).spend();
        var original = peer.budget(model.teamId()).budget();
        var capped = peer.replaceBudget(
                        model.teamId(),
                        new LlmSpendStore.Budget(
                                original.version(), USD, new BigDecimal("5"), original.period(), original.timezone()))
                .budget();
        var cold = new JdbcLlmUsageStore(db);
        var start = new CyclicBarrier(6);
        var keys = new ArrayList<LlmUsageStore.Key>();
        var refused = new ArrayList<LlmUsageStore.Key>();
        try (var pool = Executors.newFixedThreadPool(6)) {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 6; i++) {
                var key = key();
                keys.add(key);
                results.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    try {
                        admit(cold, model, key);
                        return true;
                    } catch (LlmSpendStore.Exceeded exceeded) {
                        return false;
                    }
                }));
            }
            for (int i = 0; i < results.size(); i++)
                if (!results.get(i).get(8, TimeUnit.SECONDS)) refused.add(keys.get(i));
        }
        assertThat(refused).hasSize(1);
        assertThat(peer.budget(model.teamId()).totals().held()).isEqualByComparingTo("5");
        peer.replaceBudget(
                model.teamId(),
                new LlmSpendStore.Budget(capped.version(), USD, null, capped.period(), capped.timezone()));
        admit(cold, model, refused.getFirst());
        for (var key : keys)
            assertThat(cold.finish(key, SUCCESS, COUNTS, 1, null)).isTrue();
        var totals = peer.budget(model.teamId()).totals();
        assertThat(totals.held()).isZero();
        assertThat(totals.uncertain()).isZero();
        assertThat(totals.estimated()).isEqualByComparingTo("0.000030");
    }

    private static void interrupted(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(action)
                    .isInstanceOf(SQLTransientException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static DataSource observe(DataSource db, CountDownLatch borrowed, AtomicInteger cancelledBorrows) {
        Thread owner = Thread.currentThread();
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    boolean borrow = method.getName().equals("getConnection");
                    if (borrow && Thread.currentThread().isInterrupted()) {
                        cancelledBorrows.incrementAndGet();
                        throw new SQLException("cancelled before acquiring a connection");
                    }
                    try {
                        var value = method.invoke(db, args);
                        if (borrow && Thread.currentThread() != owner) borrowed.countDown();
                        return value;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static void admit(JdbcLlmUsageStore usage, LlmRegistry.Model model, LlmUsageStore.Key key)
            throws SQLException {
        assertThat(usage.begin(key, "caller", model, false, 0)).isTrue();
    }

    private static LlmUsageStore.Key key() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }

    private static LlmRegistry.Model model(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("hot-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "p-" + provider, "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "test", provider, "wire", true, 0);
        registry.createModel(model);
        var spend = new JdbcLlmUsageStore(db).spend();
        spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            String zone =
                    LlmSpendStore.Period.DAY.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
            spend.replaceBudget(team, new LlmSpendStore.Budget(0, USD, BigDecimal.TEN, LlmSpendStore.Period.DAY, zone));
        }
        return model;
    }
}
