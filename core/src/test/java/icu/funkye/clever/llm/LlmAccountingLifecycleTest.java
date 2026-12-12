package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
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
        var limit = new JdbcLlmQuotaSnapshot.Key(MODEL.teamId(), LlmQuotaStore.Scope.CALLER, "caller");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var quotas = new JdbcLlmQuotaSnapshot(Map.of(limit, window), Map.of(), Map.of());
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 10, null, false, null, true)
                .withQuotas(quotas);
        return store.beginRoutedAdmission(key, "caller", MODEL, false, now, 10, false, route, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "database"})
    void duplicateWithoutRouteCannotCancelTheOwnersRateReservation(String mode) throws Exception {
        try (var db = new HikariDataSource(config());
                var queue = new LlmUsageWriteQueue(METRICS)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            try (var prices = new LlmPriceSnapshot(usage);
                    var store = LlmAsyncUsageStore.configured(
                            usage, queue, prices, Map.of("CLEVER_LLM_ACCOUNTING_MODE", mode), "db", METRICS)) {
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
                    var store = LlmAsyncUsageStore.configured(
                            usage, queue, prices, Map.of("CLEVER_LLM_ACCOUNTING_MODE", "database"), "db", METRICS);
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
                assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(LlmBillingHealth.Unverified.class);
                assertThat(reserve(store, SECOND, 1030).admitted()).isTrue();
                assertThat(store.finish(SECOND, SUCCESS, ONE, 10, null)).isTrue();
                assertThat(usage.isSettled(FIRST)).isFalse();
            }
        }
    }
}
