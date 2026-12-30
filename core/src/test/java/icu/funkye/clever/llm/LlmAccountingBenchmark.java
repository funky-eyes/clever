package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt in with -Dtest=LlmAccountingBenchmark and a disposable CLEVER_TEST_POSTGRES_URL. */
class LlmAccountingBenchmark {
    private static final int WORKERS = Integer.getInteger("accounting.workers", 8);
    private static final int REQUESTS = Integer.getInteger("accounting.requests", 1024);
    private static final LlmUsageStore.Counts USAGE = new LlmUsageStore.Counts(3, 2, null, 5);

    @Test
    void compareAccountingModes() throws Exception {
        assertThat(WORKERS).isBetween(1, 64);
        assertThat(REQUESTS).isPositive();
        assertThat(REQUESTS % WORKERS).isZero();
        String application = "accounting-" + UUID.randomUUID();
        try (var first = pool(application);
                var second = pool(application)) {
            new JdbcSchemaMigrator(first, StandardDatabaseDialect.POSTGRESQL).migrate();
            for (boolean shared : List.of(false, true)) {
                for (boolean database : List.of(false, true)) {
                    var left = new JdbcLlmUsageStore(first);
                    var right = new JdbcLlmUsageStore(second);
                    try (var pricesA = new LlmPriceSnapshot(left);
                            var pricesB = new LlmPriceSnapshot(right);
                            var queueA = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                            var queueB = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                            var storeA = store(database, left, queueA, pricesA);
                            var storeB = store(database, right, queueB, pricesB)) {
                        var stores = List.<LlmUsageStore>of(storeA, storeB);
                        var queues = List.of(queueA, queueB);
                        exercise(first, application, stores, queues, shared, WORKERS * Math.ceilDiv(128, WORKERS));
                        var result = exercise(first, application, stores, queues, shared, REQUESTS);
                        System.out.printf(
                                Locale.ROOT,
                                "accounting mode=%s workers=%d teams=%d n=%d admission_us_p50_p95_p99=%s finish_us_p50_p95_p99=%s "
                                        + "foreground_rps=%.1f drained_rps=%.1f lock_waiters_total=%d samples=%d "
                                        + "errors=0 settled=%d tokens=%d held=0 uncertain=0%n",
                                database ? "database" : "memory",
                                WORKERS,
                                shared ? 1 : WORKERS,
                                REQUESTS,
                                distribution(result.admission),
                                distribution(result.finish),
                                REQUESTS * 1e9 / result.foreground,
                                REQUESTS * 1e9 / result.drained,
                                result.waiters,
                                result.samples,
                                REQUESTS,
                                REQUESTS * USAGE.total());
                    }
                }
            }
        }
    }

