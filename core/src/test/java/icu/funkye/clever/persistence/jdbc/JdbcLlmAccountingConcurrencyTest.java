package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    void callerLookupUsesTheWholeTeamCurrencyWindowToChooseItsPlan() throws Exception {
        var usd = LlmSpendStore.Currency.USD;
        var window = new LlmSpendStore.Window(10, 20);
        var caller = LlmSpendStore.Scope.CALLER;
        try (var c = java.sql.DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
                var s = c.createStatement()) {
            s.execute("CREATE TABLE clever_llm_spend(team_id VARCHAR, currency VARCHAR, admitted_ms BIGINT)");
            s.execute("INSERT INTO clever_llm_spend SELECT 'a','USD',10 FROM SYSTEM_RANGE(1,2048)");
            s.execute("INSERT INTO clever_llm_spend VALUES ('b','USD',10),('a','CNY',10),('a','USD',9),('a','USD',20)");
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "PostgreSQL", caller, "a", usd, window))
                    .isTrue();
            assertThat(JdbcLlmSpendStore.useCallerLookup(
                            c, "PostgreSQL", LlmSpendStore.Scope.PROVIDER, "a", usd, window))
                    .isFalse();
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "MySQL", caller, "a", usd, window))
                    .isFalse();
            s.execute("INSERT INTO clever_llm_spend VALUES ('a','USD',19)");
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "PostgreSQL", caller, "a", usd, window))
                    .isFalse();
        }
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    /** A reservation against the old window must not survive a completed window change. */
    private void policyWindowChangeRacingAnOldRateReservation(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("policy-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var policies = new JdbcLlmQuotaPolicies(db);
        var match = new LlmQuotaPolicy.Match(null, null, null);
        var minute = policies.create(
                team,
                new LlmQuotaPolicy.Definition(
                        "race-" + UUID.randomUUID(),
                        true,
                        match,
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        5,
                        List.of()));
        // Pause immediately before the policy version update.
        var beforeUpdate = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before") && sql.startsWith("UPDATE clever_llm_rate_policy SET version=version+1")) {
                beforeUpdate.countDown();
                await(release);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var replacing = pool.submit(() -> new JdbcLlmQuotaPolicies(wrap(db, hook))
                    .replace(
                            team,
                            minute.id(),
                            minute.version(),
                            new LlmQuotaPolicy.Definition(
                                    minute.definition().name(),
                                    true,
                                    match,
                                    LlmQuotaPolicy.Group.TEAM,
                                    LlmQuotaPolicy.Window.HOUR,
                                    5,
                                    List.of())));
            try {
                assertThat(beforeUpdate.await(5, TimeUnit.SECONDS)).isTrue();
                // The old minute window is reserved on another connection while the change is paused.
                try (var other = db.getConnection()) {
                    other.setAutoCommit(false);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            other,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    minute.id(), minute.version(), team, LlmQuotaPolicy.Window.MINUTE, 2),
                            120_000);
                    other.commit();
                }
                release.countDown();
                assertThat(replacing.get(5, TimeUnit.SECONDS).version()).isOne();
            } finally {
                release.countDown();
            }
        }
        // The reservation made against the old window must not survive the completed change.
        try (var c = db.getConnection();
                var rows = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            rows.setString(1, minute.id());
            rows.setString(2, team);
            try (var r = rows.executeQuery()) {
                assertThat(r.next()).isFalse();
            }
        }
        // A reservation in the new window succeeds from a clean counter.
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            JdbcLlmQuotaPolicies.reserveDeferred(
                    c,
                    new JdbcLlmQuotaSnapshot.DeferredRate(minute.id(), 1, team, LlmQuotaPolicy.Window.HOUR, 1),
                    3_600_000);
            c.commit();
        }
        try (var c = db.getConnection();
                var rows = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            rows.setString(1, minute.id());
            rows.setString(2, team);
            try (var r = rows.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isOne();
                assertThat(r.getLong(2)).isOne();
            }
        }
    }

    /**
     * Independent caller budgets admit in parallel, while callers sharing one budget serialize on it. The first
     * hold is a real uncommitted admission, paused after its spend row is inserted.
     */
    private void checkCallerBudgetAdmission(DataSource db) throws Exception {
        var identity = new JdbcIdentityStore(db);
        String owner = UUID.randomUUID().toString();
        String team = identity.createTeam("budget-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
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
        var spend = new JdbcLlmUsageStore(db).spend();
        var usd = LlmSpendStore.Currency.USD;
        // Each pending attempt holds the whole caller budget until settlement.
        var pricing = spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var first = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "one", provider, "wire", true, 1);
        var second = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "two", provider, "wire", true, 1);
        registry.createModel(first);
        registry.createModel(second);
        String alice = caller(registry, team, owner);
        String bob = caller(registry, team, owner);
        // Keep the same budget day across both held transactions and the ledger-growth checks.
        String zone;
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            zone = LlmSpendStore.Period.DAY.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
        }
        for (String caller : List.of(alice, bob)) {
            spend.replaceScopedBudget(
                    team,
                    LlmSpendStore.Scope.CALLER,
                    caller,
                    new LlmSpendStore.ScopedBudget(
                            0,
                            usd,
                            BigDecimal.ONE,
                            LlmSpendStore.Enforcement.BLOCK,
                            List.of(),
                            LlmSpendStore.Period.DAY,
                            zone));
        }
        var route =
                new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, pricing.version(), null, pricing);
        // No model or team quota exists, so a refusal below can only come from the caller budget.
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("INSERT INTO clever_llm_spend")) {
                held.countDown();
                await(release);
            }
        };
        var pausing = new JdbcLlmUsageStore(wrap(db, hook));
        var plain = new JdbcLlmUsageStore(db);
        var heldKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var bobKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var racingKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var holding = pool.submit(() -> pausing.beginAccounting(
                    heldKey, alice, first, false, System.currentTimeMillis(), 60000, false, route, null));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                // Alice's uncommitted hold must not block Bob, whose budget is independent.
                var admitting = pool.submit(() -> plain.beginAccounting(
                        bobKey, bob, first, false, System.currentTimeMillis(), 60000, false, route, null));
                assertThat(admitting.get(3, TimeUnit.SECONDS).admitted()).isTrue();
                // Check the actual PostgreSQL locks before releasing the first transaction.
                assertAccountingLocks(db, team, alice);
                var refusing = pool.submit(() -> assertThatThrownBy(() -> plain.beginAccounting(
                                racingKey, alice, second, false, System.currentTimeMillis(), 60000, false, route, null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class));
                // Verify the contender has actually reached the locked budget before committing Alice's hold.
                awaitBudgetWait(db, "%clever_llm_scoped_budget%FOR UPDATE%");
                release.countDown();
                assertThat(holding.get(5, TimeUnit.SECONDS).admitted()).isTrue();
                refusing.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        // The refused attempt wrote nothing: its usage and spend rows are both absent.
        assertRows(db, "clever_llm_usage", "request_id", racingKey.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", racingKey.requestId(), 0);
        assertRows(db, "clever_llm_spend", "team_id", team, 2);
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, alice)
                        .totals()
                        .held())
                .isEqualByComparingTo("1");
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, bob)
                        .totals()
                        .held())
                .isEqualByComparingTo("1");

        var updating = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var finishing = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("UPDATE clever_llm_spend SET quote_state=")) {
                updating.countDown();
                await(commit);
            }
        }));
        var counts = new LlmUsageStore.Counts(3, 2, null, 5);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var settling = pool.submit(() -> finishing.finish(heldKey, SUCCESS, counts, 1, null));
            try {
                assertThat(updating.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.submit(() -> plain.finish(bobKey, SUCCESS, counts, 1, null))
                                .get(3, TimeUnit.SECONDS))
                        .isTrue();
                assertAccountingLocks(db, team, alice);
            } finally {
                commit.countDown();
            }
            assertThat(settling.get(5, TimeUnit.SECONDS)).isTrue();
        }
        for (String id : List.of(alice, bob)) {
            var totals =
                    spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, id).totals();
            assertThat(totals.held()).isZero();
            assertThat(totals.estimated()).isEqualByComparingTo("0.000005");
        }
        // No team budget exists yet, so the caller aggregation below takes the scoped path.
        checkColdCallerBudget(db, alice, first, pricing.version(), heldKey.requestId());

        // A first team budget published while an admission waits must be visible to the waiting transaction.
        var publishing = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var writer = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("INSERT INTO clever_llm_team_budget")) {
                publishing.countDown();
                await(publish);
            }
        }));
        String unbudgeted = caller(registry, team, owner);
        var blocked = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writing = pool.submit(() -> writer.spend()
                    .replaceBudget(
                            team,
                            new LlmSpendStore.Budget(0, usd, BigDecimal.ZERO, LlmSpendStore.Period.MONTH, "UTC")));
            try {
                assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
                var waiting = pool.submit(() -> assertThatThrownBy(() -> plain.beginAccounting(
                                blocked,
                                unbudgeted,
                                second,
                                false,
                                System.currentTimeMillis(),
                                60000,
                                false,
                                route,
                                null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class));
                awaitBudgetWait(db, "%clever_team%FOR SHARE%");
                publish.countDown();
                writing.get(5, TimeUnit.SECONDS);
                waiting.get(5, TimeUnit.SECONDS);
            } finally {
                publish.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", blocked.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", blocked.requestId(), 0);
    }

    private static void awaitBudgetWait(DataSource db, String pattern) throws Exception {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                SELECT 1 FROM pg_stat_activity
                WHERE datname=current_database() AND pid<>pg_backend_pid()
                  AND query LIKE ?
                  AND cardinality(pg_blocking_pids(pid))>0
                """)) {
            s.setString(1, pattern);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            do {
                try (var r = s.executeQuery()) {
                    if (r.next()) return;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Admission did not wait on " + pattern);
        }
    }

    // The first executions see a tiny ledger. A reused plan must not read the same spend range for every
    // matching usage row after the ledger grows. Count tuples in this transaction, not elapsed time.
    private static void checkColdCallerBudget(
            DataSource db, String caller, LlmRegistry.Model model, long priceVersion, String settled) throws Exception {
        try (var c = db.getConnection();
                var s = c.createStatement()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                s.execute("SET LOCAL plan_cache_mode = force_generic_plan");
                try (var usage = statement(
                                c,
                                "CREATE TEMP TABLE seed_usage ON COMMIT DROP AS SELECT * FROM clever_llm_usage WHERE request_id=?",
                                settled);
                        var spend = statement(
                                c,
                                "CREATE TEMP TABLE seed_spend ON COMMIT DROP AS SELECT * FROM clever_llm_spend WHERE request_id=?",
                                settled)) {
                    usage.execute();
                    spend.execute();
                }
                s.execute("CREATE TEMP TABLE clever_llm_usage (LIKE clever_llm_usage INCLUDING ALL) ON COMMIT DROP");
                s.execute("CREATE TEMP TABLE clever_llm_spend (LIKE clever_llm_spend INCLUDING ALL) ON COMMIT DROP");
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                for (int from : List.of(1, 5, 513)) {
                    int to = from == 1 ? 4 : from == 5 ? 512 : 8192;
                    try (var usage = statement(
                                    c,
                                    """
                            INSERT INTO pg_temp.clever_llm_usage
                            SELECT (jsonb_populate_record(seed, jsonb_build_object('request_id', ((i+1)/2)::text, 'attempt_no', 1+((i-1)%2),
                                'caller_id',CASE WHEN i<=512 AND i%8=1 THEN ? ELSE 'other' END))).*
                            FROM seed_usage seed CROSS JOIN generate_series(?,?) i
                            """,
                                    caller,
                                    from,
                                    to);
                            var spend = statement(
                                    c,
                                    """
                            INSERT INTO pg_temp.clever_llm_spend
                            SELECT (jsonb_populate_record(seed, jsonb_build_object('request_id', ((i+1)/2)::text, 'attempt_no', 1+((i-1)%2), 'estimated_amount',1,
                                'admitted_ms',floor(extract(epoch FROM clock_timestamp())*1000)::bigint))).*
                            FROM seed_spend seed CROSS JOIN generate_series(?,?) i
                            """,
                                    from,
                                    to)) {
                        usage.executeUpdate();
                        spend.executeUpdate();
                    }
                    if (from == 1) {
                        for (int i = 0; i < 10; i++)
                            assertThatThrownBy(
                                            () -> JdbcLlmSpendStore.reserve(c, key, caller, model, 60000, priceVersion))
                                    .isInstanceOf(LlmSpendStore.Exceeded.class);
                    }
                    if (to == 4) continue;
                    if (to == 8192) {
                        // A small caller in a large window should retain the selective join after ANALYZE.
                        s.execute(
                                "UPDATE pg_temp.clever_llm_usage SET caller_id='other' WHERE request_id<>'1' AND caller_id<>'other'");
                        s.execute("ANALYZE pg_temp.clever_llm_usage");
                        s.execute("ANALYZE pg_temp.clever_llm_spend");
                        s.execute("SET LOCAL plan_cache_mode = force_custom_plan");
                    }
                    var before = ledgerReads(c);
                    assertThatThrownBy(() -> JdbcLlmSpendStore.reserve(c, key, caller, model, 60000, priceVersion))
                            .isInstanceOf(LlmSpendStore.Exceeded.class);
                    var after = ledgerReads(c);
                    assertThat(after.spend() - before.spend())
                            .as("spend tuples read for %s charges", to)
                            .isBetween(1L, to == 512 ? 1024L : 4096L);
                    assertThat(after.usage() - before.usage())
                            .as("usage tuples read for %s charges", to)
                            .isBetween(1L, to == 512 ? 1024L : 8192L);
                }
            } finally {
                c.rollback();
            }
        }
    }

    private record LedgerReads(long spend, long usage) {}

    private static LedgerReads ledgerReads(Connection c) throws SQLException {
        try (var s = c.createStatement();
                var rows = s.executeQuery(
                        """
                SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables
                WHERE relid IN ('pg_temp.clever_llm_spend'::regclass,'pg_temp.clever_llm_usage'::regclass)
                ORDER BY relname
                """)) {
            assertThat(rows.next()).isTrue();
            long spend = rows.getLong(1);
            assertThat(rows.next()).isTrue();
            return new LedgerReads(spend, rows.getLong(1));
        }
    }

    private static void assertAccountingLocks(DataSource db, String team, String caller) throws SQLException {
        // A policy writer cannot pass. Even another shared reader must wait on this caller's budget.
        assertLocked(db, "SELECT id FROM clever_team WHERE id=? FOR UPDATE NOWAIT", team);
        assertLocked(
                db,
                "SELECT team_id FROM clever_llm_scoped_budget WHERE team_id=? AND scope_kind='CALLER' AND target_key=? FOR SHARE NOWAIT",
                team,
                StableKeyHash.sha256(caller));
    }

    private static void assertLocked(DataSource db, String sql, String... values) throws SQLException {
        try (var c = db.getConnection();
                var s = statement(c, sql, (Object[]) values)) {
            String state = "H2".equals(c.getMetaData().getDatabaseProductName()) ? "HYT00" : "55P03";
            assertThatThrownBy(s::executeQuery)
                    .isInstanceOfSatisfying(
                            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(state));
        }
    }

    /** Probe row ownership on real migrated tables, including the non-blocking WARN alert path. */
    private static void checkBudgetRows(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("budget-locks-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String owner = UUID.randomUUID().toString();
        String alice = caller(registry, team, owner);
        String bob = caller(registry, team, owner);
        var spend = new JdbcLlmUsageStore(db).spend();
        var usd = LlmSpendStore.Currency.USD;
        var warn = new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.WARN, List.of(50));
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, alice, warn);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, bob, warn);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, "provider", warn);
        spend.replaceScopedBudget(
                team,
                LlmSpendStore.Scope.MEMBER,
                team,
                new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of()));
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, null));
        var conditional = spend.createConditionalBudget(
                        team,
                        new LlmQuotaPolicy.Match(alice, null, null),
                        new LlmSpendStore.ConditionalTerms(usd, null, LlmSpendStore.Period.DAY, "UTC"))
                .budget();
        String scoped =
                "SELECT team_id FROM clever_llm_scoped_budget WHERE team_id=? AND target_key=? FOR UPDATE NOWAIT";
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            JdbcLlmSpendStore.lockBudgetRows(c, team, alice, "provider");
            for (String target : List.of(alice, "provider", team)) {
                assertLocked(db, scoped, team, StableKeyHash.sha256(target));
            }
            try (var peer = db.getConnection();
                    var s = statement(peer, scoped, team, StableKeyHash.sha256(bob));
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
            }
            c.rollback();
            spend.replaceConditionalBudget(
                    team,
                    conditional.id(),
                    conditional.version(),
                    new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ONE, LlmSpendStore.Period.DAY, "UTC"));
            JdbcLlmSpendStore.lockBudgetRows(c, team, bob, "other");
            assertLocked(db, "SELECT id FROM clever_llm_conditional_budget WHERE team_id=? FOR UPDATE NOWAIT", team);
            c.rollback();
            spend.replaceBudget(
                    team, new LlmSpendStore.Budget(1, usd, BigDecimal.ZERO, LlmSpendStore.Period.MONTH, "UTC"));
            JdbcLlmSpendStore.lockBudgetRows(c, team, alice, "provider");
            assertLocked(db, "SELECT team_id FROM clever_llm_team_budget WHERE team_id=? FOR UPDATE NOWAIT", team);
            c.rollback();
        }
    }

    private static String caller(JdbcLlmRegistry registry, String team, String owner) throws Exception {
        String jti = UUID.randomUUID().toString();
        long now = System.currentTimeMillis() / 1000;
        registry.issue(
                new icu.funkye.clever.auth.ApiTokenRecord(
                        jti,
                        owner,
                        "budget-caller-" + jti,
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 7200,
                        null),
                Set.of());
        return jti;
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
            if (dialect != StandardDatabaseDialect.MYSQL) checkBudgetRows(db);
            if (dialect == StandardDatabaseDialect.POSTGRESQL) checkCallerBudgetAdmission(db);
            checkScopeInitialization(db);
            policyWindowChangeRacingAnOldRateReservation(db);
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
            checkFutureWindows(db, team, otherModel);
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

    private void checkScopeInitialization(DataSource db) throws Exception {
        var identities = new JdbcIdentityStore(db);
        String team = identities
                .createTeam("new-scope-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var model = transientModel(team);
        var bothReady = new CountDownLatch(2);
        var proceed = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before") && sql.equals("SELECT id FROM clever_team WHERE id=? FOR UPDATE")) {
                bothReady.countDown();
                await(proceed);
            }
        };
        var store = new JdbcLlmUsageStore(wrap(db, hook));
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var second = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                recordWithoutQuota(store, first, model);
                return true;
            });
            var b = pool.submit(() -> {
                recordWithoutQuota(store, second, model);
                return true;
            });
            try {
                assertThat(bothReady.await(5, TimeUnit.SECONDS)).isTrue();
                proceed.countDown();
                assertThat(a.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(b.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                proceed.countDown();
            }
        }
        assertRows(db, "clever_llm_scope", "id", team, 1);
        assertRows(db, "clever_llm_usage", "team_id", team, 2);
        for (boolean initialized : List.of(false, true)) {
            String deleted = identities
                    .createTeam("deleted-scope-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            BiConsumer<String, String> deletionHook = (sql, phase) -> {
                boolean point = initialized
                        ? phase.equals("after") && sql.startsWith("SELECT 1 FROM clever_llm_usage WHERE")
                        : phase.equals("before") && sql.equals("SELECT id FROM clever_team WHERE id=? FOR UPDATE");
                if (point) {
                    entered.countDown();
                    await(release);
                }
            };
            var deletedStore = new JdbcLlmUsageStore(wrap(db, deletionHook));
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            try (var pool = Executors.newSingleThreadExecutor()) {
                var pending = pool.submit(() -> {
                    recordWithoutQuota(deletedStore, key, transientModel(deleted));
                    return true;
                });
                try {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    try (var c = db.getConnection();
                            var s = c.prepareStatement("DELETE FROM clever_team WHERE id=?")) {
                        s.setString(1, deleted);
                        assertThat(s.executeUpdate()).isOne();
                    }
                    release.countDown();
                    assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
                            .isInstanceOf(java.util.concurrent.ExecutionException.class)
                            .satisfies(e -> assertThat(e.getCause())
                                    .isInstanceOf(
                                            initialized ? SQLException.class : java.util.NoSuchElementException.class));
                } finally {
                    release.countDown();
                }
            }
            assertRows(db, "clever_llm_scope", "id", deleted, 0);
            assertRows(db, "clever_llm_usage", "team_id", deleted, 0);
            assertRows(db, "clever_llm_spend", "team_id", deleted, 0);
        }
    }

    private static LlmRegistry.Model transientModel(String team) {
        return new LlmRegistry.Model(
                UUID.randomUUID().toString(), team, "chat", UUID.randomUUID().toString(), "vendor", true, 0);
    }

    private static void recordWithoutQuota(JdbcLlmUsageStore store, LlmUsageStore.Key key, LlmRegistry.Model model)
            throws SQLException {
        store.recordDeferred(
                key,
                "caller",
                model,
                false,
                System.currentTimeMillis(),
                60_000,
                false,
                null,
                null,
                null,
                List.of(),
                List.of());
    }

    private static void assertRows(DataSource db, String table, String column, String id, int expected)
            throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?")) {
            s.setString(1, id);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).isEqualTo(expected);
            }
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

    @Test
    void futureQuotaWindows() throws SQLException {
        // One UTC day: the current minute slot is 1440 and the current day slot is 1.
        long now = 86_400_000;
        var limits = new LlmQuotaStore.Limits(100L, null, 1000L, 10000L);
        for (long[] slots : List.of(
                new long[] {1440, 1, 0},
                new long[] {1439, 1, 0},
                new long[] {1440, 0, 0},
                new long[] {1441, 1, 1},
                new long[] {1440, 2, 1})) {
            var window = new JdbcLlmQuotaStore.Window(limits, slots[0], slots[1], 1, BigDecimal.ONE, BigDecimal.ONE);
            if (slots[2] == 0)
                assertThat(JdbcLlmQuotaStore.refusal(
                                null, "team", LlmQuotaStore.Scope.MODEL, "m", window, now, true, true))
                        .as("minute %d day %d", slots[0], slots[1])
                        .isNull();
            else
                assertThatThrownBy(() -> JdbcLlmQuotaStore.refusal(
                                null, "team", LlmQuotaStore.Scope.MODEL, "m", window, now, true, true))
                        .as("minute %d day %d", slots[0], slots[1])
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("clock");
        }
    }

    /** A persisted quota row from a future window must fail closed instead of admitting or being reset. */
    private void checkFutureWindows(DataSource db, String team, LlmRegistry.Model otherModel) throws Exception {
        for (long[] slots : List.of(new long[] {99_999_999, 0}, new long[] {0, 99_999_999})) {
            try (var c = db.getConnection();
                    var seed = c.prepareStatement(
                            "UPDATE clever_llm_quota SET minute_slot=?,day_slot=?,requests_used=3,minute_used=5,day_used=7"
                                    + " WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                seed.setLong(1, slots[0]);
                seed.setLong(2, slots[1]);
                seed.setString(3, team);
                seed.setString(4, otherModel.id());
                assertThat(seed.executeUpdate()).isOne();
            }
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            assertThatThrownBy(() -> new JdbcLlmUsageStore(db).begin(key, "caller", otherModel, false, 0))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("clock");
            assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 0);
            try (var c = db.getConnection();
                    var row = c.prepareStatement(
                            "SELECT minute_slot,day_slot,requests_used,minute_used,day_used FROM clever_llm_quota"
                                    + " WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                row.setString(1, team);
                row.setString(2, otherModel.id());
                try (var r = row.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(slots[0]);
                    assertThat(r.getLong(2)).isEqualTo(slots[1]);
                    assertThat(r.getLong(3)).isEqualTo(3);
                    assertThat(r.getBigDecimal(4)).isEqualByComparingTo("5");
                    assertThat(r.getBigDecimal(5)).isEqualByComparingTo("7");
                }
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
