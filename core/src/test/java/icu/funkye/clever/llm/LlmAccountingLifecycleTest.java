package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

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
        // Budget and journal failures must refund all three local dimensions along with the direct RPM slot.
        var combined = new LlmQuotaPolicy(
                "combined",
                0,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"peer","match":{"caller_id":"peer"},"limits":{"rpd":1,"tpd":1,"concurrency":1}}
                """));
        var quotas =
                new JdbcLlmQuotaSnapshot(Map.of(limit, window), Map.of(MODEL.teamId(), List.of(combined)), Map.of());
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

    @ParameterizedTest
    @CsvSource({"memory,60000", "database,60000", "memory,86400000", "database,86400000", "memory,1000", "database,1000"
    })
    void delayedSampleUsesTheWindowAtAdmission(String mode, long boundary) throws Exception {
        var clock = new AtomicLong(boundary - 1);
        var sampled = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<LlmUsageEvent>();
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                .withQuotas(rolloverSnapshot(boundary));
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var prices = new LlmPriceSnapshot(usage);
            LlmAccountingStrategy accounting = mode.equals("database")
                    ? new LlmDatabaseAccounting(usage, METRICS, queue)
                    : new LlmLocalAccounting(usage, queue, prices, events::add, LlmBillingHealth.fromSystem());
            try (prices;
                    var store = new LlmAsyncUsageStore(usage, queue, accounting, null, events::add, 8, () -> {
                        assertThat(accounting.quotas.heldByCurrentThread()).isTrue();
                        return clock.get();
                    })) {
                var delayed = workers.submit(() -> {
                    long start = clock.get();
                    sampled.countDown();
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("Admission stalled");
                    return store.beginRoutedAdmission(FIRST, "caller", MODEL, false, start, 60000, false, route, null);
                });
                try {
                    assertThat(sampled.await(5, TimeUnit.SECONDS)).isTrue();
                    clock.set(boundary);
                    assertThat(store.beginRoutedAdmission(
                                            SECOND, "caller", MODEL, false, boundary, 60000, false, route, null)
                                    .admitted())
                            .isTrue();
                } finally {
                    resume.countDown();
                }
                assertThat(delayed.get(5, TimeUnit.SECONDS).admitted()).isTrue();
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
                var third = new LlmUsageStore.Key("third", 1);
                // A real clock rollback still fails closed. Retrying the same key cannot reclaim either charge.
                clock.set(boundary - 1);
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                third, "caller", MODEL, false, boundary, 60000, false, route, null))
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                clock.set(boundary);
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                third, "caller", MODEL, false, boundary, 60000, false, route, null))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);
                if (mode.equals("memory")) {
                    assertThat(events).hasSize(2).allSatisfy(event -> assertThat(
                                    ((LlmUsageEvent.AttemptCompleted) event).startedMillis())
                            .isEqualTo(boundary));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"memory", "database"})
    void futureCounterOnFirstUse(String mode) throws Exception {
        var clock = new AtomicLong(999);
        var events = new ConcurrentLinkedQueue<LlmUsageEvent>();
        var baseline =
                Map.of(new JdbcLlmQuotaSnapshot.CounterKey("rule", "caller"), new JdbcLlmQuotaSnapshot.Counter(1, 2));
        var policies = rolloverSnapshot(1000).policies();
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), policies, baseline);
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                .withQuotas(snapshot);
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var prices = new LlmPriceSnapshot(usage);
            LlmAccountingStrategy accounting = mode.equals("database")
                    ? new LlmDatabaseAccounting(usage, METRICS, queue)
                    : new LlmLocalAccounting(usage, queue, prices, events::add, LlmBillingHealth.fromSystem());
            try (prices;
                    var store = new LlmAsyncUsageStore(usage, queue, accounting, null, events::add, 8, clock::get)) {
                // The local clock is still behind the persisted counter.
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                FIRST, "caller", MODEL, false, 999, 60000, false, route, null))
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                clock.set(1000);
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                FIRST, "caller", MODEL, false, 1000, 60000, false, route, null))
                        .isInstanceOf(LlmQuotaStore.Exceeded.class);
                assertThat(events).isEmpty();
                assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).attempts())
                        .isZero();
                clock.set(2000);
                assertThat(store.beginRoutedAdmission(FIRST, "caller", MODEL, false, 2000, 60000, false, route, null)
                                .admitted())
                        .isTrue();
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"memory,60000", "database,60000", "memory,86400000", "database,86400000"})
    void partialStreamChargesTheCompletionWindowWithoutMovingTheLedgerAttempt(String mode, long boundary)
            throws Exception {
        var clock = new AtomicLong(boundary - 1);
        var events = new ConcurrentLinkedQueue<LlmUsageEvent>();
        var policy = new LlmQuotaPolicy(
                "finish",
                1,
                LlmQuotaPolicy.fromJson(
                        """
            {"name":"finish","limits":{"tpm":1,"tpd":1,"token_accounting":"completion","concurrency":1}}
            """));
        var quotas = new JdbcLlmQuotaSnapshot(Map.of(), Map.of(MODEL.teamId(), List.of(policy)), Map.of());
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                .withQuotas(quotas);
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var prices = new LlmPriceSnapshot(usage);
            boolean database = mode.equals("database");
            LlmAccountingStrategy accounting = database
                    ? new LlmDatabaseAccounting(usage, METRICS, queue)
                    : new LlmLocalAccounting(usage, queue, prices, events::add, LlmBillingHealth.fromSystem());
            try (prices;
                    var store = new LlmAsyncUsageStore(usage, queue, accounting, null, events::add, 8, () -> {
                        assertThat(accounting.quotas.heldByCurrentThread()).isTrue();
                        return clock.get();
                    })) {
                assertThat(store.beginRoutedAdmission(FIRST, "caller", MODEL, true, 0, 60000, false, route, null)
                                .admitted())
                        .isTrue();
                // The JDBC route timestamp comes from the database clock. Read it before moving the local quota clock.
                long admitted = boundary - 1;
                if (database) {
                    var pending = usage.diagnostics(MODEL.teamId(), FIRST.requestId());
                    assertThat(pending).hasSize(1);
                    assertThat(pending.getFirst().outcome()).isEqualTo("pending");
                    admitted = pending.getFirst().startedMillis();
                    assertThat(admitted).isPositive();
                }
                clock.set(boundary);
                assertThat(store.finish(FIRST, PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED, ONE, 10, 1L))
                        .isTrue();
                assertThatThrownBy(() -> store.beginRoutedAdmission(
                                SECOND, "caller", MODEL, true, boundary, 60000, false, route, null))
                        .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, denied -> assertThat(denied.retryAfter())
                                .isEqualTo((86_400_000 - boundary % 86_400_000) / 1000));
                if (database) {
                    var rows = usage.diagnostics(MODEL.teamId(), FIRST.requestId());
                    assertThat(rows).hasSize(1);
                    var row = rows.getFirst();
                    assertThat(row.startedMillis()).isEqualTo(admitted);
                    assertThat(row.usageState()).isEqualTo("incomplete");
                    assertThat(row.totalTokens()).isOne();
                    assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).attempts())
                            .isOne();
                } else {
                    assertThat(events).hasSize(1);
                    var event = (LlmUsageEvent.AttemptCompleted) events.element();
                    assertThat(event.startedMillis()).isEqualTo(boundary - 1);
                    assertThat(event.outcome()).isEqualTo(PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED);
                    assertThat(event.counts()).isEqualTo(ONE);
                    assertThat(event.rates()).isEmpty();
                }
            }
        }
    }

    private static JdbcLlmQuotaSnapshot rolloverSnapshot(long boundary) {
        if (boundary == 1000) {
            var policy = new LlmQuotaPolicy(
                    "rule",
                    1,
                    LlmQuotaPolicy.fromJson(
                            """
                    {"name":"rule","group_by":"caller","window":"second","max_requests":2}
                    """));
            return new JdbcLlmQuotaSnapshot(Map.of(), Map.of(MODEL.teamId(), List.of(policy)), Map.of());
        }
        var key = new JdbcLlmQuotaSnapshot.Key(MODEL.teamId(), LlmQuotaStore.Scope.CALLER, "caller");
        var limits = new LlmQuotaStore.Limits(2L, null, 2L, 2L);
        var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        return new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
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
            var prices = new LlmPriceSnapshot(usage);
            var local = new LlmLocalAccounting(usage, queue, prices, null, health);
            try (prices;
                    var store = new LlmAsyncUsageStore(
                            usage, queue, local, journal, local.publisher(), 8192, () -> 1000L)) {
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
    @ValueSource(strings = {"memory", "database"})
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
    void delayedAdmissionKeepsItsFullLeaseWhenTrackingIsSaturated() throws Exception {
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var events = new ConcurrentLinkedQueue<LlmUsageEvent>();
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(
                            usage,
                            queue,
                            new LlmLocalAccounting(usage, queue, prices, events::add, LlmBillingHealth.fromSystem()),
                            null,
                            events::add,
                            2)) {
                var target = new LlmRegistry.Route(
                        MODEL.teamId(),
                        "chat",
                        MODEL.id(),
                        1,
                        MODEL.providerId(),
                        1,
                        "https://example.invalid/v1",
                        0,
                        "openai",
                        LlmRegistry.RoutingStrategy.LEAST_BUSY,
                        1,
                        LlmRetryPolicy.DEFAULT,
                        null,
                        MODEL.providerModel(),
                        LlmRegistry.Capability.CHAT,
                        0);
                var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                        .withQuotas(rolloverSnapshot(60000));
                long old = System.currentTimeMillis() - 120000;
                // Only the non-routed attempt has actually exhausted its lease.
                assertThat(store.beginCount(SECOND, "caller", MODEL, old, 60000))
                        .isTrue();
                assertThat(store.beginRoutedAdmission(FIRST, "caller", MODEL, false, old, 60000, false, route, null)
                                .admitted())
                        .isTrue();
                var third = new LlmUsageStore.Key("third", 1);
                assertThat(store.beginCount(third, "caller", MODEL, System.currentTimeMillis(), 60000))
                        .isTrue();
                assertThat(store.routingSignals(List.of(target), LlmRoutingSignal.Kind.CHAT, false, ignored -> null)
                                .get(MODEL.providerId())
                                .inFlight())
                        .isOne();
                assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(events).extracting(LlmUsageEvent::requestId).containsExactly(FIRST.requestId());
                assertThat(store.finish(third, SUCCESS, null, 10, null)).isTrue();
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
            long now = System.currentTimeMillis();
            // Pin the quota clock to the reservation time so a real minute boundary cannot change the outcome.
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(
                            usage,
                            queue,
                            new LlmLocalAccounting(usage, queue, prices, events::add, LlmBillingHealth.fromSystem()),
                            null,
                            events::add,
                            8192,
                            () -> now)) {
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
            // Keep all reservations in one quota window while the tracking slots fill.
            try (var store = new LlmAsyncUsageStore(
                    usage,
                    queue,
                    new LlmDatabaseAccounting(usage, METRICS, queue),
                    null,
                    queue.publisher(new LlmJdbcUsageEventConsumer(usage)),
                    8192,
                    () -> 1000L)) {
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

    private static final class PausedPool extends HikariDataSource {
        private CountDownLatch waiting = new CountDownLatch(1);
        private CountDownLatch release = new CountDownLatch(1);
        private volatile Thread paused;
        private boolean fail;

        PausedPool() {
            super(config());
        }

        private void pause() {
            waiting.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Accounting was never released");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (Thread.currentThread() == paused) {
                pause();
                if (fail) throw new SQLException("Simulated database failure");
            }
            return super.getConnection();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "database", "database-failure"})
    void settlementRetainsTheKeyButReleasesExactlyOneTrackingSlot(String mode) throws Exception {
        boolean database = !mode.equals("memory");
        try (var db = new PausedPool();
                var queue = new LlmUsageWriteQueue(METRICS)) {
            db.fail = mode.equals("database-failure");
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var published = new ConcurrentLinkedQueue<String>();
            LlmUsageEventPublisher publisher = event -> {
                if (event.requestId().equals(FIRST.requestId())) db.pause();
                return published.add(event.requestId());
            };
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = database
                            ? LlmAsyncUsageStore.database(usage, queue, prices)
                            : new LlmAsyncUsageStore(usage, queue, prices, publisher);
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                long now = System.currentTimeMillis();
                assertThat(store.begin(FIRST, "caller", MODEL, false, now)).isTrue();
                for (int i = 1; i < 8192; i++) {
                    assertThat(store.beginCount(new LlmUsageStore.Key("fill-" + i, 1), "caller", MODEL, now, 600_000))
                            .isTrue();
                }
                var finishing = workers.submit(() -> {
                    if (database) db.paused = Thread.currentThread();
                    return store.finish(FIRST, SUCCESS, ONE, 10, null);
                });
                try {
                    assertThat(db.waiting.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(store.finish(FIRST, SUCCESS, ONE, 10, null)).isFalse();
                    assertThat(store.begin(FIRST, "caller", MODEL, false, now)).isFalse();
                    assertThat(store.begin(SECOND, "caller", MODEL, false, now)).isTrue();
                } finally {
                    db.release.countDown();
                }
                assertThat(finishing.get(5, TimeUnit.SECONDS)).isEqualTo(!db.fail);

                // Returning from settlement must not release the same slot a second time.
                var overflow = new LlmUsageStore.Key("overflow", 1);
                assertThat(store.beginCount(overflow, "caller", MODEL, now, 600_000))
                        .isEqualTo(!database);
                if (!database)
                    assertThat(store.finish(overflow, SUCCESS, null, 10, null)).isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
                if (database) {
                    // The failed settlement can be retried on a queue worker, outside the paused connection.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (queue.queued() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
                    assertThat(queue.queued()).isZero();
                    assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).succeeded())
                            .isEqualTo(2);
                } else {
                    assertThat(published).containsExactly(FIRST.requestId(), SECOND.requestId());
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"memory,false", "memory,true", "database,false", "database,true"})
    void saturatedSettlementKeepsTheOriginalSlotAndReleasesItAfterwards(String mode, boolean fail) throws Exception {
        boolean database = mode.equals("database");
        try (var db = new PausedPool();
                var queue = new LlmUsageWriteQueue(METRICS)) {
            db.fail = fail;
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var published = new ConcurrentLinkedQueue<String>();
            LlmUsageEventPublisher publisher = event -> {
                published.add(event.requestId());
                if (Thread.currentThread() == db.paused) {
                    db.pause();
                    if (fail) throw new IllegalStateException("Simulated publisher failure");
                }
                return true;
            };
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = new LlmAsyncUsageStore(
                            usage,
                            queue,
                            database
                                    ? new LlmDatabaseAccounting(usage, METRICS, queue)
                                    : new LlmLocalAccounting(
                                            usage, queue, prices, publisher, LlmBillingHealth.fromSystem()),
                            null,
                            publisher,
                            1);
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                long now = System.currentTimeMillis();
                // Repeating the saturation cycle catches leaked or duplicated permits in either pool.
                for (int round = 1; round <= 2; round++) {
                    var first = new LlmUsageStore.Key("first-" + round, 1);
                    var second = new LlmUsageStore.Key("second-" + round, 1);
                    var overflow = new LlmUsageStore.Key("overflow-" + round, 1);
                    db.release = new CountDownLatch(1);
                    published.clear();
                    var writes = new java.util.ArrayList<Future<Boolean>>();
                    try {
                        for (var key : java.util.List.of(first, second)) {
                            assertThat(store.begin(key, "caller", MODEL, false, now))
                                    .isTrue();
                            db.waiting = new CountDownLatch(1);
                            writes.add(workers.submit(() -> {
                                db.paused = Thread.currentThread();
                                return store.finish(key, SUCCESS, ONE, 10, null);
                            }));
                            assertThat(db.waiting.await(5, TimeUnit.SECONDS)).isTrue();
                            assertThat(store.finish(key, SUCCESS, ONE, 10, null))
                                    .isFalse();
                            assertThat(store.beginCount(key, "caller", MODEL, now, 60000))
                                    .isFalse();
                        }
                        // Both writes are blocked. One owns the settlement slot, the other its original slot.
                        assertThat(store.beginCount(overflow, "caller", MODEL, now, 60000))
                                .isEqualTo(!database);
                        if (!database) {
                            assertThat(store.finish(overflow, SUCCESS, null, 10, null))
                                    .isTrue();
                            assertThat(published).containsExactly(first.requestId(), second.requestId());
                        }
                    } finally {
                        db.release.countDown();
                    }
                    for (var write : writes)
                        assertThat(write.get(5, TimeUnit.SECONDS)).isEqualTo(!database || !fail);
                }
                if (database) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (queue.queued() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
                    assertThat(queue.queued()).isZero();
                    assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).succeeded())
                            .isEqualTo(4);
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "invalid,600,Expected sticky or closed budget fail mode",
        "closed,0,Budget delivery grace period must be 1 to 86400 seconds",
        "closed,600,READY"
    })
    void databaseStartupValidatesBudgetSettings(String mode, String grace, String expected, @TempDir Path directory)
            throws Exception {
        // RuntimeSettings reads the environment once per process.
        var output = directory.resolve("startup.log");
        var command = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        Startup.class.getName())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        var environment = command.environment();
        environment.keySet().removeIf(key -> key.startsWith("CLEVER_"));
        environment.put(
                "CLEVER_CONFIG_FILE",
                Files.createFile(directory.resolve("empty.properties")).toString());
        environment.put("CLEVER_LLM_ACCOUNTING_MODE", "database");
        environment.put("CLEVER_LLM_BUDGET_FAIL_MODE", mode);
        environment.put("CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS", grace);
        var child = command.start();
        try {
            assertThat(child.waitFor(20, TimeUnit.SECONDS)).isTrue();
            var log = Files.readString(output);
            assertThat(child.exitValue()).as(log).isZero();
            assertThat(log).contains("FACTORY " + expected);
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    public static final class Startup {
        public static void main(String[] args) throws Exception {
            try (var db = new HikariDataSource(config());
                    var queue = new LlmUsageWriteQueue(METRICS)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var usage = new JdbcLlmUsageStore(db);
                var config = CleverConfig.fromSystem();
                try (var prices = new LlmPriceSnapshot(usage);
                        var store = LlmAsyncUsageStore.fromSystem(usage, queue, prices, config, METRICS)) {
                    assertThat(store.begin(FIRST, "caller", MODEL, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(usage.aggregate(MODEL.teamId(), null, MODEL.id()).pending())
                            .isOne();
                    System.out.println("FACTORY READY");
                } catch (IllegalArgumentException invalid) {
                    System.out.println("FACTORY " + invalid.getMessage());
                }
            }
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
                db.fail = true;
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
