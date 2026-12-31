package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;

import static icu.funkye.clever.llm.LlmQuotaStore.Scope.*;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmQuotaContractTest {
    @Test
    void h2() throws Exception {
        contract(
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

    @Test
    void legacyCallerQuota() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;IGNORECASE=TRUE");
        cfg.setUsername("sa");
        cfg.setPassword("");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            String team = new JdbcIdentityStore(db)
                    .createTeam("legacy-quota-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String jti = "a123";
            new JdbcApiTokenStore(db)
                    .create(new ApiTokenRecord(
                            jti, "test", jti, Set.of("llm.invoke"), Set.of(team), false, 1, Long.MAX_VALUE, null));
            var quotas = new JdbcLlmQuotaStore(db);
            var saved = quotas.replace(team, CALLER, jti, 0, new LlmQuotaStore.Limits(null, null, null, null));
            // A legacy case-insensitive store may have persisted the caller key with different case.
            try (var c = db.getConnection();
                    var legacy = c.prepareStatement(
                            "UPDATE clever_llm_quota SET target_id='A123',caller_fk='A123' WHERE target_id='a123'")) {
                assertThat(legacy.executeUpdate()).isOne();
            }
            assertThatThrownBy(() -> quotas.get(team, CALLER, "A123")).isInstanceOf(NoSuchElementException.class);
            assertThat(quotas.get(team, CALLER, jti)).isEqualTo(saved);
            assertThat(quotas.replace(team, CALLER, jti, 1, new LlmQuotaStore.Limits(null, null, null, null))
                            .version())
                    .isEqualTo(2);
        }
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        contract(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static LlmUsageStore.Key key() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }

    private static boolean admit(LlmUsageStore store, LlmUsageStore.Key key, String caller, LlmRegistry.Model model)
            throws Exception {
        try {
            return store.begin(key, caller, model, false, 0, 10_000);
        } catch (LlmQuotaStore.Exceeded denied) {
            return false;
        }
    }

    private void contract(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var cfg = new HikariConfig();
        cfg.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        cfg.setMaximumPoolSize(3);
        try (var db = new HikariDataSource(cfg);
                var replica = new HikariDataSource(cfg);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            var identities = new JdbcIdentityStore(db);
            String team = identities
                    .createTeam("quota-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String other = identities
                    .createTeam("quota-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            var p = new LlmRegistry.Provider(
                    key().requestId(), team, "up", "https://example.org", "openai", true, false, 0);
            registry.createProvider(p, null);
            var m = new LlmRegistry.Model(key().requestId(), team, "chat", p.id(), "upstream", true, 0);
            registry.createModel(m);
            String suffix = key().requestId().substring(1);
            String caller = "a" + suffix;
            new JdbcApiTokenStore(db)
                    .create(new ApiTokenRecord(
                            caller,
                            "test",
                            caller,
                            Set.of("llm.invoke"),
                            Set.of(team),
                            false,
                            1,
                            Long.MAX_VALUE,
                            null));
            var quotas = new JdbcLlmQuotaStore(db);
            var a = new JdbcLlmUsageStore(db);
            var b = new JdbcLlmUsageStore(replica);
            var unlimited = new LlmQuotaStore.Limits(null, null, null, null);
            // A target quota spans aliases sharing the same provider credential on either replica.
            var secondAlias =
                    new LlmRegistry.Model(key().requestId(), team, "shared-provider", p.id(), "other", true, 0);
            registry.createModel(secondAlias);
            assertThatThrownBy(() -> quotas.replace(other, TARGET, p.id(), 0, unlimited))
                    .isInstanceOf(NoSuchElementException.class);
            quotas.replace(team, TARGET, p.id(), 0, new LlmQuotaStore.Limits(null, 1L, null, 5L));
            var targetKey = key();
            assertThat(a.begin(targetKey, caller, secondAlias, true, 0)).isTrue();
            assertThatThrownBy(() -> b.begin(key(), caller, m, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.targetOnly())
                            .isTrue());
            assertThat(b.finish(targetKey, SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5), 100, null))
                    .isTrue();
            assertThatThrownBy(() -> a.begin(key(), caller, m, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isPositive());
            assertThat(b.aggregate(team, null, secondAlias.id(), p.id()).attempts())
                    .isOne();
            quotas.replace(team, TARGET, p.id(), 1, unlimited);
            assertThat(quotas.get(team, CALLER, caller).version()).isZero();
            assertThatThrownBy(() -> quotas.replace(other, CALLER, caller, 0, unlimited))
                    .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> quotas.replace(other, MODEL, m.id(), 0, unlimited))
                    .isInstanceOf(NoSuchElementException.class);
            // Caller IDs are case-sensitive: an alias that differs only in case must not resolve to this caller.
            String wrongAlias = "A" + suffix;
            assertThatThrownBy(() -> quotas.get(team, CALLER, wrongAlias)).isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> quotas.replace(team, CALLER, wrongAlias, 0, unlimited))
                    .isInstanceOf(NoSuchElementException.class);
            var savedCallerPolicy =
                    quotas.replace(team, CALLER, caller, 0, new LlmQuotaStore.Limits(null, null, null, 1L));
            assertThatThrownBy(() -> quotas.get(team, CALLER, wrongAlias)).isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> quotas.replace(team, CALLER, wrongAlias, 1, unlimited))
                    .isInstanceOf(NoSuchElementException.class);
            assertThat(quotas.get(team, CALLER, caller)).isEqualTo(savedCallerPolicy);
            quotas.replace(team, MODEL, m.id(), 0, new LlmQuotaStore.Limits(null, 1L, null, null));
            assertThatThrownBy(() -> quotas.replace(team, CALLER, caller, 0, unlimited))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            var k1 = key();
            var k2 = key();
            var gate = new CountDownLatch(1);
            var first = workers.submit(() -> {
                gate.await();
                return admit(a, k1, caller, m);
            });
            var second = workers.submit(() -> {
                gate.await();
                return admit(b, k2, caller, m);
            });
            gate.countDown();
            boolean won = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isNotEqualTo(won);
            var winner = won ? k1 : k2;
            assertThat(b.aggregate(team, null, m.id()).attempts()).isOne();
            assertThat(b.begin(winner, caller, m, true, 0)).isFalse();
            assertThat(b.finish(winner, SUCCESS, new LlmUsageStore.Counts(0, 0, null, 0), 100, null))
                    .isTrue();
            var next = key();
            assertThat(a.begin(next, caller, m, false, 0)).isTrue();
            var reported = new LlmUsageStore.Counts(4, 3, 2L, 7);
            assertThat(a.finish(next, SUCCESS, reported, 100, null)).isTrue();
            assertThat(b.finish(next, SUCCESS, reported, 100, null)).isFalse();
            // Total is 7 with no duplicate charge. Both limits can be edited within the same window.
            quotas.replace(team, CALLER, caller, 1, new LlmQuotaStore.Limits(null, null, null, 8L));
            var missing = key();
            assertThat(b.begin(missing, caller, m, true, 0)).isTrue();
            assertThat(b.finish(missing, CLIENT_CLOSED, null, 100, null)).isTrue();
            assertThatThrownBy(() -> a.begin(key(), caller, m, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isBetween(1L, 86400L));
            quotas.replace(team, CALLER, caller, 2, unlimited);
            var expired = key();
            assertThat(a.begin(expired, caller, m, true, 0, 1)).isTrue();
            Thread.sleep(15);
            var live = key();
            assertThat(b.begin(live, caller, m, true, 0, 10_000)).isTrue();
            assertThatThrownBy(() -> a.begin(key(), caller, m, true, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isZero());
            // Move both the retained attempt and its counters to an earlier window and admit again.
            try (var c = db.getConnection();
                    var adjust = c.prepareStatement("UPDATE clever_llm_usage SET started_ms=1 WHERE request_id=?");
                    var rollover = c.prepareStatement(
                            "UPDATE clever_llm_quota SET minute_slot=0,day_slot=0 WHERE team_id=?")) {
                adjust.setString(1, expired.requestId());
                adjust.executeUpdate();
                rollover.setString(1, team);
                rollover.executeUpdate();
            }
            assertThat(a.finish(live, TIMEOUT, null, 100, null)).isTrue();
            quotas.replace(team, MODEL, m.id(), 1, new LlmQuotaStore.Limits(null, null, 2L, 3L));
            var fresh = key();
            assertThat(a.begin(fresh, caller, m, true, 0)).isTrue();
            assertThat(a.finish(expired, UPSTREAM_ERROR, reported, 100, null)).isTrue();
            assertThat(b.finish(fresh, SUCCESS, null, 100, null)).isTrue();
            var last = key();
            assertThat(b.begin(last, caller, m, false, 0)).isTrue();
            assertThat(b.finish(last, SUCCESS, null, 100, null)).isTrue();
            try (var c = db.getConnection();
                    var s = c.prepareStatement(
                            "SELECT day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL'")) {
                s.setString(1, team);
                try (var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getBigDecimal(1)).isEqualByComparingTo("2");
                }
            }
            quotas.replace(team, MODEL, m.id(), 2, new LlmQuotaStore.Limits(null, null, 1L, null));
            assertMinuteLimit(a, caller, m, false);
            quotas.replace(team, MODEL, m.id(), 3, new LlmQuotaStore.Limits(1L, null, null, null));
            assertMinuteLimit(b, caller, m, false);

            // A model refusal must not spend the caller's last daily unit.
            quotas.replace(team, MODEL, m.id(), 4, new LlmQuotaStore.Limits(null, 1L, null, null));
            var held = key();
            assertThat(b.begin(held, caller, m, true, 0)).isTrue();
            quotas.replace(team, CALLER, caller, 3, new LlmQuotaStore.Limits(null, null, null, 1L));
            assertThatThrownBy(() -> a.begin(key(), caller, m, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isZero());
            assertThat(a.finish(held, CLIENT_CLOSED, null, 100, null)).isTrue();
            var finalSlot = key();
            assertThat(b.begin(finalSlot, caller, m, false, 0)).isTrue();
            assertThat(b.finish(finalSlot, SUCCESS, null, 100, null)).isTrue();
            assertThatThrownBy(() -> a.begin(key(), caller, m, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isPositive());

            // Token counting may run at an exhausted inference budget while still sharing request and lease gates.
            var beforeCount = a.aggregate(team, caller, m.id());
            var count = key();
            assertThat(a.beginCount(count, caller, m, 0, 10_000)).isTrue();
            assertThatThrownBy(() -> b.beginCount(key(), caller, m, 0, 10_000))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.retryAfter())
                            .isZero());
            assertThat(b.finish(count, SUCCESS, null, 100, null)).isTrue();
            var afterCount = b.aggregate(team, caller, m.id());
            assertThat(afterCount.requests()).isEqualTo(beforeCount.requests() + 1);
            assertThat(afterCount.total()).isEqualByComparingTo(beforeCount.total());
            quotas.replace(team, MODEL, secondAlias.id(), 0, new LlmQuotaStore.Limits(1L, null, null, null));
            assertMinuteLimit(b, caller, secondAlias, true);
            quotas.replace(team, CALLER, caller, 4, unlimited);
            sharedAccounting(db, replica, registry, p, caller, quotas, a, b, workers);
        }
    }

    private static void sharedAccounting(
            HikariDataSource db,
            HikariDataSource replica,
            JdbcLlmRegistry registry,
            LlmRegistry.Provider provider,
            String caller,
            JdbcLlmQuotaStore quotas,
            JdbcLlmUsageStore first,
            JdbcLlmUsageStore second,
            ExecutorService workers)
            throws Exception {
        String team = provider.teamId();
        var model = new LlmRegistry.Model(key().requestId(), team, "shared-ledger", provider.id(), "ledger", true, 0);
        registry.createModel(model);
        var limits = new LlmQuotaStore.Limits(1L, null, null, 1L);
        quotas.replace(team, MODEL, model.id(), 0, limits);
        var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(new JdbcLlmQuotaSnapshot.Key(team, MODEL, model.id()), window), Map.of(), Map.of());
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null, false, null, false)
                .withQuotas(snapshot);
        var metrics = PlatformRuntimeMetrics.disabled();
        try (var queue = new LlmUsageWriteQueue(metrics);
                var prices = new LlmPriceSnapshot(first);
                var a = LlmAsyncUsageStore.database(first, queue, prices);
                var b = LlmAsyncUsageStore.database(second, queue, prices)) {
            var barrier = new CyclicBarrier(2);
            var keys = List.of(key(), key());
            var stores = List.of(a, b);
            long start = System.currentTimeMillis();
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++) {
                var store = stores.get(i);
                var attempt = keys.get(i);
                results.add(workers.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        return store.beginRoutedAdmission(
                                        attempt, caller, model, true, start, 60000, false, route, null)
                                .admitted();
                    } catch (LlmQuotaStore.Exceeded e) {
                        assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS);
                        return false;
                    }
                }));
            }
            boolean won = results.getFirst().get(10, TimeUnit.SECONDS);
            assertThat(results.getLast().get(10, TimeUnit.SECONDS))
                    .as("one shared token, two replicas")
                    .isNotEqualTo(won);
            var winner = won ? a : b;
            var peer = won ? b : a;
            var key = keys.get(won ? 0 : 1);
            assertThat(second.aggregate(team, caller, model.id()).pending()).isOne();
            assertThat(db.getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(replica.getHikariPoolMXBean().getActiveConnections()).isZero();
            var actual = new LlmUsageStore.Counts(4, 1, null, 5);
            assertThat(winner.finish(key, SUCCESS, actual, 100, 50L)).isTrue();
            assertThat(peer.finish(key, SUCCESS, actual, 101, 51L)).isFalse();
            assertThat(second.aggregate(team, caller, model.id()).total()).isEqualByComparingTo("5");
            quotas.replace(team, MODEL, model.id(), 1, new LlmQuotaStore.Limits(1L, null, null, 5L));
            assertThatThrownBy(() ->
                            peer.beginRoutedAdmission(key(), caller, model, false, start, 60000, false, route, null))
                    .isInstanceOfSatisfying(
                            LlmQuotaStore.Exceeded.class,
                            e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS));
            // Only the first replica consumed its local RPM. Refusals on its peer must have rolled back.
            quotas.replace(team, MODEL, model.id(), 2, new LlmQuotaStore.Limits(1L, null, null, 6L));
            assertThatThrownBy(() ->
                            winner.beginRoutedAdmission(key(), caller, model, false, start, 60000, false, route, null))
                    .isInstanceOfSatisfying(
                            LlmQuotaStore.Exceeded.class,
                            e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.RPM));
            var last = key();
            assertThat(peer.beginRoutedAdmission(last, caller, model, true, start, 60000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(peer.finish(last, CLIENT_CLOSED, null, 100, null)).isTrue();
            var result = first.aggregate(team, caller, model.id());
            assertThat(result.incomplete()).isOne();
            assertThat(result.pending()).isZero();
            assertThat(result.attempts()).isEqualTo(2);

            // A peer sees a long-running hold even after the routing lease. A refused hold must also roll back tokens.
            var spend = first.spend();
            var usd = LlmSpendStore.Currency.USD;
            var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            spend.replacePricing(provider.id(), "ledger", 0, price);
            spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
            quotas.replace(team, MODEL, model.id(), 3, new LlmQuotaStore.Limits(null, null, null, 12L));
            var stream = key();
            assertThat(a.begin(stream, caller, model, true, start, 1)).isTrue();
            try (var c = db.getConnection();
                    var statement = c.prepareStatement(
                            "UPDATE clever_llm_spend SET hold_until=admitted_ms WHERE request_id=?")) {
                statement.setString(1, stream.requestId());
                assertThat(statement.executeUpdate()).isOne();
            }
            assertThat(second.spend().budget(team).totals().uncertain()).isEqualByComparingTo("1");
            var denied = key();
            assertThatThrownBy(() -> b.begin(denied, caller, model, false, start))
                    .isInstanceOf(LlmSpendStore.Exceeded.class);
            assertThat(first.aggregate(team, caller, model.id()).pending()).isOne();
            spend.replacePricing(
                    provider.id(),
                    "ledger",
                    1,
                    new LlmSpendStore.Price(usd, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE));
            assertThat(a.finish(stream, SUCCESS, actual, 100, null)).isTrue();
            assertThat(b.finish(stream, SUCCESS, actual, 100, null)).isFalse();
            assertThat(second.spend().budget(team).totals().charged()).isEqualByComparingTo("0.000005");
            spend.replaceBudget(team, new LlmSpendStore.Budget(1, usd, BigDecimal.TEN));
            assertThat(b.begin(denied, caller, model, false, start)).isTrue();
            assertThat(b.finish(denied, CLIENT_CLOSED, null, 100, null)).isTrue();
            assertThat(spend.budget(team).totals().uncertain()).isEqualByComparingTo("1");
            var count = key();
            assertThat(a.beginCount(count, caller, model, start, 1000)).isTrue();
            assertThat(a.finish(count, SUCCESS, null, 100, null)).isTrue();
        }
    }

    private static void assertMinuteLimit(
            LlmUsageStore store, String caller, LlmRegistry.Model model, boolean countOnly) throws Exception {
        // Admission can cross a real UTC minute boundary on any of the three databases.
        for (int i = 0; i < 3; i++) {
            var k = key();
            try {
                assertThat(
                                countOnly
                                        ? store.beginCount(k, caller, model, 0, 10_000)
                                        : store.begin(k, caller, model, false, 0))
                        .isTrue();
                assertThat(store.finish(k, SUCCESS, null, 100, null)).isTrue();
            } catch (LlmQuotaStore.Exceeded denied) {
                assertThat(denied.retryAfter()).isBetween(1L, 60L);
                return;
            }
        }
        fail("Expected a minute quota refusal");
    }
}
