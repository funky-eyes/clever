package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcLlmAccountingConcurrencyTest {
    @Test
    void h2() throws Exception {
        run(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String url = System.getenv("CLEVER_TEST_" + name + "_URL");
        assumeTrue(url != null && Boolean.parseBoolean(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        run(
                dialect,
                url,
                System.getenv("CLEVER_TEST_" + name + "_USER"),
                System.getenv("CLEVER_TEST_" + name + "_PASSWORD"));
    }

    private void run(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            String team = new JdbcIdentityStore(db)
                    .createTeam("accounting-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString(),
                    modelId = UUID.randomUUID().toString();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            team,
                            "p-" + UUID.randomUUID(),
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
            var model = new LlmRegistry.Model(modelId, team, "chat-" + UUID.randomUUID(), provider, "vendor", true, 0);
            registry.createModel(model);
            var quota = new JdbcLlmQuotaStore(db);
            quota.replace(
                    team, LlmQuotaStore.Scope.MODEL, modelId, 0, new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            var otherModel = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat-" + UUID.randomUUID(), provider, "vendor", true, 0);
            registry.createModel(otherModel);
            quota.replace(
                    team,
                    LlmQuotaStore.Scope.MODEL,
                    otherModel.id(),
                    0,
                    new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            checkLockOrder(db, team, model, otherModel);
            String platformProvider = UUID.randomUUID().toString(),
                    platformModel = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            platformProvider,
                            LlmRegistry.PLATFORM,
                            "p-" + UUID.randomUUID(),
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
            registry.createModel(new LlmRegistry.Model(
                    platformModel,
                    LlmRegistry.PLATFORM,
                    "chat-" + UUID.randomUUID(),
                    platformProvider,
                    "vendor",
                    true,
                    0));
            quota.replace(
                    LlmRegistry.PLATFORM,
                    LlmQuotaStore.Scope.MODEL,
                    platformModel,
                    0,
                    new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            checkWindowOrder(db, quota, LlmRegistry.PLATFORM, platformModel);
        }
    }

    private void checkLockOrder(DataSource db, String team, LlmRegistry.Model model, LlmRegistry.Model otherModel)
            throws Exception {
        var plain = new JdbcLlmUsageStore(db);
        var price = new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        null));
        var one = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var two = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var independent = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        long now = System.currentTimeMillis();
        record(plain, one, model, now, price);
        var quotaLocked = new CountDownLatch(1);
        var finishContinue = new CountDownLatch(1);
        var recordWaiting = new CountDownLatch(1);
        var recordContinue = new CountDownLatch(1);
        BiConsumer<String, String> finishHook = (sql, phase) -> {
            if (phase.equals("after") && sql.startsWith("UPDATE clever_llm_quota SET minute_used=")) {
                quotaLocked.countDown();
                await(finishContinue);
            }
        };
        BiConsumer<String, String> recordHook = (sql, phase) -> {
            if (phase.equals("before")
                    && sql.startsWith("SELECT version,rpm,concurrency_limit")
                    && sql.endsWith("FOR UPDATE")) {
                recordWaiting.countDown();
                await(recordContinue);
            }
        };
        var finishing = new JdbcLlmUsageStore(wrap(db, finishHook));
        var recording = new JdbcLlmUsageStore(wrap(db, recordHook));
        var counts = new LlmUsageStore.Counts(8, 3, 2L, 11);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var finish = pool.submit(() -> finishing.finish(one, SUCCESS, counts, 1, null));
            try {
                assertThat(quotaLocked.await(5, TimeUnit.SECONDS)).isTrue();
                var started = pool.submit(() -> {
                    record(recording, two, model, now, price);
                    return true;
                });
                assertThat(recordWaiting.await(5, TimeUnit.SECONDS)).isTrue();
                var other = pool.submit(() -> {
                    record(plain, independent, otherModel, now, price);
                    return true;
                });
                assertThat(other.get(5, TimeUnit.SECONDS)).isTrue();
                finishContinue.countDown();
                assertThat(finish.get(5, TimeUnit.SECONDS)).isTrue();
                recordContinue.countDown();
                assertThat(started.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                finishContinue.countDown();
                recordContinue.countDown();
            }
        }
        assertThat(plain.finish(two, SUCCESS, counts, 1, null)).isTrue();
        assertThat(plain.finish(independent, SUCCESS, counts, 1, null)).isTrue();
        record(plain, two, model, now, price);
        assertThat(plain.finish(two, SUCCESS, counts, 1, null)).isFalse();
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT COUNT(*), SUM(estimated_amount) FROM clever_llm_spend WHERE team_id=?")) {
            s.setString(1, team);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(3);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("0.000033");
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT requests_used,minute_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model.id());
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(2);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("22");
            }
        }
    }

    private void checkWindowOrder(DataSource db, JdbcLlmQuotaStore quota, String team, String model) throws Exception {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "UPDATE clever_llm_quota SET minute_slot=0,day_slot=0,requests_used=0,minute_used=0,day_used=0 WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model);
            assertThat(s.executeUpdate()).isOne();
        }
        var rule = quota.createPolicy(
                team,
                new LlmQuotaPolicy.Definition(
                        "window-" + UUID.randomUUID(),
                        true,
                        new LlmQuotaPolicy.Match(null, model, null),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        100,
                        List.of()));
        // The old transaction is paused before row locking, after its old clock value was captured.
        var oldWaiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before")
                    && sql.startsWith("SELECT version,rpm,concurrency_limit")
                    && sql.endsWith("FOR UPDATE")) {
                oldWaiting.countDown();
                await(release);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var old = pool.submit(() -> {
                try (var c = wrap(db, hook).getConnection()) {
                    c.setAutoCommit(false);
                    JdbcLlmQuotaStore.reserveDeferred(c, team, LlmQuotaStore.Scope.MODEL, model, 60_000, 60_000, true);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            c,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1),
                            60_000);
                    c.commit();
                }
                return true;
            });
            try {
                assertThat(oldWaiting.await(5, TimeUnit.SECONDS)).isTrue();
                try (var c = db.getConnection()) {
                    c.setAutoCommit(false);
                    // A newer transaction has already advanced both windows.
                    JdbcLlmQuotaStore.reserveDeferred(
                            c, team, LlmQuotaStore.Scope.MODEL, model, 86_520_000, 86_520_000, true);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            c,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1442),
                            86_520_000);
                    c.commit();
                }
                release.countDown();
                assertThat(old.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT minute_slot,requests_used,minute_used,day_slot,day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(1442);
                assertThat(r.getLong(2)).isOne();
                assertThat(r.getBigDecimal(3)).isEqualByComparingTo("1");
                assertThat(r.getLong(4)).isOne();
                assertThat(r.getBigDecimal(5)).isEqualByComparingTo("1");
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            s.setString(1, rule.id());
            s.setString(2, team);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(1442);
                assertThat(r.getLong(2)).isOne();
            }
        }
    }

    private static void record(
            JdbcLlmUsageStore store,
            LlmUsageStore.Key key,
            LlmRegistry.Model model,
            long now,
            LlmSpendStore.Pricing price)
            throws SQLException {
        store.recordDeferred(
                key,
                "caller",
                model,
                false,
                now,
                60_000,
                false,
                null,
                null,
                price,
                List.of(LlmQuotaStore.Scope.MODEL),
                List.of());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) throw new AssertionError("test gate timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static BiConsumer<String, String> once(BiConsumer<String, String> action) {
        return action;
    }

    private static DataSource wrap(DataSource delegate, BiConsumer<String, String> hook) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
                    Object value = invoke(delegate, m, a);
                    if (!(value instanceof Connection c) || !m.getName().equals("getConnection")) return value;
                    return Proxy.newProxyInstance(
                            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (cp, cm, ca) -> {
                                Object result = invoke(c, cm, ca);
                                if (!(result instanceof PreparedStatement s)
                                        || !cm.getName().equals("prepareStatement")) return result;
                                String sql = (String) ca[0];
                                return Proxy.newProxyInstance(
                                        PreparedStatement.class.getClassLoader(),
                                        new Class<?>[] {PreparedStatement.class},
                                        (sp, sm, sa) -> {
                                            boolean execute = sm.getName().equals("executeUpdate")
                                                    || sm.getName().equals("executeQuery");
                                            if (execute) hook.accept(sql, "before");
                                            Object output = invoke(s, sm, sa);
                                            if (execute) hook.accept(sql, "after");
                                            return output;
                                        });
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