    private static HikariDataSource pool(String application) {
        String url = System.getenv("CLEVER_TEST_POSTGRES_URL");
        assertThat(url).startsWith("jdbc:postgresql:");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv("CLEVER_TEST_POSTGRES_USER"));
        config.setPassword(System.getenv("CLEVER_TEST_POSTGRES_PASSWORD"));
        config.addDataSourceProperty("ApplicationName", application);
        config.setMaximumPoolSize(Math.max(8, Math.ceilDiv(WORKERS, 2) + 1));
        return new HikariDataSource(config);
    }

    private static LlmAsyncUsageStore store(
            boolean database, JdbcLlmUsageStore durable, LlmUsageWriteQueue queue, LlmPriceSnapshot prices) {
        return database
                ? LlmAsyncUsageStore.database(durable, queue, prices)
                : new LlmAsyncUsageStore(durable, queue, prices);
    }

    private record Account(LlmRegistry.Model model, LlmRoutingSignal.Attempt route) {}

    private static Account account(HikariDataSource db) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("bench-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        var provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "wire", true, 1);
        registry.createModel(model);
        var spend = new JdbcLlmUsageStore(db).spend();
        var usd = LlmSpendStore.Currency.USD;
        var price = spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var budget = spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.valueOf(100000)));
        var limits = new LlmQuotaStore.Limits(null, null, 1_000_000L, 10_000_000L);
        var policy = new JdbcLlmQuotaStore(db).replace(team, LlmQuotaStore.Scope.MODEL, model.id(), 0, limits);
        var key = new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, model.id());
        var window =
                new JdbcLlmQuotaSnapshot.Window(policy.version(), limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, price.version(), null, price)
                .withQuotas(new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of()))
                .withBudgets(new JdbcLlmBudgetSnapshot(Map.of(team, budget), Map.of(), Map.of()));
        return new Account(model, route);
    }

    private record Result(long[] admission, long[] finish, long foreground, long drained, int waiters, int samples) {}

    private static Result exercise(
            HikariDataSource db,
            String application,
            List<LlmUsageStore> stores,
            List<LlmUsageWriteQueue> queues,
            boolean shared,
            int count)
            throws Exception {
        var accounts = new ArrayList<Account>();
        for (int i = 0; i < (shared ? 1 : WORKERS); i++) accounts.add(account(db));
        var admission = new long[count];
        var finish = new long[count];
        var ready = new CountDownLatch(WORKERS);
        var start = new CountDownLatch(1);
        var workers = new ArrayList<Future<Long>>();
        try (var connection = db.getConnection();
                var locks = connection.prepareStatement(
                        """
                        SELECT count(*) FROM pg_stat_activity
                        WHERE application_name = ? AND wait_event_type = 'Lock'
                        """);
                var executor = Executors.newFixedThreadPool(WORKERS)) {
            locks.setString(1, application);
            for (int i = 0; i < WORKERS; i++) {
                int worker = i;
                var account = accounts.get(i % accounts.size());
                var store = stores.get(i % stores.size());
                workers.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out");
                    for (int index = worker; index < count; index += WORKERS) {
                        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                        long before = System.nanoTime();
                        var decision = store.beginRoutedAdmission(
                                key,
                                "caller",
                                account.model,
                                false,
                                System.currentTimeMillis(),
                                60000,
                                false,
                                account.route,
                                null);
                        long admitted = System.nanoTime();
                        if (!decision.admitted()) throw new IllegalStateException("Admission refused: " + decision);
                        if (!store.finish(key, LlmStreamOutcome.SUCCESS, USAGE, 1, null)) {
                            throw new IllegalStateException("Completion refused: " + key);
                        }
                        admission[index] = admitted - before;
                        finish[index] = System.nanoTime() - admitted;
                    }
                    return System.nanoTime();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            int samples = 0;
            int waiters = 0;
            long begin = System.nanoTime();
            start.countDown();
            while (workers.stream().anyMatch(worker -> !worker.isDone())
                    || queues.stream().anyMatch(queue -> queue.queued() != 0)) {
                if (System.nanoTime() - begin > TimeUnit.MINUTES.toNanos(2)) {
                    throw new IllegalStateException("Workload did not drain");
                }
                try (var rows = locks.executeQuery()) {
                    rows.next();
                    waiters += rows.getInt(1);
                    samples++;
                }
                Thread.sleep(5);
            }
            long drained = System.nanoTime() - begin;
            long foreground = 0;
            for (var worker : workers) foreground = Math.max(foreground, worker.get() - begin);
            for (var account : accounts) reconcile(db, account.model, count / accounts.size());
            return new Result(admission, finish, foreground, drained, waiters, samples);
        }
    }

    private static void reconcile(HikariDataSource db, LlmRegistry.Model model, int count) throws Exception {
        var durable = new JdbcLlmUsageStore(db);
        var ledger = durable.aggregate(model.teamId(), null, null);
        assertThat(ledger.requests()).isEqualTo(count);
        assertThat(ledger.attempts()).isEqualTo(count);
        assertThat(ledger.succeeded()).isEqualTo(count);
        assertThat(ledger.reported()).isEqualTo(count);
        assertThat(ledger.pending()).isZero();
        var tokens = BigDecimal.valueOf(count * USAGE.total());
        assertThat(ledger.total()).isEqualByComparingTo(tokens);
        var spend = durable.spend().totals(model.teamId(), null, null, null);
        assertThat(spend).hasSize(1);
        assertThat(spend.getFirst().estimated()).isEqualByComparingTo(tokens.movePointLeft(6));
        assertThat(spend.getFirst().held()).isZero();
        assertThat(spend.getFirst().uncertain()).isZero();
        try (var connection = db.getConnection();
                var quota = connection.prepareStatement(
                        """
                        SELECT day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?
                        """)) {
            quota.setString(1, model.teamId());
            quota.setString(2, model.id());
            try (var rows = quota.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBigDecimal(1)).isEqualByComparingTo(tokens);
            }
        }
    }

    private static String distribution(long[] ns) {
        Arrays.sort(ns);
        return String.format(
                Locale.ROOT,
                "%.1f/%.1f/%.1f",
                ns[(int) Math.ceil(ns.length * .50) - 1] / 1000.0,
                ns[(int) Math.ceil(ns.length * .95) - 1] / 1000.0,
                ns[(int) Math.ceil(ns.length * .99) - 1] / 1000.0);
    }
}
