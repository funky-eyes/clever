package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.*;

class LlmAccountingLifecycleTest {
    private static final PlatformRuntimeMetrics METRICS = PlatformRuntimeMetrics.disabled();
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", LlmRegistry.PLATFORM, "chat", "provider", "upstream", true, 1);
    private static final LlmUsageStore.Key FIRST = new LlmUsageStore.Key("first", 1);
    private static final LlmUsageStore.Key SECOND = new LlmUsageStore.Key("second", 1);
    private static final LlmUsageStore.Counts ONE = new LlmUsageStore.Counts(1, 0, null, 1);

    private static HikariConfig config() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        return config;
    }

    private static LlmUsageStore.Admission reserve(LlmAsyncUsageStore store, LlmUsageStore.Key key, long now) {
        return reserve(store, key, now, "caller");
    }

    private static LlmUsageStore.Admission reserve(
            LlmAsyncUsageStore store, LlmUsageStore.Key key, long now, String caller) {
        var limit = new JdbcLlmQuotaSnapshot.Key(MODEL.teamId(), LlmQuotaStore.Scope.CALLER, caller);
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var quotas = new JdbcLlmQuotaSnapshot(Map.of(limit, window), Map.of(), Map.of());
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 10, null, false, null, true)
                .withQuotas(quotas);
        return store.beginRoutedAdmission(key, caller, MODEL, false, now, 10, false, route, null);
    }

    private static LlmRoutingSignal.Attempt pricedRoute(String caller, BigDecimal cap) {
        var limit = new JdbcLlmQuotaSnapshot.Key(MODEL.teamId(), LlmQuotaStore.Scope.CALLER, caller);
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var quotas = new JdbcLlmQuotaSnapshot(Map.of(limit, window), Map.of(), Map.of());
        var usd = LlmSpendStore.Currency.USD;
        var pricing = new LlmSpendStore.Pricing(
                1, new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var budget = new LlmSpendStore.BudgetState(
                new LlmSpendStore.Budget(1, usd, cap),
                0,
                86_400_000,
                new LlmSpendStore.Totals(usd, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
        return new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, 1L, false, pricing)
                .withQuotas(quotas)
                .withBudgets(new JdbcLlmBudgetSnapshot(Map.of(MODEL.teamId(), budget), Map.of(), Map.of()));
    }

    @Test
    void localLimitsTakePriorityOverFullJournalAndCapacityFailureRefundsOnlyTheNewAttempt(@TempDir Path directory)
            throws Exception {
        var health = LlmBillingHealth.fromSystem();
        var settings = Map.of(
                "CLEVER_LLM_USAGE_JOURNAL_DIR",
                        directory.toRealPath().resolve("journal").toString(),
                "CLEVER_LLM_USAGE_JOURNAL_KEY", Base64.getEncoder().encodeToString(new byte[32]),
                "CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "1");
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var journal = LlmUsageJournal.open(settings, "db", ignored -> {}, health, METRICS);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(usage, queue, prices, null, health, journal)) {
                var first = pricedRoute("caller", BigDecimal.ONE);
                var second = pricedRoute("peer", BigDecimal.ONE);
                var raised = pricedRoute("peer", BigDecimal.TWO);
                assertThat(store.beginRoutedAdmission(FIRST, "caller", MODEL, true, 1000, 60000, false, first, null)
                                .admitted())
                        .isTrue();
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                SECOND, "caller", MODEL, true, 1001, 60000, false, first, null))
                        .isInstanceOfSatisfying(
                                LlmQuotaStore.Exceeded.class,
                                e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.RPM));
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                SECOND, "peer", MODEL, true, 1001, 60000, false, second, null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class);
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                SECOND, "peer", MODEL, true, 1001, 60000, false, raised, null))
                        .isInstanceOf(LlmBillingHealth.Unverified.class);
                // The original reservation still owns the only journal slot, RPM and the entire original budget.
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                SECOND, "peer", MODEL, true, 1001, 60000, false, second, null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class);
                assertThat(store.finish(FIRST, SUCCESS, null, 10, null, true)).isTrue();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!journal.reserve()) {
                    if (System.nanoTime() >= deadline) fail("Journal did not release the completed entry");
                    Thread.sleep(5);
                }
                journal.cancel();
                assertThat(store.beginRoutedAdmission(SECOND, "peer", MODEL, true, 1002, 60000, false, second, null)
                                .admitted())
                        .isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "database"})
    void duplicateWithoutRouteCannotCancelTheOwnersRateReservation(String mode) throws Exception {
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = mode.equals("database")
                            ? LlmAsyncUsageStore.database(usage, queue, prices)
                            : new LlmAsyncUsageStore(usage, queue, prices)) {
                assertThat(reserve(store, FIRST, 1000).admitted()).isTrue();
                assertThat(store.beginCount(FIRST, "caller", MODEL, 1000, 10)).isFalse();
                assertThat(store.begin(FIRST, "caller", MODEL, false, 1000, 10)).isFalse();
                assertThatThrownBy(() -> reserve(store, SECOND, 1001)).isInstanceOf(LlmQuotaStore.Exceeded.class);
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
            }
        }
    }

    @Test
    void rejectedRequestCannotEvictALiveStreamWhenLocalTrackingIsFull() throws Exception {
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var events = new java.util.ArrayList<LlmUsageEvent>();
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(usage, queue, prices, events::add)) {
                long now = System.currentTimeMillis();
                assertThat(store.begin(FIRST, "caller", MODEL, true, now - 1000, 1))
                        .isTrue();
                assertThat(reserve(store, SECOND, now).admitted()).isTrue();
                for (int i = 2; i < 8192; i++) {
                    assertThat(store.beginCount(new LlmUsageStore.Key("fill-" + i, 1), "caller", MODEL, now, 600_000))
                            .isTrue();
                }
                assertThatThrownBy(() -> reserve(store, new LlmUsageStore.Key("refused", 1), now))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(events).extracting(LlmUsageEvent::requestId).containsExactly(FIRST.requestId());
            }
        }
    }

    @Test
    void databaseRatesTakePriorityOverFullTrackingAndRejectedAttemptsNeverBorrowAConnection() throws Exception {
        var requestThread = Thread.currentThread();
        try (var db = new HikariDataSource(config()) {
                    int connections;

                    @Override
                    public Connection getConnection() throws SQLException {
                        if (Thread.currentThread() == requestThread) connections++;
                        return super.getConnection();
                    }
                };
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = LlmAsyncUsageStore.database(usage, queue, prices)) {
                assertThat(reserve(store, FIRST, 1000).admitted()).isTrue();
                for (int i = 1; i < 8192; i++) {
                    assertThat(store.beginCount(new LlmUsageStore.Key("fill-" + i, 1), "caller", MODEL, 1000, 60000))
                            .isTrue();
                }
                int before = db.connections;
                assertThatThrownBy(() -> reserve(store, SECOND, 1001))
                        .isInstanceOfSatisfying(
                                LlmQuotaStore.Exceeded.class,
                                e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.RPM));
                assertThat(reserve(store, SECOND, 1001, "peer").admitted()).isFalse();
                assertThat(db.connections).isEqualTo(before);
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(reserve(store, SECOND, 1002, "peer").admitted()).isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
            }
        }
    }

    // Hold only the admission thread at connection acquisition. Other requests still exercise local rates.
    private static final class PausedPool extends HikariDataSource {
        private final CountDownLatch waiting = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile Thread paused;

        PausedPool() {
            super(config());
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (Thread.currentThread() != paused) return super.getConnection();
            waiting.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Admission was never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException(e);
            }
            throw new SQLException("Admission failed");
        }
    }

    @Test
    void unfinishedAdmissionCannotBeSettledAndCanRollBackPastItsLease() throws Exception {
        try (var db = new PausedPool();
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = LlmAsyncUsageStore.database(usage, queue, prices);
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var task = workers.submit(() -> {
                    db.paused = Thread.currentThread();
                    return reserve(store, FIRST, 1000);
                });
                try {
                    assertThat(db.waiting.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> reserve(store, SECOND, 1020)).isInstanceOf(LlmQuotaStore.Exceeded.class);
                    assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isFalse();
                    assertThat(queue.queued()).isZero();
                    assertThat(store.beginCount(FIRST, "caller", MODEL, 1020, 10))
                            .isFalse();
                } finally {
                    db.release.countDown();
                }
                assertThat(task.get(5, TimeUnit.SECONDS).admitted()).isFalse();
                assertThat(reserve(store, SECOND, 1030).admitted()).isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).attempts())
                        .isOne();
            }
        }
    }
}
