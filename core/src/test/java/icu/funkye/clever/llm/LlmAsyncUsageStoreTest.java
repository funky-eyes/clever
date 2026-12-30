package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmAsyncUsageStoreTest {
    @Test
    void startupSelectsTheConfiguredAdmissionBoundary() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var metrics = PlatformRuntimeMetrics.disabled();
            var team = new JdbcIdentityStore(db)
                    .createTeam("startup", "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 1);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var store = LlmAsyncUsageStore.fromSystem(
                            durable, queue, prices, LlmSnapshotCallerTest.config(config.getJdbcUrl()), metrics)) {
                assertThat(store.beginCount(key, "caller", model, System.currentTimeMillis(), 60000))
                        .isTrue();
                boolean synchronous = "database".equals(RuntimeSettings.getenv("CLEVER_LLM_ACCOUNTING_MODE"));
                assertThat(store.usesSnapshotDelegation()).isEqualTo(!synchronous);
                assertThat(durable.aggregate(team, null, null).pending()).isEqualTo(synchronous ? 1 : 0);
                assertThat(store.finish(key, SUCCESS, null, 100, null)).isTrue();
            }
            assertThat(durable.aggregate(team, null, null).succeeded()).isOne();
        }
    }

    @Test
    void storeSettingsRejectRemovedLocalBeforeOpeningTheJournal() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var metrics = PlatformRuntimeMetrics.disabled();
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics)) {
                var gateway = LlmSnapshotCallerTest.config(config.getJdbcUrl());
                assertThatThrownBy(() -> {
                            try (var ignored = LlmAsyncUsageStore.fromSettings(
                                    durable,
                                    queue,
                                    prices,
                                    gateway,
                                    metrics,
                                    Map.of("CLEVER_LLM_ACCOUNTING_MODE", "local"))) {}
                        })
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("memory")
                        .hasMessageContaining("database");
            }
        }
    }

    @Test
    void databaseOutageRefusesDispatchAndRetriesOnlySettlementAfterRecovery() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var observer = new HikariDataSource(config);
                var writer = new HikariDataSource(config) {
                    volatile boolean offline;
                    volatile boolean loseAcknowledgement;

                    @Override
                    public Connection getConnection() throws SQLException {
                        if (offline) throw new SQLTransientConnectionException("database unavailable");
                        var connection = super.getConnection();
                        if (!loseAcknowledgement) return connection;
                        return (Connection) Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (proxy, method, args) -> {
                                    try {
                                        var result = method.invoke(connection, args);
                                        if (method.getName().equals("close")) {
                                            loseAcknowledgement = false;
                                            throw new SQLTransientConnectionException("lost acknowledgement");
                                        }
                                        return result;
                                    } catch (InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
                    }
                }) {
            new JdbcSchemaMigrator(observer, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(observer)
                    .createTeam("database-outage", "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 1);
            var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null);
            var metrics = PlatformRuntimeMetrics.disabled();
            var reader = new JdbcLlmUsageStore(observer);
            var durable = new JdbcLlmUsageStore(writer);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var counts = new LlmUsageStore.Counts(3, 2, null, 5);
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(
                            metrics, 8, Duration.ofSeconds(5), new LlmUsageWriteQueue.RetrySettings(100, 50));
                    var store = LlmAsyncUsageStore.database(durable, queue, prices)) {
                writer.offline = true;
                assertThatThrownBy(() -> LlmUsageAttempt.withRoute(
                                route,
                                TelemetryTracer.disabled(),
                                "openai",
                                () -> LlmUsageAttempt.begin(store, key, "caller", model, true, 60000, metrics)))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                            assertThat(failure.status).isEqualTo(503);
                            assertThat(failure.code).isEqualTo("usage_unavailable");
                        });
                assertThat(reader.aggregate(team, null, null).attempts()).isZero();
                assertThat(queue.queued()).isZero();

                writer.offline = false;
                assertThat(store.beginRoutedAdmission(
                                        key,
                                        "caller",
                                        model,
                                        true,
                                        System.currentTimeMillis(),
                                        60000,
                                        false,
                                        route,
                                        null)
                                .admitted())
                        .isTrue();
                assertThat(reader.aggregate(team, null, null).pending()).isOne();
                assertThat(store.begin(key, "caller", model, true, System.currentTimeMillis()))
                        .isFalse();
                writer.offline = true;
                try {
                    assertThat(store.finish(key, SUCCESS, counts, 50, 30L)).isFalse();
                    assertThat(queue.queued()).isOne();
                    assertThat(reader.aggregate(team, null, null).pending()).isOne();
                } finally {
                    writer.offline = false;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (queue.queued() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
                assertThat(queue.queued()).isZero();
                assertThat(store.finish(key, SUCCESS, counts, 50, 30L)).isFalse();
                var settled = reader.aggregate(team, null, null);
                assertThat(settled.attempts()).isOne();
                assertThat(settled.pending()).isZero();
                assertThat(settled.succeeded()).isOne();
                assertThat(settled.total()).isEqualByComparingTo("5");

                // Simulate a disconnect after the database accepted an auto-committed write.
                var ambiguous = new LlmUsageStore.Key(key.requestId(), 2);
                writer.loseAcknowledgement = true;
                assertThat(store.begin(ambiguous, "caller", model, false, System.currentTimeMillis()))
                        .isFalse();
                assertThat(reader.aggregate(team, null, null).pending()).isOne();
                assertThat(store.begin(ambiguous, "caller", model, false, System.currentTimeMillis()))
                        .isFalse();
                writer.loseAcknowledgement = true;
                assertThat(store.finish(ambiguous, SUCCESS, counts, 50, null)).isFalse();
                assertThat(reader.aggregate(team, null, null).total()).isEqualByComparingTo("10");
                var audio = new LlmUsageStore.Key(key.requestId(), 3);
                var asr = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.FUN_ASR, 1, 60000, null);
                assertThat(store.beginRoutedAdmission(
                                        audio,
                                        "caller",
                                        model,
                                        true,
                                        System.currentTimeMillis(),
                                        60000,
                                        false,
                                        asr,
                                        null)
                                .admitted())
                        .isTrue();
                assertThat(store.finishAudio(audio, SUCCESS, 1000L, 100, null, false))
                        .isTrue();
            }
        }
    }
}
