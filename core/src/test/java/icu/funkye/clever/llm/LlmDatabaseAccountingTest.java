package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.*;

class LlmDatabaseAccountingTest {
    private static final Map<String, String> DATABASE = Map.of("CLEVER_LLM_ACCOUNTING_MODE", "database");
    private static final PlatformRuntimeMetrics METRICS = PlatformRuntimeMetrics.disabled();
    private static final LlmUsageStore.Counts FIVE = new LlmUsageStore.Counts(3, 2, null, 5);

    private static LlmUsageStore.Key key() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }

    private static LlmRegistry.Model model(HikariDataSource db) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("shared-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        var provider = key().requestId();
        registry.createProvider(
                new LlmRegistry.Provider(provider, team, "shared", "https://example.org", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(key().requestId(), team, "shared", provider, "upstream", true, 0);
        registry.createModel(model);
        return model;
    }

    private static LlmRoutingSignal.Attempt route(LlmRegistry.Model model, long now, long rpm) {
        var caller = new JdbcLlmQuotaSnapshot.Key(model.teamId(), LlmQuotaStore.Scope.CALLER, "caller");
        // Deliberately stale shared counters. Only the local RPM policy should be consulted here.
        var window = new JdbcLlmQuotaSnapshot.Window(
                1,
                new LlmQuotaStore.Limits(rpm, null, 1L, 1L),
                now / 60000,
                now / 86400000,
                100,
                BigDecimal.TEN,
                BigDecimal.TEN);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(caller, window), Map.of(), Map.of());
        return new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, true)
                .withQuotas(snapshot);
    }

    private static LlmUsageStore.Admission admit(
            LlmAsyncUsageStore gateway, LlmUsageStore.Key key, LlmRegistry.Model model, long now, long rpm) {
        return gateway.beginRoutedAdmission(key, "caller", model, true, now, 1, false, route(model, now, rpm), null);
    }

    // Run through the existing H2, PostgreSQL and MySQL quota contract with two separate connection pools.
    static void sharedAdmission(HikariDataSource db, HikariDataSource replica) throws Exception {
        var model = model(db);
        var team = model.teamId();
        var quotas = new JdbcLlmQuotaStore(db);
        var scope = LlmQuotaStore.Scope.MODEL;
        quotas.replace(team, scope, model.id(), 0, new LlmQuotaStore.Limits(1L, null, null, 1L));
        var first = new JdbcLlmUsageStore(db);
        var second = new JdbcLlmUsageStore(replica);
        long now = System.currentTimeMillis();
        try (var qa = new LlmUsageWriteQueue(METRICS);
                var qb = new LlmUsageWriteQueue(METRICS);
                var pa = new LlmPriceSnapshot(first);
                var pb = new LlmPriceSnapshot(second);
                var a = LlmAsyncUsageStore.configured(first, qa, pa, DATABASE, "db", METRICS);
                var b = LlmAsyncUsageStore.configured(second, qb, pb, DATABASE, "db", METRICS);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            verifyLocalRateRowDoesNotBlockPostgres(db, b, pool, now);
            var barrier = new CyclicBarrier(2);
            var winners = new ConcurrentHashMap<LlmUsageStore.Key, LlmAsyncUsageStore>();
            var results = new ArrayList<Future<?>>();
            for (var node : List.of(a, b))
                results.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    var key = key();
                    try {
                        assertThat(admit(node, key, model, now, 1).admitted()).isTrue();
                        winners.put(key, node);
                    } catch (LlmQuotaStore.Exceeded denial) {
                        assertThat(denial.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS);
                    }
                    return null;
                }));
            for (var f : results) f.get(15, TimeUnit.SECONDS);
            assertThat(winners).hasSize(1);
            var winner = winners.entrySet().iterator().next();
            var active = winner.getValue();
            var peer = active == a ? b : a;
            assertThat(second.aggregate(team, null, model.id()).pending()).isOne();
            assertThat(active.finish(winner.getKey(), SUCCESS, FIVE, 100, null)).isTrue();
            assertThat(active.finish(winner.getKey(), SUCCESS, FIVE, 100, null)).isFalse();
            assertThat(second.finish(winner.getKey(), SUCCESS, FIVE, 100, null)).isFalse();
            assertThat(second.aggregate(team, null, model.id()).total()).isEqualByComparingTo("5");
            quotas.replace(team, scope, model.id(), 1, new LlmQuotaStore.Limits(1L, null, null, 5L));
            assertThatThrownBy(() -> admit(peer, key(), model, now, 1))
                    .isInstanceOfSatisfying(
                            LlmQuotaStore.Exceeded.class,
                            e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS));
            quotas.replace(team, scope, model.id(), 2, new LlmQuotaStore.Limits(1L, null, null, 10L));
            // Previous failed attempts and a duplicate must release local capacity.
            assertThat(admit(peer, winner.getKey(), model, now, 1).admitted()).isFalse();
            var next = key();
            assertThat(admit(peer, next, model, now, 1).requests().remaining()).isZero();
            assertThat(peer.finish(next, SUCCESS, FIVE, 100, null)).isTrue();
            assertThatThrownBy(() -> admit(active, key(), model, now, 1))
                    .isInstanceOfSatisfying(
                            LlmQuotaStore.Exceeded.class,
                            e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.RPM));
            assertThat(first.aggregate(team, null, model.id()).total()).isEqualByComparingTo("10");

            // No budget in either snapshot. A database hold must still block the peer, even past the route lease.
            var paid = model(db);
            var usd = LlmSpendStore.Currency.USD;
            var rate = BigDecimal.valueOf(1_000_000);
            var price = new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.valueOf(5));
            first.spend().replacePricing(paid.providerId(), paid.providerModel(), 0, price);
            first.spend().replaceBudget(paid.teamId(), new LlmSpendStore.Budget(0, usd, BigDecimal.valueOf(5)));
            quotas.replace(paid.teamId(), scope, paid.id(), 0, new LlmQuotaStore.Limits(null, null, null, 10L));
            var stream = key();
            assertThat(admit(a, stream, paid, now, 1).admitted()).isTrue();
            Thread.sleep(10);
            assertThat(second.spend().budget(paid.teamId()).totals().charged()).isEqualByComparingTo("5");
            assertThatThrownBy(() -> admit(b, key(), paid, now, 1)).isInstanceOf(LlmSpendStore.Exceeded.class);
            first.spend()
                    .replacePricing(
                            paid.providerId(),
                            paid.providerModel(),
                            1,
                            new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.valueOf(5)));
            assertThat(a.finish(stream, SUCCESS, FIVE, 100, null)).isTrue();
            assertThat(second.spend().budget(paid.teamId()).totals().estimated())
                    .isEqualByComparingTo("5");
            assertThatThrownBy(() -> admit(b, key(), paid, now, 1)).isInstanceOf(LlmSpendStore.Exceeded.class);
            // A refused budget must not leak token reservations or local RPM.
            first.spend().replaceBudget(paid.teamId(), new LlmSpendStore.Budget(1, usd, BigDecimal.TEN));
            quotas.replace(paid.teamId(), scope, paid.id(), 1, new LlmQuotaStore.Limits(null, null, null, 6L));
            var last = key();
            assertThat(admit(b, last, paid, now, 1).admitted()).isTrue();
            assertThat(b.finish(last, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 100, null))
                    .isTrue();
            assertThat(first.aggregate(paid.teamId(), null, paid.id()).attempts())
                    .isEqualTo(2);
            assertThat(qa.queued() + qb.queued()).isZero();
        }
    }

    private static void verifyLocalRateRowDoesNotBlockPostgres(
            HikariDataSource db, LlmAsyncUsageStore peer, ExecutorService pool, long now) throws Exception {
        try (var c = db.getConnection()) {
            if (!"PostgreSQL".equals(c.getMetaData().getDatabaseProductName())) return;
            var model = model(db);
            new JdbcLlmQuotaStore(db)
                    .replace(
                            model.teamId(),
                            LlmQuotaStore.Scope.MODEL,
                            model.id(),
                            0,
                            new LlmQuotaStore.Limits(1L, 1L, null, null));
            c.setAutoCommit(false);
            try (var lock = c.prepareStatement(
                    "SELECT target_id FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=? FOR UPDATE")) {
                lock.setString(1, model.teamId());
                lock.setString(2, model.id());
                try (var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
                var key = key();
                var admission = pool.submit(() -> admit(peer, key, model, now, 1));
                assertThat(admission.get(5, TimeUnit.SECONDS).admitted()).isTrue();
                assertThat(peer.finish(key, SUCCESS, FIVE, 100, null)).isTrue();
            } finally {
                c.rollback();
            }
        }
    }

    @Test
    void outageRefusesAdmissionAndReplaysOnlySettlementAfterRestart(@TempDir Path directory) throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var settings = new HashMap<>(DATABASE);
        settings.put(
                "CLEVER_LLM_USAGE_JOURNAL_DIR",
                directory.toRealPath().resolve("journal").toString());
        settings.put("CLEVER_LLM_USAGE_JOURNAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
        settings.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "1");
        try (var peer = new HikariDataSource(config);
                var interrupted = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(peer, StandardDatabaseDialect.H2).migrate();
            var model = model(peer);
            var store = new JdbcLlmUsageStore(interrupted);
            var quota = new JdbcLlmQuotaStore(peer);
            quota.replace(
                    model.teamId(),
                    LlmQuotaStore.Scope.MODEL,
                    model.id(),
                    0,
                    new LlmQuotaStore.Limits(null, null, null, 6L));
            var k = key();
            long now = System.currentTimeMillis();
            try (var q = new LlmUsageWriteQueue(METRICS);
                    var prices = new LlmPriceSnapshot(store);
                    var node = LlmAsyncUsageStore.configured(store, q, prices, settings, "db", METRICS)) {
                assertThat(admit(node, k, model, now, 5).admitted()).isTrue();
                interrupted.close();
                assertThat(node.finish(k, SUCCESS, FIVE, 1, null)).isFalse();
                assertThatThrownBy(() -> admit(node, key(), model, now, 5))
                        .isInstanceOf(LlmBillingHealth.Unverified.class);
            }
            var restored = new JdbcLlmUsageStore(peer);
            assertThat(restored.aggregate(model.teamId(), null, model.id()).pending())
                    .isOne();
            try (var q = new LlmUsageWriteQueue(METRICS);
                    var prices = new LlmPriceSnapshot(restored);
                    var node = LlmAsyncUsageStore.configured(restored, q, prices, settings, "db", METRICS)) {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < end) {
                    try (var entries = java.nio.file.Files.list(directory.resolve("journal"))) {
                        if (restored.isSettled(k)
                                && entries.noneMatch(entry -> entry.toString().endsWith(".usage"))) break;
                    }
                    Thread.sleep(10);
                }
                assertThat(restored.aggregate(model.teamId(), null, model.id()).total())
                        .isEqualByComparingTo("5");
                var last = key();
                assertThat(admit(node, last, model, now, 5).admitted()).isTrue();
                assertThat(node.finish(last, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                        .isTrue();
                assertThatThrownBy(() -> admit(node, key(), model, now, 5)).isInstanceOf(LlmQuotaStore.Exceeded.class);
            }
        }
    }
}
