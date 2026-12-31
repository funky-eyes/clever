package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmAsyncUsageStore;
import icu.funkye.clever.llm.LlmEstimatedQuota;
import icu.funkye.clever.llm.LlmPriceSnapshot;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageAttribution;
import icu.funkye.clever.llm.LlmUsageEvent;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.llm.LlmUsageWriteQueue;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcLlmBatchTest {
    @Test
    void postgresBatchesBothTablesAndRetainsEveryAttempt() throws Exception {
        String url = System.getenv("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null && Boolean.parseBoolean(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("CLEVER_TEST_POSTGRES_USER"));
        config.setPassword(System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"));
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.POSTGRESQL).migrate();
            var durable = new JdbcLlmUsageStore(db);
            String team = new JdbcIdentityStore(db)
                    .createTeam("batch-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0);
            var usd = LlmSpendStore.Currency.USD;
            var pricing = durable.spend()
                    .replacePricing(
                            provider,
                            "native",
                            0,
                            new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, new BigDecimal("500")));
            var metrics = new PlatformRuntimeMetrics();
            var delivered = new AtomicInteger();
            var firstSettlement = new CountDownLatch(1);
            durable.observeSettledUsage(k -> {
                delivered.incrementAndGet();
                firstSettlement.countDown();
            });
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var store = new LlmAsyncUsageStore(durable, queue, prices)) {
                for (int i = 0; i < 128; i++) {
                    var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    // An unrelated stream terminal update cannot be inserted as a receipt.
                    // It must not split the eligible receipts into individual transactions.
                    if (i == 45)
                        store.finishGuardedStreamExplanation(
                                team, UUID.randomUUID().toString(), LlmUsageStore.GuardedStreamOutcome.COMPLETED);
                    assertThat(store.begin(key, "token", model, false, System.currentTimeMillis()))
                            .isTrue();
                    assertThat(store.finish(key, SUCCESS, new LlmUsageStore.Counts(1, 3, null, 4), 10, null))
                            .isTrue();
                    store.saveExplanation(
                            key.requestId(),
                            new LlmUsageStore.ExplanationOwner(team, "token", "hash", true),
                            new LlmUsageStore.RouteExplanation("chat", "ordered", 200, "ok", List.of(), List.of()));
                    if (i == 0) {
                        assertThat(firstSettlement.await(300, TimeUnit.MILLISECONDS))
                                .as("a partial memory batch must wait before publishing a durable settlement")
                                .isFalse();
                        assertThat(firstSettlement.await(4, TimeUnit.SECONDS)).isTrue();
                    }
                }
            }
            assertThat(delivered).hasValue(128);
            assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 0");
            try (var c = db.getConnection()) {
                for (String table : List.of("clever_llm_usage", "clever_llm_spend", "clever_llm_route_explanation")) {
                    try (var s = c.prepareStatement(
                            "SELECT count(*),count(distinct xmin::text) FROM " + table + " WHERE team_id=?")) {
                        s.setString(1, team);
                        try (var r = s.executeQuery()) {
                            r.next();
                            assertThat(r.getLong(1)).isEqualTo(128);
                            assertThat(r.getLong(2))
                                    .as("transactions writing %s", table)
                                    .isLessThan(64);
                        }
                    }
                }
            }
            assertThat(durable.spend().totals(team, null, null, null))
                    .singleElement()
                    .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.000512"));
            // Warm a real database-mode projection and leave one outstanding hold.
            var hold = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long now = System.currentTimeMillis();
            assertThat(durable.begin(hold, "token", model, false, now)).isTrue();
            var a = attempt(model, pricing, now, 1);
            var b = attempt(model, pricing, now, 2);
            var owner = new LlmUsageStore.ExplanationOwner(team, "token", "a".repeat(64), true);
            var explanation = new LlmUsageEvent.ExplanationCreated(
                    a.requestId(),
                    owner,
                    new LlmUsageStore.RouteExplanation("chat", "ordered", 200, "ok", List.of(), List.of()));
            durable.saveExplanation(a.requestId(), owner, explanation.explanation());
            // Fail the last insert after the usage and spend inserts have executed.
            assertThatThrownBy(() -> durable.recordBatch(List.of(a, b, explanation)))
                    .isInstanceOf(SQLException.class);
            assertThat(delivered).hasValue(128);
            assertThat(durable.recordBatch(List.of(a, b))).isTrue();
            assertThat(delivered).hasValue(130);
            assertThatThrownBy(() -> durable.recordBatch(List.of(a, b))).isInstanceOf(SQLException.class);
            durable.recordCompleted(a, LlmEstimatedQuota.CHARGE);
            assertThat(delivered).hasValue(130);
            try (var pool = Executors.newFixedThreadPool(4)) {
                var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 8; i++) {
                    futures.add(pool.submit(() -> durable.recordBatch(
                            List.of(attempt(model, pricing, now, 1), attempt(model, pricing, now, 2)))));
                }
                for (var f : futures) assertThat(f.get(10, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(delivered).hasValue(146);
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c,
                            "SELECT settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=? AND scope_kind='TEAM'",
                            team);
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getBigDecimal(1)).isEqualByComparingTo("0.000692");
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("1");
            }
            try (var c = db.getConnection()) {
                var totals = JdbcLlmBudgetSnapshot.load(c).teams().get(team).totals();
                assertThat(totals.held()).isEqualByComparingTo("1");
                assertThat(totals.estimated()).isEqualByComparingTo("0.000692");
            }
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c,
                            "SELECT cached_tokens,cache_creation_tokens,route_kind,route_provider_version,attribution_user_key,first_content_ns,streaming FROM clever_llm_usage WHERE request_id=? AND attempt_no=?",
                            b.requestId(),
                            2);
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(2);
                assertThat(r.getLong(2)).isEqualTo(1);
                assertThat(r.getString(3)).isEqualTo("CHAT");
                assertThat(r.getLong(4)).isEqualTo(3);
                assertThat(r.getString(5)).isEqualTo("a".repeat(64));
                assertThat(r.getLong(6)).isEqualTo(4);
                assertThat(r.getBoolean(7)).isTrue();
            }
            assertThat(durable.finish(hold, SUCCESS, new LlmUsageStore.Counts(1, 1, null, 2), 10, null))
                    .isTrue();
            assertThat(durable.spend().totals(team, null, null, null))
                    .singleElement()
                    .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.000694"));
            // Late data spanning two windows must invalidate the old projection.
            assertThat(durable.recordBatch(
                            List.of(attempt(model, pricing, now - 172800000L, 1), attempt(model, pricing, now, 1))))
                    .isTrue();
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c, "SELECT policy_version FROM clever_llm_budget_balance WHERE team_id=?", team);
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isZero();
            }
            // A cold projection must include all earlier charges, not just this batch.
            assertThat(durable.recordBatch(List.of(attempt(model, pricing, now, 1), attempt(model, pricing, now, 1))))
                    .isTrue();
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c,
                            "SELECT policy_version,settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=?",
                            team);
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1))
                        .as("rebuild current window after rollover")
                        .isEqualTo(1);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("0.000724");
                assertThat(r.getBigDecimal(3)).isEqualByComparingTo("0");
            }
            assertThat(durable.recordBatch(List.of(attempt(model, pricing, now, 1))))
                    .isTrue();
            try (var c = db.getConnection()) {
                var snapshot = JdbcLlmBudgetSnapshot.load(c).teams().get(team).totals();
                assertThat(snapshot.estimated()).isEqualByComparingTo("0.000734");
                // Simulate a legacy writer that left a stale projection and a phase-zero quote.
                try (var legacy = JdbcLlmSpendStore.statement(
                        c,
                        "UPDATE clever_llm_spend SET balance_phase=0,estimated_amount=estimated_amount+1 WHERE request_id=?",
                        a.requestId())) {
                    assertThat(legacy.executeUpdate()).isEqualTo(1);
                }
                assertThat(JdbcLlmBudgetSnapshot.load(c)
                                .teams()
                                .get(team)
                                .totals()
                                .estimated())
                        .isEqualByComparingTo("1.000734");
                try (var undo = JdbcLlmSpendStore.statement(
                        c,
                        "UPDATE clever_llm_spend SET balance_phase=2,estimated_amount=estimated_amount-1 WHERE request_id=?",
                        a.requestId())) {
                    undo.executeUpdate();
                }
                try (var expired = JdbcLlmSpendStore.statement(
                        c, "UPDATE clever_llm_route_explanation SET recorded_ms=0 WHERE request_id=?", a.requestId())) {
                    assertThat(expired.executeUpdate()).isEqualTo(1);
                }
            }
            assertThat(durable.purgeExpiredExplanations()).isEqualTo(1);
            assertThat(durable.purgeExpiredExplanations()).isZero();
            // The provider can report more than was reserved. Settle every delivered attempt,
            // including an overrun, and reject the next admission without creating a new hold.
            var rate = new BigDecimal("100000000");
            var expensive = durable.spend()
                    .replacePricing(
                            provider,
                            "native",
                            pricing.version(),
                            new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
            assertThat(durable.recordBatch(
                            List.of(attempt(model, expensive, now, 1), attempt(model, expensive, now, 1))))
                    .isTrue();
            try (var c = db.getConnection()) {
                var state = JdbcLlmBudgetSnapshot.load(c).teams().get(team);
                assertThat(state.totals().estimated()).isEqualByComparingTo("2000.000734");
                assertThat(state.budget().limit().subtract(state.totals().charged()))
                        .isEqualByComparingTo("-1500.000734");
            }
            var rejected = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            assertThatThrownBy(() -> durable.begin(rejected, "token", model, false, now))
                    .isInstanceOf(LlmSpendStore.Exceeded.class);
            assertThat(durable.spend().budget(team).totals().charged()).isEqualByComparingTo("2000.000734");
            assertThat(durable.recordBatch(List.of())).isFalse();
            var tooMany = java.util.Collections.<LlmUsageEvent>nCopies(129, a);
            assertThat(durable.recordBatch(tooMany)).isFalse();
            durable.spend()
                    .replaceScopedBudget(
                            team,
                            LlmSpendStore.Scope.PROVIDER,
                            provider,
                            new LlmSpendStore.ScopedBudget(
                                    0, usd, BigDecimal.TEN, LlmSpendStore.Enforcement.BLOCK, List.of(80)));
            var first = attempt(model, pricing, now, 1);
            var second = attempt(model, pricing, now, 1);
            assertThat(durable.recordBatch(List.of(first, second))).isFalse();
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c,
                            "SELECT count(*) FROM clever_llm_usage WHERE request_id IN (?,?)",
                            first.requestId(),
                            second.requestId());
                    var r = s.executeQuery()) {
                r.next();
                assertThat(r.getLong(1)).isZero();
            }
        }
    }

    @Test
    void postsPairedReceiptsAcrossTeamsWithOneSetOfLocksAndOneWarmBalanceUpdate() throws Exception {
        String url = System.getenv("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null && Boolean.parseBoolean(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("CLEVER_TEST_POSTGRES_USER"));
        config.setPassword(System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"));
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.POSTGRESQL).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            var models = new ArrayList<LlmRegistry.Model>();
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            var pricing = new LlmSpendStore.Pricing(1, price);
            long now = System.currentTimeMillis();
            for (int i = 0; i < 2; i++) {
                String team = new JdbcIdentityStore(db)
                        .createTeam("paired-" + UUID.randomUUID(), "", null, List.of())
                        .id();
                var provider = UUID.randomUUID().toString();
                registry.createProvider(
                        new LlmRegistry.Provider(
                                provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                        null);
                durable.spend().replacePricing(provider, "native", 0, price);
                durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN));
                // A configured scoped policy with no materialized projection must not trigger an empty UPDATE.
                durable.spend()
                        .replaceScopedBudget(
                                team,
                                LlmSpendStore.Scope.PROVIDER,
                                provider,
                                new LlmSpendStore.ScopedBudget(
                                        0, usd, BigDecimal.TEN, LlmSpendStore.Enforcement.BLOCK, List.of()));
                models.add(new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0));
            }
            var left = models.getFirst();
            var right = models.getLast();
            assertThat(durable.recordBatch(List.of(attempt(left, pricing, now, 1))))
                    .isTrue();
            // One new projection needs a ledger rebuild alongside one warm increment.
            assertThat(durable.recordBatch(List.of(attempt(right, pricing, now, 1), attempt(left, pricing, now, 1))))
                    .isTrue();
            var calls = new ArrayList<String>();
            try (var c = db.getConnection()) {
                assertThat(PostgresLlmUsageBatch.write(
                                trace(c, calls),
                                List.of(attempt(left, pricing, now, 1), attempt(right, pricing, now, 1))))
                        .isTrue();
            }
            var events = new ArrayList<LlmUsageEvent>();
            for (int i = 0; i < 128; i++) {
                var model = models.get(i % 2);
                var a = attempt(model, pricing, now, 1);
                events.add(a);
                events.add(new LlmUsageEvent.ExplanationCreated(
                        a.requestId(),
                        new LlmUsageStore.ExplanationOwner(model.teamId(), "token", "a".repeat(64), true),
                        new LlmUsageStore.RouteExplanation("chat", "ordered", 200, "ok", List.of(), List.of())));
            }
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertThat(calls)
                            .filteredOn(q -> q.contains("FOR SHARE"))
                            .as("team fences")
                            .hasSize(1),
                    () -> assertThat(calls)
                            .filteredOn(q -> q.contains("FOR UPDATE"))
                            .as("policy locks")
                            .hasSize(1),
                    () -> assertThat(calls)
                            .filteredOn(q -> q.contains("UPDATE clever_llm_budget_balance"))
                            .as("balance updates")
                            .hasSize(1),
                    () -> assertThat(durable.recordBatch(events))
                            .as("128 paired attempts and explanations")
                            .isTrue());
            assertThat(durable.recordBatch(java.util.Collections.nCopies(129, events.getLast())))
                    .isFalse();
            assertThat(durable.recordBatch(java.util.Collections.nCopies(257, events.getFirst())))
                    .isFalse();
            try (var c = db.getConnection();
                    var s = JdbcLlmSpendStore.statement(
                            c,
                            """
                            SELECT count(*),count(distinct u.xmin::text)
                            FROM clever_llm_usage u JOIN clever_llm_route_explanation e
                              ON e.request_id=u.request_id AND e.team_id=u.team_id AND e.xmin=u.xmin
                            WHERE u.team_id IN (?,?)
                            """,
                            left.teamId(),
                            right.teamId());
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).isEqualTo(128);
                assertThat(r.getInt(2)).isOne();
            }
            try (var c = db.getConnection()) {
                var snapshot = JdbcLlmBudgetSnapshot.load(c);
                assertThat(snapshot.teams().get(left.teamId()).totals().estimated())
                        .isEqualByComparingTo("0.00067");
                assertThat(snapshot.teams().get(right.teamId()).totals().estimated())
                        .isEqualByComparingTo("0.00066");
            }
            // A receipt in another currency is durable but cannot debit either USD projection.
            var eur = new LlmSpendStore.Pricing(
                    1,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.EUR, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var foreign = attempt(left, eur, now, 1);
            assertThat(durable.recordBatch(List.of(foreign, excluded(foreign, Exclusion.FAILURE))))
                    .isFalse();
            assertThat(durable.recordBatch(List.of(foreign))).isTrue();
            assertThat(durable.spend().totals(left.teamId(), null, null, null))
                    .filteredOn(t -> t.currency() == LlmSpendStore.Currency.EUR)
                    .singleElement()
                    .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.00001"));
            try (var c = db.getConnection()) {
                assertThat(JdbcLlmBudgetSnapshot.load(c)
                                .teams()
                                .get(left.teamId())
                                .totals()
                                .estimated())
                        .isEqualByComparingTo("0.00067");
                JdbcLlmQuotaStore.transaction(c);
                assertThatThrownBy(() -> JdbcLlmSpendStore.lockBatch(
                                c,
                                java.util.Set.of(
                                        left.teamId(), UUID.randomUUID().toString())))
                        .isInstanceOf(java.util.NoSuchElementException.class);
                c.rollback();
            }

            // One disabled budget rolls back all new details, including the other team's charge.
            durable.spend().replaceBudget(right.teamId(), new LlmSpendStore.Budget(1, usd, null));
            var retry = attempt(left, pricing, now, 1);
            assertThat(durable.recordBatch(List.of(retry, attempt(right, pricing, now, 1))))
                    .isFalse();
            assertThat(durable.recordBatch(List.of(retry))).isTrue();
            assertThat(durable.spend().budget(left.teamId()).totals().estimated())
                    .isEqualByComparingTo("0.00068");
        }
    }

    private static Connection trace(Connection conn, List<String> statements) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                JdbcLlmBatchTest.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) && args[0] instanceof String query)
                        statements.add(query);
                    try {
                        return method.invoke(conn, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @Test
    void batchesScopedChargesAndCurrentQuotaDeltasOnlyOnce() throws Exception {
        String url = System.getenv("CLEVER_TEST_POSTGRES_URL");
        assumeTrue(url != null && Boolean.parseBoolean(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("CLEVER_TEST_POSTGRES_USER"));
        config.setPassword(System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"));
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.POSTGRESQL).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var team = new JdbcIdentityStore(db)
                    .createTeam("multi-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            var provider = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0);
            var usd = LlmSpendStore.Currency.USD;
            var pricing = durable.spend()
                    .replacePricing(
                            provider,
                            "native",
                            0,
                            new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, new BigDecimal("500")));
            durable.spend()
                    .replaceScopedBudget(
                            team,
                            LlmSpendStore.Scope.PROVIDER,
                            provider,
                            new LlmSpendStore.ScopedBudget(
                                    0, usd, BigDecimal.TEN, LlmSpendStore.Enforcement.BLOCK, List.of()));
            var held = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long now = System.currentTimeMillis();
            assertThat(durable.begin(held, "token", model, false, now)).isTrue();
            var store = new JdbcLlmQuotaStore(db);
            store.replace(
                    team, LlmQuotaStore.Scope.TARGET, provider, 0, new LlmQuotaStore.Limits(100L, null, 1000L, 5000L));
            var rule = store.createPolicy(
                    team,
                    LlmQuotaPolicy.fromJson(
                            """
                {"name":"day","group_by":"team","window":"day","max_requests":250}
                """));
            var day = LlmQuotaPolicy.Window.DAY;
            String bucket = "a".repeat(64);
            var rate = new JdbcLlmQuotaSnapshot.DeferredRate(rule.id(), rule.version(), bucket, day, day.slot(now));
            var stale =
                    new JdbcLlmQuotaSnapshot.DeferredRate(rule.id(), rule.version() + 1, bucket, day, day.slot(now));
            var old = new JdbcLlmQuotaSnapshot.DeferredRate(rule.id(), rule.version(), bucket, day, day.slot(now) - 1);
            var a = metered(model, pricing, now, List.of(rate, stale));
            var b = metered(model, pricing, now, List.of(rate));
            var c = metered(model, pricing, now - 86400000, List.of(old));
            assertThat(durable.recordBatch(List.of(a, b, c)))
                    .as("scoped quota transaction")
                    .isTrue();
            assertThatThrownBy(() -> durable.recordBatch(List.of(metered(model, pricing, now, List.of(rate)), a)))
                    .isInstanceOf(SQLException.class);
            try (var conn = db.getConnection()) {
                try (var s = JdbcLlmSpendStore.statement(
                                conn, "SELECT day_used FROM clever_llm_quota WHERE team_id=?", team);
                        var r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getBigDecimal(1)).isEqualByComparingTo("20");
                }
                try (var s = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?",
                                rule.id(),
                                bucket);
                        var r = s.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(2);
                }
                try (var s = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT count(*), count(distinct xmin::text),count(provider_lease_ms),count(caller_lease_ms) FROM clever_llm_usage WHERE team_id=? AND outcome='SUCCESS'",
                                team);
                        var r = s.executeQuery()) {
                    r.next();
                    assertThat(r.getLong(1)).isEqualTo(3);
                    assertThat(r.getLong(2)).isOne();
                    assertThat(r.getLong(3)).isEqualTo(3);
                    assertThat(r.getLong(4)).isZero();
                }
            }
            assertThat(durable.spend().budget(team).totals().estimated()).isEqualByComparingTo("0.00002");
            assertThat(durable.spend()
                            .scopedBudget(team, LlmSpendStore.Scope.PROVIDER, provider)
                            .totals()
                            .held())
                    .isEqualByComparingTo("1");
            assertThat(durable.recordBatch(List.of(metered(model, pricing, now, List.of(rate)))))
                    .isTrue();
            assertThat(durable.spend()
                            .scopedBudget(team, LlmSpendStore.Scope.PROVIDER, provider)
                            .totals()
                            .estimated())
                    .isEqualByComparingTo("0.00003");

            assertSharedWindowSnapshot(db, durable, team, provider, registry, now);

            // The first cross-day batch invalidated the scoped projection. A new durable hold must
            // rebuild it, and subsequent concurrent batches may not consume either outstanding hold.
            assertThat(durable.begin(
                            new LlmUsageStore.Key(UUID.randomUUID().toString(), 1), "token", model, false, now))
                    .isTrue();
            try (var pool = Executors.newFixedThreadPool(4)) {
                var jobs = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 12; i++) {
                    jobs.add(pool.submit(() -> durable.recordBatch(List.of(
                            metered(model, pricing, now, List.of(rate)),
                            metered(model, pricing, now, List.of(rate))))));
                }
                for (var job : jobs) assertThat(job.get(15, TimeUnit.SECONDS)).isTrue();
            }
            try (var conn = db.getConnection()) {
                try (var stmt = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=? AND scope_kind='PROVIDER'",
                                team);
                        var r = stmt.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getBigDecimal(1)).isEqualByComparingTo("0.00027");
                    assertThat(r.getBigDecimal(2)).isEqualByComparingTo("2");
                }
                try (var stmt = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?",
                                rule.id(),
                                bucket);
                        var r = stmt.executeQuery()) {
                    r.next();
                    assertThat(r.getLong(1)).isEqualTo(27);
                }
                try (var stmt = JdbcLlmSpendStore.statement(
                        conn,
                        "UPDATE clever_llm_quota SET minute_slot=?,day_slot=?,requests_used=7,minute_used=11,day_used=12 WHERE team_id=?",
                        now / 60000 + 5,
                        now / 86400000 + 5,
                        team)) {
                    assertThat(stmt.executeUpdate()).isOne();
                }
                assertThat(durable.recordBatch(List.of(metered(model, pricing, now, List.of()))))
                        .isTrue();
                try (var stmt = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT requests_used,minute_used,day_used FROM clever_llm_quota WHERE team_id=?",
                                team);
                        var r = stmt.executeQuery()) {
                    r.next();
                    assertThat(r.getLong(1)).isEqualTo(7);
                    assertThat(r.getLong(2)).isEqualTo(11);
                    assertThat(r.getLong(3)).isEqualTo(12);
                }
                var rateOnly = excluded(attempt(model, pricing, now, 1), Exclusion.RATE);
                assertThat(durable.recordBatch(List.of(rateOnly))).isTrue();
                // Removing the active team budget requires the ordinary accounting path.
                durable.spend().replaceBudget(team, new LlmSpendStore.Budget(1, usd, null));
                assertThat(durable.recordBatch(List.of(metered(model, pricing, now, List.of(rate)))))
                        .isFalse();
                try (var stmt = JdbcLlmSpendStore.statement(
                                conn,
                                "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?",
                                rule.id(),
                                bucket);
                        var r = stmt.executeQuery()) {
                    r.next();
                    assertThat(r.getLong(1)).isEqualTo(27);
                }
            }
        }
    }

    private static void assertSharedWindowSnapshot(
            HikariDataSource db,
            JdbcLlmUsageStore durable,
            String team,
            String provider,
            JdbcLlmRegistry registry,
            long now)
            throws Exception {
        var usd = LlmSpendStore.Currency.USD;
        var peers = new java.util.ArrayList<String>();
        var memberPolicy =
                new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.TEN, LlmSpendStore.Enforcement.BLOCK, List.of());
        durable.spend().replaceScopedBudget(team, LlmSpendStore.Scope.MEMBER, team, memberPolicy);
        for (int i = 0; i < 4; i++) {
            var other = new JdbcIdentityStore(db)
                    .createTeam("peer-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            peers.add(other);
            durable.spend().replaceScopedBudget(other, LlmSpendStore.Scope.MEMBER, other, memberPolicy);
            durable.spend().replaceBudget(other, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN));
            var pid = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            pid, other, "peer", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var pricing = durable.spend()
                    .replacePricing(
                            pid,
                            "native",
                            0,
                            new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var peer = new LlmRegistry.Model(
                    "model",
                    other,
                    "chat",
                    pid,
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.CHAT,
                    null,
                    null,
                    java.util.Map.of(),
                    null,
                    java.util.Map.of(),
                    "same-member");
            var events = new ArrayList<LlmUsageEvent>();
            for (int n = 0; n <= i; n++) events.add(attempt(peer, pricing, now, 1));
            assertThat(durable.recordBatch(events)).isTrue();
        }
        try (var conn = db.getConnection()) {
            var scans = new java.util.ArrayList<String>();
            var snapshot = JdbcLlmBudgetSnapshot.load(trace(conn, scans));
            var providerKey = new JdbcLlmBudgetSnapshot.ScopedKey(
                    team, LlmSpendStore.Scope.PROVIDER, icu.funkye.clever.persistence.StableKeyHash.sha256(provider));
            var totals = snapshot.scoped().get(providerKey).totals();
            assertThat(totals.estimated()).isEqualByComparingTo("0.00003");
            assertThat(totals.held()).isEqualByComparingTo("1");
            assertThat(snapshot.members().keySet()).noneMatch(k -> team.equals(k.team()));
            for (int i = 0; i < peers.size(); i++) {
                var key = new JdbcLlmBudgetSnapshot.ScopedKey(
                        peers.get(i),
                        LlmSpendStore.Scope.MEMBER,
                        icu.funkye.clever.persistence.StableKeyHash.sha256("same-member"));
                assertThat(snapshot.members().get(key).estimated()).isEqualByComparingTo(BigDecimal.valueOf(i + 1, 5));
            }
            var windows = snapshot.scoped().entrySet().stream()
                    .collect(java.util.stream.Collectors.groupingBy(
                            e -> List.of(
                                    e.getValue().budget().currency(),
                                    e.getValue().startsAtMs(),
                                    e.getValue().resetsAtMs()),
                            java.util.stream.Collectors.mapping(
                                    e -> e.getKey().team(), java.util.stream.Collectors.toSet())));
            int chunks = windows.values().stream()
                    .mapToInt(teams -> Math.ceilDiv(teams.size(), 256))
                    .sum();
            assertThat(scans.stream()
                            .filter(q -> q.contains("clever_llm_spend s") && q.contains("GROUP BY s.currency,"))
                            .count())
                    .as("one aggregate per shared currency and window chunk")
                    .isEqualTo(chunks);
        }
    }

    private static LlmUsageEvent.AttemptCompleted metered(
            LlmRegistry.Model model,
            LlmSpendStore.Pricing price,
            long now,
            List<JdbcLlmQuotaSnapshot.DeferredRate> rates) {
        var a = attempt(model, price, now, 1);
        return new LlmUsageEvent.AttemptCompleted(
                a.key(),
                a.credentialId(),
                model,
                true,
                now,
                60000,
                false,
                a.route(),
                null,
                price,
                List.of(LlmQuotaStore.Scope.CALLER, LlmQuotaStore.Scope.MODEL, LlmQuotaStore.Scope.TARGET),
                rates,
                SUCCESS,
                a.counts(),
                null,
                25,
                4L,
                false,
                false);
    }

    private static LlmUsageEvent.AttemptCompleted attempt(
            LlmRegistry.Model model, LlmSpendStore.Pricing pricing, long now, int ordinal) {
        var route = new LlmRoutingSignal.Attempt(
                LlmRoutingSignal.Kind.CHAT,
                3,
                60000,
                1L,
                false,
                pricing,
                true,
                null,
                null,
                new LlmUsageAttribution("a".repeat(64), null, null));
        return new LlmUsageEvent.AttemptCompleted(
                new LlmUsageStore.Key(UUID.randomUUID().toString(), ordinal),
                "token",
                model,
                true,
                now,
                60000,
                false,
                route,
                null,
                pricing,
                List.of(),
                List.of(),
                SUCCESS,
                new LlmUsageStore.Counts(6, 4, 2L, 10, 1L),
                null,
                25,
                4L,
                false,
                false);
    }

    @Test
    void meteredBatchLocksScopeBeforeCurrentRatesAndSkipsNoncurrentRates() throws Exception {
        var base = receipt("a", 1);
        var day = LlmQuotaPolicy.Window.DAY;
        for (boolean current : List.of(true, false)) {
            var db = new BatchScript();
            long slot = day.slot(1) + (current ? 0 : 1);
            var rate = new JdbcLlmQuotaSnapshot.DeferredRate("policy", 1, "a".repeat(64), day, slot);
            var event = metered(base.model(), base.pricing(), 1, List.of(rate));
            assertThat(db.store.recordBatch(List.of(event))).isTrue();
            if (current) assertThat(db.writes).containsExactly("quota", "usage", "rate", "spend");
            else assertThat(db.writes).containsExactly("quota", "usage", "spend");
            assertThat(db.transactions).containsExactly("commit");
        }
    }

    @Test
    void batchSqlGroupsOnlyWarmSubjectsAndRebuildsOnlyTheMissingTeam() throws Exception {
        var db = new BatchScript();
        db.teams = new Object[][] {{"a"}, {"b"}};
        db.policies = new Object[][] {db.policy("b", 9L), db.policy("a", 5L)};
        db.scopes = new Object[][] {{"a", "PROVIDER"}, {"a", "CALLER"}, {"a", "MEMBER"}};
        var first = receipt("a", 999);
        var second = receipt("a", 123);
        var peer = receipt("b", 456);
        var notifications = new ArrayList<LlmUsageStore.Key>();
        db.store.observeSettledUsage(key -> {
            assertThat(db.transactions).containsExactly("commit");
            notifications.add(key);
        });
        assertThat(db.store.recordBatch(List.of(peer, first, second))).isTrue();
        assertThat(notifications).containsExactly(peer.key(), first.key(), second.key());
        assertThat(db.locks).containsExactly("a", "b", "a", "b", "a", "b");
        assertThat(db.deltas)
                .containsExactlyInAnyOrder(
                        db.delta("a", "TEAM", "a", 5, 2, 123, 999),
                        db.delta("b", "TEAM", "b", 9, 1, 456, 456),
                        db.delta("a", "CALLER", "token", 0, 2, 123, 999),
                        db.delta("a", "PROVIDER", "provider", 0, 2, 123, 999));
        // The ledger aggregate already includes this receipt. Preserve pending holds on a cold rebuild.
        assertThat(db.rebuilt)
                .containsExactly(
                        "b",
                        icu.funkye.clever.persistence.StableKeyHash.sha256("b"),
                        9L,
                        "USD",
                        0L,
                        86400000L,
                        BigDecimal.TEN,
                        BigDecimal.ONE);
    }

    @Test
    void batchSqlRollsBackMissingOrMismatchedLockResults() {
        var messages = List.of(
                "Missing LLM team lock result",
                "Missing LLM budget lock result",
                "Missing LLM scoped projection result");
        for (int result = 0; result < messages.size(); result++) {
            var db = new BatchScript();
            db.resultCount = result;
            assertThatThrownBy(() -> db.store.recordBatch(List.of(receipt("a", 15))))
                    .isInstanceOf(SQLException.class)
                    .hasMessage(messages.get(result));
            assertThat(db.transactions).containsExactly("rollback");
            assertThat(db.deltas).isEmpty();
        }
        var missing = new BatchScript();
        missing.teams = new Object[][] {{"A"}};
        assertThatThrownBy(() -> missing.store.recordBatch(List.of(receipt("a", 15))))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertThat(missing.transactions).containsExactly("rollback");
    }

    @Test
    void batchSqlDistinguishesIneligiblePolicyFromAnotherCurrency() throws Exception {
        var db = new BatchScript();
        db.policies = new Object[0][];
        assertThat(db.store.recordBatch(List.of(receipt("a", 123)))).isFalse();
        assertThat(db.transactions).containsExactly("rollback");
        var eur = db.policy("a", 2);
        eur[1] = "EUR";
        db.policies = new Object[][] {eur};
        assertThat(db.store.recordBatch(List.of(receipt("a", 123)))).isTrue();
        assertThat(db.transactions).containsExactly("rollback", "commit");
        assertThat(db.deltas).isEmpty();
        assertThat(db.rebuilt).isEmpty();
    }

    @Test
    void batchSqlChecksBothRowLimitsBeforeOpeningTheTransaction() throws Exception {
        var db = new BatchScript();
        var request = receipt("a", 1);
        var explanation = new LlmUsageEvent.ExplanationCreated(
                request.requestId(),
                new LlmUsageStore.ExplanationOwner("a", "token", "identity", true),
                new LlmUsageStore.RouteExplanation("chat", "ordered", 200, "ok", List.of(), List.of()));
        assertThat(db.store.recordBatch(List.of())).isFalse();
        assertThat(db.store.recordBatch(List.of(excluded(request, Exclusion.FAILURE))))
                .isFalse();
        assertThat(db.store.recordBatch(java.util.Collections.nCopies(257, request)))
                .isFalse();
        assertThat(db.store.recordBatch(java.util.Collections.nCopies(129, request)))
                .isFalse();
        assertThat(db.store.recordBatch(java.util.Collections.nCopies(129, explanation)))
                .isFalse();
        assertThat(db.connections).isZero();
        assertThat(db.store.recordBatch(List.of(explanation))).isTrue();
        assertThat(db.locks).isEmpty();
        assertThat(db.store.recordBatch(List.of(request))).isTrue();
        assertThat(db.deltas).containsExactly(db.delta("a", "TEAM", "a", 1, 1, 1, 1));
        assertThat(db.transactions).containsExactly("commit", "commit");
    }

    private static LlmUsageEvent.AttemptCompleted receipt(String team, long at) {
        var model = new LlmRegistry.Model("model", team, "chat", "provider", "native", true, 0);
        var price = new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
        return attempt(model, new LlmSpendStore.Pricing(1, price), at, 1);
    }

    // Script only the JDBC boundary. SQL execution, lock ordering under contention and ledger
    // reconciliation are independently verified by the PostgreSQL tests above.
    private static final class BatchScript {
        Object[][] teams = {{"a"}};
        Object[][] policies = {policy("a", 1)};
        Object[][] scopes = {};
        int resultCount = 3;
        int connections;
        final List<String> transactions = new ArrayList<>();
        final List<String> writes = new ArrayList<>();
        final List<List<Object>> deltas = new ArrayList<>();
        final List<Object> locks = new ArrayList<>();
        final List<Object> rebuilt = new ArrayList<>();
        final JdbcLlmUsageStore store = new JdbcLlmUsageStore(jdbc(DataSource.class, (name, args) -> {
            if (!name.equals("getConnection")) throw new AssertionError(name);
            connections++;
            return jdbc(Connection.class, this::connection);
        }));

        Object[] policy(String team, long version) {
            return new Object[] {version, "USD", BigDecimal.TEN, "DAY", "UTC", 0L, 0L, null, team};
        }

        List<Object> delta(String team, String scope, String key, long version, int attempts, long first, long last) {
            return List.of(
                    team,
                    scope,
                    icu.funkye.clever.persistence.StableKeyHash.sha256(key),
                    "USD",
                    version,
                    BigDecimal.valueOf(attempts * 10L, 6),
                    first,
                    last);
        }

        private static <T> T jdbc(Class<T> type, BiFunction<String, Object[], Object> handler) {
            return type.cast(Proxy.newProxyInstance(
                    type.getClassLoader(),
                    new Class<?>[] {type},
                    (proxy, method, args) ->
                            method.getName().equals("close") ? null : handler.apply(method.getName(), args)));
        }

        private Object connection(String name, Object[] args) {
            return switch (name) {
                case "getMetaData" ->
                    jdbc(DatabaseMetaData.class, (method, ignored) -> switch (method) {
                        case "getDriverName" -> "PostgreSQL JDBC Driver";
                        case "getDatabaseProductName" -> "PostgreSQL";
                        default -> throw new AssertionError(method);
                    });
                case "setAutoCommit", "setTransactionIsolation" -> null;
                case "commit", "rollback" -> {
                    transactions.add(name);
                    yield null;
                }
                case "createStatement" ->
                    jdbc(java.sql.Statement.class, (method, ignored) -> {
                        if (!method.equals("executeQuery")) throw new AssertionError(method);
                        return rows(new Object[][] {{1L}});
                    });
                case "prepareStatement" -> prepare(((String) args[0]).strip());
                default -> throw new AssertionError(name);
            };
        }

        private static ResultSet rows(Object[][] values) {
            var index = new AtomicInteger(-1);
            return jdbc(ResultSet.class, (name, args) -> switch (name) {
                case "next" -> index.incrementAndGet() < values.length;
                case "getLong", "getBigDecimal", "getString" -> values[index.get()][(int) args[0] - 1];
                default -> throw new AssertionError(name);
            });
        }

        private PreparedStatement prepare(String sql) {
            var values = new ArrayList<Object>();
            var result = new AtomicInteger();
            return jdbc(PreparedStatement.class, (name, args) -> {
                if (name.startsWith("set")) {
                    assertThat(args[0]).isEqualTo(values.size() + 1);
                    values.add(args[1]);
                    return null;
                }
                assertThat(sql.chars().filter(ch -> ch == '?').count()).isEqualTo(values.size());
                return switch (name) {
                    case "execute" -> {
                        assertThat(sql)
                                .containsSubsequence(
                                        "ORDER BY id FOR SHARE",
                                        "ORDER BY b.team_id FOR UPDATE",
                                        "SELECT DISTINCT team_id,scope_kind");
                        locks.addAll(values);
                        yield resultCount > 0;
                    }
                    case "getMoreResults" -> result.incrementAndGet() < resultCount;
                    case "getResultSet" -> rows(new Object[][][] {teams, policies, scopes}[result.get()]);
                    case "executeQuery" -> {
                        if (sql.contains("UPDATE clever_llm_quota ")) {
                            writes.add("quota");
                            yield rows(new Object[][] {});
                        }
                        if (sql.startsWith("SELECT COALESCE"))
                            yield rows(new Object[][] {{BigDecimal.TEN, BigDecimal.ONE, 0L, 0L}});
                        assertThat(sql)
                                .contains("UPDATE clever_llm_budget_balance", "RETURNING b.team_id,b.scope_kind");
                        for (int i = 0; i < values.size(); i += 8) deltas.add(values.subList(i, i + 8));
                        yield rows(new Object[][] {{"a"}});
                    }
                    case "executeUpdate" -> {
                        if (sql.startsWith("INSERT INTO clever_llm_usage")) {
                            writes.add("usage");
                            yield values.size() / 30;
                        }
                        if (sql.contains("INSERT INTO clever_llm_rate_counter")) {
                            writes.add("rate");
                            yield 1;
                        }
                        if (sql.startsWith("INSERT INTO clever_llm_spend")) {
                            writes.add("spend");
                            yield values.size() / 13;
                        }
                        if (sql.startsWith("INSERT INTO clever_llm_budget_balance")) rebuilt.addAll(values);
                        else if (!sql.startsWith("UPDATE clever_llm_team_budget")
                                && !sql.startsWith("INSERT INTO clever_llm_route_explanation"))
                            throw new AssertionError(sql);
                        yield 1;
                    }
                    default -> throw new AssertionError(name);
                };
            });
        }
    }

    @Test
    void onlyFinalProviderTokenChargesCanBypassPerAttemptSettlement() {
        var price = new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "native", true, 0);
        var base = attempt(model, price, 10, 1);
        assertThat(JdbcLlmUsageStore.batchable(base)).isTrue();
        assertThat(JdbcLlmUsageStore.batchable(new LlmUsageEvent.LegacyExplanationFinished(
                        "team", "id", LlmUsageStore.GuardedStreamOutcome.COMPLETED)))
                .isFalse();
        for (var reason : Exclusion.values())
            assertThat(JdbcLlmUsageStore.batchable(excluded(base, reason)))
                    .as(reason.name())
                    .isEqualTo(reason == Exclusion.QUOTA || reason == Exclusion.RATE);
    }

    private enum Exclusion {
        AUDIO,
        COUNT,
        PASSTHROUGH,
        NO_PRICE,
        UNPRICED,
        QUOTA,
        RATE,
        FAILURE,
        NO_COUNTS,
        NEGATIVE_TOTAL,
        INPUT,
        OUTPUT,
        CACHE_NEGATIVE,
        CACHE_EXCESS,
        ESTIMATE,
        DURATION,
        PLATFORM,
        REFUND
    }

    private static LlmUsageEvent.AttemptCompleted excluded(LlmUsageEvent.AttemptCompleted base, Exclusion reason) {
        var model = reason == Exclusion.PLATFORM
                ? new LlmRegistry.Model("model", LlmRegistry.PLATFORM, "chat", "provider", "native", true, 0)
                : base.model();
        var route = reason == Exclusion.PASSTHROUGH
                ? new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.PASSTHROUGH, 1, 10, null, false, null, false)
                : null;
        var pricing =
                switch (reason) {
                    case NO_PRICE -> null;
                    case UNPRICED -> new LlmSpendStore.Pricing(0, null);
                    default -> base.pricing();
                };
        var counts =
                switch (reason) {
                    case NO_COUNTS -> null;
                    case NEGATIVE_TOTAL -> new LlmUsageStore.Counts(0, 0, null, -1);
                    case INPUT -> new LlmUsageStore.Counts(-1, 1, null, 0);
                    case OUTPUT -> new LlmUsageStore.Counts(1, -1, null, 0);
                    case CACHE_NEGATIVE -> new LlmUsageStore.Counts(5, 5, -1L, 10);
                    case CACHE_EXCESS -> new LlmUsageStore.Counts(5, 5, 6L, 10);
                    case ESTIMATE -> new LlmUsageStore.Counts(5, 5, null, 10, null, true);
                    default -> base.counts();
                };
        return new LlmUsageEvent.AttemptCompleted(
                base.key(),
                "token",
                model,
                false,
                10,
                10,
                reason == Exclusion.COUNT,
                route,
                null,
                pricing,
                reason == Exclusion.QUOTA ? List.of(LlmQuotaStore.Scope.MODEL) : List.of(),
                reason == Exclusion.RATE
                        ? List.of(new JdbcLlmQuotaSnapshot.DeferredRate(
                                "p", 1, "b", icu.funkye.clever.llm.LlmQuotaPolicy.Window.MINUTE, 1))
                        : List.of(),
                reason == Exclusion.FAILURE ? PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR : SUCCESS,
                counts,
                reason == Exclusion.DURATION ? 1L : null,
                1,
                null,
                reason == Exclusion.REFUND,
                reason == Exclusion.AUDIO);
    }
}
