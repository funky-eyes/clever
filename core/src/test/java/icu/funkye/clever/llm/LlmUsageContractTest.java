package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.LlmUsageStore.IdentityUsage;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.LlmUsageStore.AttributionGroup.*;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmUsageContractTest {
    @Test
    void usageMigrationAddsNullableAttributionKeys() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            var migrator = new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2);
            migrator.migrate();
            // Recreate only the pre-46 usage table shape in this private H2 fixture.
            var team = new JdbcIdentityStore(db)
                    .createTeam("legacy-usage", "", null, List.of())
                    .id();
            var legacy = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var usage = new JdbcLlmUsageStore(db);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "wire", true, 1);
            assertThat(usage.begin(legacy, "caller", model, false, 42)).isTrue();
            assertThat(usage.finish(legacy, SUCCESS, new LlmUsageStore.Counts(1, 2, null, 3), 7, null))
                    .isTrue();
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                sql.execute("DROP INDEX idx_llm_usage_team_started");
                sql.execute("ALTER TABLE clever_llm_usage DROP COLUMN attribution_user_key");
                sql.execute("ALTER TABLE clever_llm_usage DROP COLUMN attribution_issuer_key");
                sql.execute("ALTER TABLE clever_llm_usage DROP COLUMN attribution_mapping_key");
                assertThat(sql.executeUpdate("UPDATE clever_llm_usage SET member_id='legacy-member'"))
                        .isOne();
                assertThat(sql.executeUpdate(
                                "DELETE FROM clever_schema_migration WHERE module_id='llm' AND version=46"))
                        .isOne();
            }
            migrator.migrate();
            migrator.migrate();
            var restored = usage.identityUsage(team, 0, 0, legacy.requestId(), IDENTITY, 1);
            assertThat(restored).hasSize(1);
            var row = restored.getFirst();
            assertThat(row.userKey()).isNull();
            assertThat(row.issuerKey()).isNull();
            assertThat(row.mappingKey()).isNull();
            assertThat(row.total()).isEqualByComparingTo("3");
            try (var c = db.getConnection();
                    var statement = c.createStatement();
                    var rows = statement.executeQuery("SELECT * FROM clever_llm_usage WHERE 1=0")) {
                var columns = rows.getMetaData();
                var nullable = new ArrayList<String>();
                for (int i = 1; i <= columns.getColumnCount(); i++) {
                    if (columns.isNullable(i) == java.sql.ResultSetMetaData.columnNullable
                            && columns.getPrecision(i) == 64) nullable.add(columns.getColumnName(i));
                }
                assertThat(nullable)
                        .contains("attribution_user_key", "attribution_issuer_key", "attribution_mapping_key");
            }
        }
    }

    @Test
    void rejectedAlternatePublisherDoesNotFailRequestsAndRecordsDrops() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var durable = new JdbcLlmUsageStore(db);
            var metrics = new PlatformRuntimeMetrics();
            var published = new ArrayList<LlmUsageEvent>();
            try (var queue = new LlmUsageWriteQueue(metrics);
                    var prices = new LlmPriceSnapshot(durable);
                    var async = new LlmAsyncUsageStore(durable, queue, prices, event -> {
                        published.add(event);
                        if (event instanceof LlmUsageEvent.ExplanationFinished) throw new IllegalStateException();
                        return false;
                    })) {
                var owner = new LlmUsageStore.ExplanationOwner("scope", "caller", "digest", true);
                async.saveExplanation(
                        "id",
                        owner,
                        new LlmUsageStore.RouteExplanation("alias", "ordered", 200, "pending", List.of(), List.of()));
                async.finishGuardedStreamExplanation(owner, "id", LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                async.finishGuardedStreamExplanation("scope", "id", LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                async.finishGuardedStreamExplanation("scope", "unknown", LlmUsageStore.GuardedStreamOutcome.BLOCKED);
                assertThat(published).hasSize(4);
                assertThat(published.get(2)).isInstanceOf(LlmUsageEvent.LegacyExplanationFinished.class);
                assertThat(published.get(3)).isInstanceOf(LlmUsageEvent.LegacyExplanationFinished.class);
                assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 4");
            }
        }
    }

    @Test
    void failedInsertRollsBackPostingAndRefundOnlyBatchKeepsTheSubtotal() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model = pricedTeam(db, usage);
            var team = model.teamId();
            var pricing = usage.spend().pricing(model.providerId(), model.providerModel());
            var first = budgetAttempt();
            usage.recordDeferred(
                    first, "caller", model, false, System.currentTimeMillis(), 1000, false, null, null, pricing);
            assertThat(usage.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                    .isTrue();
            var next = budgetAttempt();
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                sql.execute("ALTER TABLE clever_llm_spend ADD CONSTRAINT reject_insert CHECK (request_id<>'"
                        + next.requestId() + "')");
                assertThatThrownBy(() -> allowed(usage, next, model)).isInstanceOf(SQLException.class);
                try (var result = sql.executeQuery(
                        "SELECT team_posted,posted_amount FROM clever_llm_spend JOIN clever_llm_team_budget USING(team_id)")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isFalse();
                    assertThat(result.getBigDecimal(2)).isNull();
                }
                sql.execute("ALTER TABLE clever_llm_spend DROP CONSTRAINT reject_insert");
            }
            assertThat(allowed(usage, next, model)).isTrue();
            assertPosting(db, team, 1, "0.25");
            assertThat(usage.finish(next, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
            for (int i = 1; i < 64; i++) {
                var refund = budgetAttempt();
                usage.recordDeferred(
                        refund, "caller", model, false, System.currentTimeMillis(), 1000, false, null, null, pricing);
                assertThat(usage.finish(refund, UPSTREAM_ERROR, null, 1, null, true))
                        .isTrue();
            }
            assertThat(allowed(usage, budgetAttempt(), model)).isTrue();
            assertPosting(db, team, 65, "0.25");
            assertThat(usage.spend().budget(team).totals().charged()).isEqualByComparingTo("1.25");
        }
    }

    @Test
    void mixedBacklogRollback() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var usage = new JdbcLlmUsageStore(db);
            var model = pricedTeam(db, usage);
            var team = model.teamId();
            var usd = LlmSpendStore.Currency.USD;
            var quarter = new LlmUsageStore.Counts(1, 0, null, 1);
            usage.spend().replaceBudget(team, new LlmSpendStore.Budget(1, usd, new BigDecimal("1000")));
            // The first admission establishes the subtotal and leaves a pending hold.
            var held = budgetAttempt();
            assertThat(usage.begin(held, "caller", model, false, 0)).isTrue();
            var pricing = usage.spend().pricing(model.providerId(), model.providerModel());
            long now = System.currentTimeMillis();
            for (int i = 0; i < 129; i++) {
                var key = budgetAttempt();
                usage.recordDeferred(key, "caller", model, false, now, 1000, false, null, null, pricing);
                boolean finished = i % 3 == 0
                        ? usage.finish(key, SUCCESS, quarter, 1, null)
                        : usage.finish(key, UPSTREAM_ERROR, null, 1, null, i % 3 == 1);
                assertThat(finished).isTrue();
            }
            var rejected = budgetAttempt();
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                sql.execute("ALTER TABLE clever_llm_spend ADD CONSTRAINT reject_insert CHECK (request_id<>'"
                        + rejected.requestId() + "')");
                assertThatThrownBy(() -> allowed(usage, rejected, model)).isInstanceOf(SQLException.class);
                assertPosting(db, team, 0, "0");
                sql.execute("ALTER TABLE clever_llm_spend DROP CONSTRAINT reject_insert");
            }
            // Check the exact subtotal after each batch regardless of the order chosen by the database.
            for (int batch = 1; batch <= 2; batch++) {
                assertThat(allowed(usage, budgetAttempt(), model)).isTrue();
                try (var c = db.getConnection();
                        var sum = c.prepareStatement(
                                """
                                SELECT COUNT(CASE WHEN quote_state='pending' THEN 1 END),
                                      COALESCE(SUM(CASE WHEN quote_state='estimated' THEN estimated_amount
                                      WHEN quote_state='uncertain' THEN hold_amount ELSE 0 END),0)
                                FROM clever_llm_spend WHERE team_id=? AND team_posted=TRUE
                                """)) {
                    sum.setString(1, team);
                    try (var result = sum.executeQuery()) {
                        assertThat(result.next()).isTrue();
                        assertThat(result.getInt(1)).isZero();
                        assertPosting(
                                db, team, 64 * batch, result.getBigDecimal(2).toPlainString());
                    }
                }
            }
            assertThat(usage.spend().budget(team).totals().charged()).isEqualByComparingTo("56.75");
        }
    }

    @Test
    void invalidSpendCannotBecomeAnUnchargedPostedQuote() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var writer = new JdbcLlmUsageStore(db);
            var model = pricedTeam(db, writer);
            var key = budgetAttempt();
            assertThat(allowed(writer, key, model)).isTrue();
            try (var c = db.getConnection();
                    var change = c.prepareStatement("UPDATE clever_llm_spend SET quote_state=? WHERE request_id=?")) {
                for (var invalid : List.of("new_state", "estimated")) {
                    change.setString(1, invalid);
                    change.setString(2, key.requestId());
                    assertThat(change.executeUpdate()).isOne();
                    assertThatThrownBy(() -> allowed(writer, budgetAttempt(), model))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("Invalid LLM team spend");
                    assertPosting(db, model.teamId(), 0, "0");
                }
            }
        }
    }

    @Test
    void warmTeamAdmissionDoesNotSumTheWholeWindow() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config);
                var replica = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var writer = new JdbcLlmUsageStore(db);
            var reader = new JdbcLlmUsageStore(replica);
            var model = pricedTeam(db, writer);
            var first = budgetAttempt();
            assertThat(writer.begin(first, "caller", model, false, 0)).isTrue();
            assertThat(writer.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                    .isTrue();
            try (var c = db.getConnection();
                    var query = c.createStatement()) {
                query.execute("SET QUERY_STATISTICS TRUE");
                assertThat(reader.begin(budgetAttempt(), "caller", model, false, 0))
                        .isTrue();
                try (var count = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT%SUM(%'
                          AND UPPER(SQL_STATEMENT) LIKE '%FROM CLEVER_LLM_SPEND%'
                          AND UPPER(SQL_STATEMENT) NOT LIKE '%AND TEAM_POSTED=FALSE%'
                          AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                        """)) {
                    assertThat(count.next()).isTrue();
                    assertThat(count.getLong(1))
                            .as("full ledger sums on warm admission")
                            .isZero();
                }
                try (var reads = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT%FROM CLEVER_LLM_TEAM_BUDGET%'
                          AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                        """)) {
                    assertThat(reads.next()).isTrue();
                    assertThat(reads.getLong(1))
                            .as("team policy and subtotal in one read")
                            .isOne();
                }
                // The standalone quota clock is still read on a warm admission.
                try (var clocks = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE UPPER(SQL_STATEMENT) = 'SELECT FLOOR(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)*1000)'
                        """)) {
                    assertThat(clocks.next()).isTrue();
                    assertThat(clocks.getLong(1))
                            .as("standalone clock reads on warm admission")
                            .isOne();
                }
                // The budget clock is read again in the same statement as the price, never borrowed from the quota
                // read.
                try (var priced = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT%FROM CLEVER_LLM_PRICE%'
                          AND UPPER(SQL_STATEMENT) LIKE '%FLOOR(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)%'
                          AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                        """)) {
                    assertThat(priced.next()).isTrue();
                    assertThat(priced.getLong(1))
                            .as("budget clock read together with the price")
                            .isOne();
                }
            }
            assertThat(writer.spend().budget(model.teamId()).totals().charged()).isEqualByComparingTo("1.25");
        }
    }

    /** Caller IDs that differ only by case are distinct identities for attempts and for spend. */
    private static void exerciseCallerCaseSpend(HikariDataSource db, JdbcLlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        var model = pricedTeam(db, writer);
        var quarter = new LlmUsageStore.Counts(1, 0, null, 1);
        var half = new LlmUsageStore.Counts(2, 0, null, 2);
        var upper = budgetAttempt();
        var lower = budgetAttempt();
        assertThat(writer.begin(upper, "Alice", model, false, 0)).isTrue();
        assertThat(writer.finish(upper, SUCCESS, quarter, 1, null)).isTrue();
        assertThat(writer.begin(lower, "alice", model, false, 0)).isTrue();
        assertThat(writer.finish(lower, SUCCESS, half, 1, null)).isTrue();

        var team = model.teamId();
        assertThat(reader.spend().totals(team, "Alice", model.id(), model.providerId()))
                .singleElement()
                .satisfies(total -> assertThat(total.estimated()).isEqualByComparingTo("0.25"));
        assertThat(reader.spend().totals(team, "Alice", model.id(), "other")).isEmpty();
        assertThat(reader.aggregate(team, "alice", model.id(), model.providerId())
                        .attempts())
                .isOne();
        assertThat(reader.aggregate(team, "alice", model.id(), "other").attempts())
                .isZero();
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThat(reader.aggregate(team, "Alice", null).attempts())
                        .isOne(),
                () -> assertThat(reader.aggregate(team, "alice", null).attempts())
                        .isOne(),
                () -> assertThat(reader.aggregate(team, null, null).attempts()).isEqualTo(2),
                () -> assertThat(reader.spend().totals(team, "Alice", null, null))
                        .singleElement()
                        .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.25")),
                () -> assertThat(reader.spend().totals(team, "alice", null, null))
                        .singleElement()
                        .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.50")),
                () -> assertThat(reader.spend().totals(team, null, null, null))
                        .singleElement()
                        .satisfies(t -> assertThat(t.estimated()).isEqualByComparingTo("0.75")));
    }

    @Test
    void settlementReadsTheDatabaseClockOnlyOnceForActiveThresholds() throws Exception {
        for (var scenario : List.of("none", "empty", "different currency", "active")) {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            try (var db = new HikariDataSource(config)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                var writer = new JdbcLlmUsageStore(db);
                var model = pricedTeam(db, writer);
                String caller = issueBudgetCaller(db, model.teamId());
                boolean active = scenario.equals("active");
                if (!scenario.equals("none")) {
                    var currency = scenario.equals("different currency")
                            ? LlmSpendStore.Currency.EUR
                            : LlmSpendStore.Currency.USD;
                    var policy = new LlmSpendStore.ScopedBudget(
                            0,
                            currency,
                            BigDecimal.ONE,
                            LlmSpendStore.Enforcement.WARN,
                            scenario.equals("empty") ? List.of() : List.of(25));
                    writer.spend().replaceScopedBudget(model.teamId(), LlmSpendStore.Scope.CALLER, caller, policy);
                    writer.spend()
                            .replaceScopedBudget(
                                    model.teamId(), LlmSpendStore.Scope.PROVIDER, model.providerId(), policy);
                }
                var key = budgetAttempt();
                assertThat(writer.begin(key, caller, model, false, 0)).isTrue();
                try (var c = db.getConnection();
                        var query = c.createStatement()) {
                    query.execute("SET QUERY_STATISTICS TRUE");
                    assertThat(writer.finish(key, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                            .isTrue();
                    try (var count = query.executeQuery(
                            """
                            SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                            WHERE UPPER(SQL_STATEMENT) LIKE 'SELECT FLOOR(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)%'
                              AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                            """)) {
                        assertThat(count.next()).isTrue();
                        assertThat(count.getLong(1))
                                .as("database clock reads during finish with <%s> thresholds", scenario)
                                .isEqualTo(active ? 1L : 0L);
                    }
                }
                assertThat(writer.spend().alerts(model.teamId(), 10)).hasSize(active ? 2 : 0);
            }
        }
    }

    private static LlmRegistry.Model pricedTeam(HikariDataSource db, LlmUsageStore usage) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("posted-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "priced", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "priced", provider, "wire", true, 0);
        registry.createModel(model);
        var usd = LlmSpendStore.Currency.USD;
        var rate = new BigDecimal("250000");
        usage.spend()
                .replacePricing(provider, "wire", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        usage.spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN));
        return model;
    }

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
    void completedUsageIsPersistedDuringQueueDrain() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("async-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model-a", team, "chat", "provider-a", "vendor-model", true, 1);
            var durable = new JdbcLlmUsageStore(db);
            var queue = new LlmUsageWriteQueue(icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled());
            var prices = new LlmPriceSnapshot(durable);
            var async = new LlmAsyncUsageStore(durable, queue, prices);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var counts = new LlmUsageStore.Counts(8, 3, 2L, 11);
            assertThat(async.begin(key, "caller-a", model, false, System.currentTimeMillis()))
                    .isTrue();
            assertThat(async.finish(key, SUCCESS, counts, 50, 30L)).isTrue();
            queue.close();
            prices.close();
            var aggregate = durable.aggregate(team, "caller-a", "model-a");
            assertThat(aggregate.attempts()).isOne();
            assertThat(aggregate.reported()).isOne();
            assertThat(aggregate.pending()).isZero();
        }
    }

    @Test
    void queuesUsageWhileDatabaseIsUnavailableAndReplaysAfterRecovery() throws Exception {
        verifyUsageReplayAfterOutage(0);
    }

    @Test
    void replayAfterMinuteRolloverDoesNotCountExpiredMinute() throws Exception {
        verifyUsageReplayAfterOutage(TimeUnit.MINUTES.toMillis(2));
    }

    @Test
    void replayAfterHourRolloverDoesNotCountExpiredPolicyWindow() throws Exception {
        verifyUsageReplayAfterOutage(TimeUnit.HOURS.toMillis(2));
    }

    private void verifyUsageReplayAfterOutage(long requestAgeMillis) throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg);
                var flaky = new HikariDataSource(cfg) {
                    volatile boolean offline;
                    final CountDownLatch failedBorrow = new CountDownLatch(1);

                    @Override
                    public java.sql.Connection getConnection() throws java.sql.SQLException {
                        if (offline) {
                            failedBorrow.countDown();
                            throw new java.sql.SQLTransientConnectionException("database unavailable");
                        }
                        return super.getConnection();
                    }
                }) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("async-outage-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model-a", team, "chat", "provider-a", "vendor-model", true, 1);
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider-a", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            registry.createModel(model);
            var quotaStore = new JdbcLlmQuotaStore(db);
            var limits = new LlmQuotaStore.Limits(5L, null, 100L, null);
            quotaStore.replace(team, LlmQuotaStore.Scope.MODEL, model.id(), 0, limits);
            var rule = quotaStore.createPolicy(
                    team,
                    new LlmQuotaPolicy.Definition(
                            "rule",
                            true,
                            new LlmQuotaPolicy.Match(null, model.id(), null),
                            LlmQuotaPolicy.Group.TEAM,
                            LlmQuotaPolicy.Window.HOUR,
                            10,
                            List.of()));
            var grouped = quotaStore.createPolicy(
                    team,
                    LlmQuotaPolicy.fromJson(
                            """
                    {"name":"grouped","group_by":["caller","provider","model"],"window":"hour","max_requests":1}
                    """));
            var quotaKey = new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.Key(
                    team, LlmQuotaStore.Scope.MODEL, model.id());
            var snapshot = new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot(
                    Map.of(
                            quotaKey,
                            new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.Window(
                                    1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO)),
                    Map.of(team, List.of(rule, grouped)),
                    Map.of());
            var durable = new JdbcLlmUsageStore(flaky);
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
            var prices = new LlmPriceSnapshot(durable);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long started = System.currentTimeMillis() - requestAgeMillis;
            var local = new LlmLocalAccounting(durable, queue, prices, null, LlmBillingHealth.fromSystem());
            var async = new LlmAsyncUsageStore(durable, queue, local, null, local.publisher(), 8, () -> started);
            long recoveryStarted;
            try {
                flaky.offline = true;
                var route =
                        new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 1000, null).withQuotas(snapshot);
                // A failed lease must leave the one-request bucket and the async attempt key available.
                assertThatThrownBy(() -> async.beginRoutedAdmission(
                                key, "caller-a", model, false, started, Long.MAX_VALUE, false, route, null))
                        .isInstanceOf(ArithmeticException.class);
                assertThat(async.beginRoutedAdmission(key, "caller-a", model, false, started, 1000, false, route, null)
                                .admitted())
                        .isTrue();
                assertThat(async.finish(key, SUCCESS, new LlmUsageStore.Counts(8, 3, 2L, 11), 50, 30L))
                        .isTrue();
                assertThat(new JdbcLlmUsageStore(db)
                                .aggregate(team, "caller-a", "model-a")
                                .attempts())
                        .isZero();
                assertThat(flaky.failedBorrow.await(2, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            } finally {
                recoveryStarted = System.currentTimeMillis();
                flaky.offline = false;
                try {
                    queue.close();
                } finally {
                    prices.close();
                }
            }
            long recoveryEnded = System.currentTimeMillis();
            var aggregate = new JdbcLlmUsageStore(db).aggregate(team, "caller-a", "model-a");
            assertThat(aggregate.attempts()).isOne();
            assertThat(aggregate.reported()).isOne();
            try (var c = db.getConnection();
                    var s = c.prepareStatement(
                            "SELECT requests_used,minute_used,minute_slot,day_used,day_slot FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                s.setString(1, team);
                s.setString(2, model.id());
                try (var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    long minute = row.getLong(3);
                    assertThat(minute).isBetween(recoveryStarted / 60_000, recoveryEnded / 60_000);
                    if (requestAgeMillis >= TimeUnit.MINUTES.toMillis(2)) {
                        assertThat(minute).isGreaterThan(started / 60_000);
                    }
                    boolean sameMinute = minute == started / 60_000;
                    assertThat(row.getLong(1)).isEqualTo(sameMinute ? 1 : 0);
                    assertThat(row.getBigDecimal(2)).isEqualByComparingTo(sameMinute ? "11" : "0");
                    assertThat(row.getLong(5)).isBetween(recoveryStarted / 86_400_000, recoveryEnded / 86_400_000);
                    assertThat(row.getBigDecimal(4))
                            .isEqualByComparingTo(row.getLong(5) == started / 86_400_000 ? "11" : "0");
                }
            }
            for (var policy : List.of(rule, grouped)) {
                try (var c = db.getConnection();
                        var s = c.prepareStatement(
                                "SELECT requests_used,window_slot FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
                    s.setString(1, policy.id());
                    s.setString(2, policy.definition().bucket("caller-a", model, Instant.ofEpochMilli(started)));
                    try (var row = s.executeQuery()) {
                        long requestSlot = LlmQuotaPolicy.Window.HOUR.slot(started);
                        long firstRecoverySlot = LlmQuotaPolicy.Window.HOUR.slot(recoveryStarted);
                        long lastRecoverySlot = LlmQuotaPolicy.Window.HOUR.slot(recoveryEnded);
                        boolean exists = row.next();
                        if (requestSlot == firstRecoverySlot && requestSlot == lastRecoverySlot) {
                            assertThat(exists).isTrue();
                        } else if (requestSlot != firstRecoverySlot && requestSlot != lastRecoverySlot) {
                            assertThat(exists).isFalse();
                        }
                        if (exists) {
                            assertThat(row.getLong(1)).isOne();
                            assertThat(row.getLong(2)).isEqualTo(requestSlot);
                        }
                    }
                }
            }
        }
    }

    @Test
    void retriesAfterUnknownCommitWithoutDuplicatingUsageOrCost() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("unknown-commit-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var provider = UUID.randomUUID().toString();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider, team, "priced", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model-a", team, "chat", provider, "priced", true, 0);
            registry.createModel(model);
            new JdbcLlmQuotaStore(db)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.MODEL,
                            model.id(),
                            0,
                            new LlmQuotaStore.Limits(5L, null, 100L, null));
            var rule = new JdbcLlmQuotaStore(db)
                    .createPolicy(
                            team,
                            new LlmQuotaPolicy.Definition(
                                    "rule",
                                    true,
                                    new LlmQuotaPolicy.Match(null, model.id(), null),
                                    LlmQuotaPolicy.Group.TEAM,
                                    LlmQuotaPolicy.Window.HOUR,
                                    10,
                                    List.of()));
            var durable = new JdbcLlmUsageStore(db);
            var price = new LlmSpendStore.Pricing(
                    1,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long started = System.currentTimeMillis();
            var attempts = new java.util.concurrent.atomic.AtomicInteger();
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
            queue.submit(() -> {
                durable.recordDeferred(
                        key,
                        "caller",
                        model,
                        false,
                        started,
                        1000,
                        false,
                        null,
                        null,
                        price,
                        List.of(LlmQuotaStore.Scope.MODEL),
                        List.of(new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate(
                                rule.id(),
                                rule.version(),
                                team,
                                LlmQuotaPolicy.Window.HOUR,
                                LlmQuotaPolicy.Window.HOUR.slot(started))));
                if (attempts.getAndIncrement() == 0)
                    throw new java.sql.SQLTransientConnectionException("lost commit acknowledgement");
                durable.finish(key, SUCCESS, new LlmUsageStore.Counts(8, 3, 2L, 11), 50, null);
            });
            queue.close();
            assertThat(attempts.get()).isEqualTo(2);
            assertThat(durable.aggregate(team, "caller", "model-a").attempts()).isOne();
            try (var c = db.getConnection();
                    var s = c.prepareStatement(
                            "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
                s.setString(1, rule.id());
                s.setString(2, team);
                try (var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                }
            }
            try (var c = db.getConnection();
                    var s = c.prepareStatement(
                            "SELECT requests_used,minute_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                s.setString(1, team);
                s.setString(2, model.id());
                try (var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                    assertThat(row.getBigDecimal(2)).isEqualByComparingTo("11");
                }
            }
            try (var c = db.getConnection();
                    var s = c.prepareStatement("SELECT COUNT(*) FROM clever_llm_spend WHERE request_id=?")) {
                s.setString(1, key.requestId());
                try (var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isOne();
                }
            }
        }
    }

    @Test
    void delayedUsageRetainsThePriceObservedAtDispatch() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("async-price-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var provider = UUID.randomUUID().toString();
            new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()))
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "pricing", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var model = new LlmRegistry.Model("model-a", team, "chat", provider, "priced", true, 0);
            var durable = new JdbcLlmUsageStore(db);
            var oldPrice = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            durable.spend().replacePricing(provider, "priced", 0, oldPrice);
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
            var prices = new LlmPriceSnapshot(durable);
            var async = new LlmAsyncUsageStore(durable, queue, prices);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            assertThat(async.begin(key, "caller-a", model, false, System.currentTimeMillis()))
                    .isTrue();
            var newPrice = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.TEN);
            durable.spend().replacePricing(provider, "priced", 1, newPrice);
            assertThat(async.finish(key, SUCCESS, new LlmUsageStore.Counts(8, 3, 2L, 11), 50, 30L))
                    .isTrue();
            queue.close();
            prices.close();
            try (var c = db.getConnection();
                    var statement = c.prepareStatement(
                            "SELECT price_version,input_rate,quote_state FROM clever_llm_spend WHERE request_id=?")) {
                statement.setString(1, key.requestId());
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(1);
                    assertThat(row.getBigDecimal(2)).isEqualByComparingTo(BigDecimal.ONE);
                    assertThat(row.getString(3)).isEqualTo("estimated");
                }
            }
        }
    }

    @Test
    void costRankingUsesItsSelectedPriceAndRejectsDuplicateInFlightAttempts() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("selected-price-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var provider = UUID.randomUUID().toString();
            new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()))
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "priced", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var model = new LlmRegistry.Model("model-a", team, "chat", provider, "priced", true, 0);
            var durable = new JdbcLlmUsageStore(db);
            var oldPrice = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            var newPrice = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.TEN);
            durable.spend().replacePricing(provider, "priced", 0, oldPrice);
            durable.spend().replacePricing(provider, "priced", 1, newPrice);
            var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
            var prices = new LlmPriceSnapshot(durable);
            var async = new LlmAsyncUsageStore(durable, queue, prices);
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var selected = new LlmRoutingSignal.Attempt(
                    LlmRoutingSignal.Kind.CHAT, 1, 1000, 1L, false, new LlmSpendStore.Pricing(1, oldPrice));
            assertThat(async.beginRoutedAdmission(
                                    key,
                                    "caller",
                                    model,
                                    false,
                                    System.currentTimeMillis(),
                                    1000,
                                    false,
                                    selected,
                                    null)
                            .admitted())
                    .isTrue();
            assertThat(async.beginRoutedAdmission(
                                    key,
                                    "caller",
                                    model,
                                    false,
                                    System.currentTimeMillis(),
                                    1000,
                                    false,
                                    selected,
                                    null)
                            .admitted())
                    .isFalse();
            async.finish(key, SUCCESS, new LlmUsageStore.Counts(8, 3, 2L, 11), 50, null);
            queue.close();
            prices.close();
            try (var c = db.getConnection();
                    var statement = c.prepareStatement(
                            "SELECT price_version,input_rate FROM clever_llm_spend WHERE request_id=?")) {
                statement.setString(1, key.requestId());
                try (var row = statement.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(1);
                    assertThat(row.getBigDecimal(2)).isEqualByComparingTo(BigDecimal.ONE);
                }
            }
        }
    }

    @Test
    void h2BudgetAdmissionUsesEpochAcrossSessionZones() throws Exception {
        for (String timezone : List.of("Asia/Shanghai", "America/New_York")) {
            var cfg = new HikariConfig();
            cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            cfg.setUsername("sa");
            cfg.setMaximumPoolSize(2);
            cfg.setConnectionInitSql("SET TIME ZONE '" + timezone + "'");
            try (var db = new HikariDataSource(cfg)) {
                new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
                String team = new JdbcIdentityStore(db)
                        .createTeam("clock-" + UUID.randomUUID(), "", null, List.of())
                        .id();
                String provider = UUID.randomUUID().toString();
                new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()))
                        .createProvider(
                                new LlmRegistry.Provider(
                                        provider,
                                        team,
                                        "clock",
                                        "https://example.invalid/v1",
                                        "openai",
                                        true,
                                        false,
                                        0),
                                null);
                var model =
                        new LlmRegistry.Model(UUID.randomUUID().toString(), team, "clock", provider, "priced", true, 0);
                var usage = new JdbcLlmUsageStore(db);
                usage.spend()
                        .replacePricing(
                                provider,
                                "priced",
                                0,
                                new LlmSpendStore.Price(
                                        LlmSpendStore.Currency.USD,
                                        BigDecimal.ONE,
                                        null,
                                        BigDecimal.ONE,
                                        BigDecimal.ONE));
                var attempt = budgetAttempt();
                long before = System.currentTimeMillis();
                assertThat(usage.begin(attempt, "clock", model, false, before)).isTrue();
                long after = System.currentTimeMillis();
                try (var c = db.getConnection();
                        var query = c.prepareStatement("SELECT admitted_ms FROM clever_llm_spend WHERE request_id=?")) {
                    query.setString(1, attempt.requestId());
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getLong(1)).as(timezone).isBetween(before, after);
                    }
                }
            }
        }
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        contract(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void verifyAsyncUsageAcrossPools(HikariDataSource writerDb, HikariDataSource readerDb)
            throws Exception {
        String suffix = UUID.randomUUID().toString();
        var team = new JdbcIdentityStore(writerDb)
                .createTeam("async-matrix-" + suffix, "", null, List.of())
                .id();
        var provider = UUID.randomUUID().toString();
        new JdbcLlmRegistry(writerDb, SecretCipher.fromBase64(Optional.empty()))
                .createProvider(
                        new LlmRegistry.Provider(
                                provider, team, "price", "https://example.invalid/v1", "openai", true, false, 0),
                        null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "priced", true, 0);
        var durable = new JdbcLlmUsageStore(writerDb);
        var oldPrice = new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
        durable.spend().replacePricing(provider, "priced", 0, oldPrice);
        var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
        var prices = new LlmPriceSnapshot(durable);
        var async = new LlmAsyncUsageStore(durable, queue, prices);
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(async.begin(key, "caller", model, false, System.currentTimeMillis()))
                .isTrue();
        durable.spend()
                .replacePricing(
                        provider,
                        "priced",
                        1,
                        new LlmSpendStore.Price(
                                LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.TEN));
        assertThat(async.finish(key, SUCCESS, new LlmUsageStore.Counts(8, 3, 2L, 11), 50, 30L))
                .isTrue();
        queue.close();
        prices.close();
        assertThat(new JdbcLlmUsageStore(readerDb)
                        .aggregate(team, "caller", model.id())
                        .reported())
                .isOne();
        try (var c = readerDb.getConnection();
                var statement = c.prepareStatement(
                        "SELECT price_version,input_rate,quote_state FROM clever_llm_spend WHERE request_id=?")) {
            statement.setString(1, key.requestId());
            try (var row = statement.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(1);
                assertThat(row.getBigDecimal(2)).isEqualByComparingTo(BigDecimal.ONE);
                assertThat(row.getString(3)).isEqualTo("estimated");
            }
        }
    }

    /** Exercise the real driver's authentication failure without changing a shared database account. */
    private static void verifyAuthenticationRecovery(
            HikariDataSource writerDb, HikariDataSource readerDb, String url, String user, String password)
            throws Exception {
        var team = new JdbcIdentityStore(writerDb)
                .createTeam("async-auth-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var model = new LlmRegistry.Model(
                UUID.randomUUID().toString(), team, "chat", "provider-a", "vendor-model", true, 1);
        var callerThread = Thread.currentThread();
        var callerBorrows = new AtomicInteger();
        var connectionAttempts = new AtomicInteger();
        var failed = new CountDownLatch(1);
        var observed = new AtomicReference<SQLException>();
        var invalidPassword = "invalid-" + UUID.randomUUID();
        try (var switching = new HikariDataSource() {
                    volatile boolean invalid = true;

                    @Override
                    public java.sql.Connection getConnection() throws SQLException {
                        if (Thread.currentThread() == callerThread) callerBorrows.incrementAndGet();
                        connectionAttempts.incrementAndGet();
                        try {
                            return DriverManager.getConnection(url, user, invalid ? invalidPassword : password);
                        } catch (SQLException failure) {
                            observed.compareAndSet(null, failure);
                            failed.countDown();
                            throw failure;
                        }
                    }
                };
                var prices = new LlmPriceSnapshot(new JdbcLlmUsageStore(writerDb));
                var queue = new LlmUsageWriteQueue(
                        PlatformRuntimeMetrics.disabled(), 8, java.time.Duration.ofSeconds(10))) {
            var durable = new JdbcLlmUsageStore(switching);
            try (var async = new LlmAsyncUsageStore(durable, queue, prices)) {
                var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                var second = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                var counts = new LlmUsageStore.Counts(8, 3, 2L, 11);
                long started = System.currentTimeMillis();
                assertThat(async.begin(first, "caller", model, false, started)).isTrue();
                assertThat(async.finish(first, SUCCESS, counts, 50, null)).isTrue();
                assertThat(async.begin(second, "caller", model, false, started)).isTrue();
                assertThat(async.finish(second, SUCCESS, counts, 50, null)).isTrue();
                assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(observed.get().getSQLState()).startsWith("28");
                assertThat(callerBorrows.get()).isZero();
                assertThat(queue.queued()).isEqualTo(2);
                assertThat(new JdbcLlmUsageStore(readerDb)
                                .aggregate(team, "caller", model.id())
                                .attempts())
                        .isZero();
                // Repeat the first committed record to exercise idempotency after an ambiguous result.
                assertThat(queue.submit(() -> {
                            durable.recordDeferred(
                                    first, "caller", model, false, started, 61_000, false, null, null, null);
                            durable.finish(first, SUCCESS, counts, 50, null);
                        }))
                        .isTrue();
                switching.invalid = false;
                queue.close();
                var aggregate = new JdbcLlmUsageStore(readerDb).aggregate(team, "caller", model.id());
                assertThat(aggregate.attempts()).isEqualTo(2);
                assertThat(aggregate.reported()).isEqualTo(2);
                assertThat(aggregate.pending()).isZero();
                assertThat(aggregate.input()).isEqualByComparingTo("16");
                assertThat(callerBorrows.get()).isZero();
            }
            // Real PostgreSQL/MySQL authentication failure exhausts the per-message budget;
            // later recovery cannot resurrect a discarded write.
            switching.invalid = true;
            connectionAttempts.set(0);
            var discarded = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var next = new CountDownLatch(1);
            var failureMetrics = new PlatformRuntimeMetrics();
            try (var limited = new LlmUsageWriteQueue(
                    failureMetrics, 2, java.time.Duration.ofSeconds(5), new LlmUsageWriteQueue.RetrySettings(3, 50))) {
                assertThat(limited.submit(() -> durable.recordDeferred(
                                discarded,
                                "caller",
                                model,
                                false,
                                System.currentTimeMillis(),
                                61_000,
                                false,
                                null,
                                null,
                                null)))
                        .isTrue();
                assertThat(limited.submit(next::countDown)).isTrue();
                assertThat(next.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(connectionAttempts).hasValue(4);
                assertThat(failureMetrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
            }
            switching.invalid = false;
            assertThat(new JdbcLlmUsageStore(readerDb)
                            .aggregate(team, "caller", model.id())
                            .attempts())
                    .isEqualTo(2);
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
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            if (dialect != StandardDatabaseDialect.H2) verifyAuthenticationRecovery(db, replica, url, user, password);
            verifyAsyncUsageAcrossPools(db, replica);
            if (dialect != StandardDatabaseDialect.H2) {
                LlmStreamUsageHttpTest.verifyExternal(db);
                LlmUploadBillingTest.verify(db);
                for (String mode : List.of("memory", "database")) {
                    for (String exclusion : List.of("false", "true"))
                        LlmEstimatedQuotaTest.exercise(
                                db,
                                Map.of(
                                        "CLEVER_LLM_ACCOUNTING_MODE",
                                        mode,
                                        "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE",
                                        exclusion));
                }
            }
            String requestId = UUID.randomUUID().toString();
            var team = new JdbcIdentityStore(db)
                    .createTeam("usage-" + requestId, "", null, List.of())
                    .id();
            var model = new LlmRegistry.Model("model-a", team, "chat", "provider-a", "vendor-model", true, 1);
            var first = new LlmUsageStore.Key(requestId, 1);
            var retry = new LlmUsageStore.Key(requestId, 2);
            var writer = new JdbcLlmUsageStore(db);
            var reader = new JdbcLlmUsageStore(replica);
            var counts = new LlmUsageStore.Counts(8, 3, 2L, 11, 4L);
            exerciseCallerCaseSpend(db, writer, reader);
            assertThat(writer.begin(first, "caller-a", model, true, 1)).isTrue();
            assertThat(reader.begin(first, "caller-a", model, true, 1)).isFalse();
            assertThat(reader.aggregate(team, null, null).pending()).isOne();
            var gate = new CountDownLatch(1);
            var one = threads.submit(() -> {
                gate.await();
                return writer.finish(first, CLIENT_CLOSED, null, 14L, null);
            });
            var two = threads.submit(() -> {
                gate.await();
                return reader.finish(first, CLIENT_CLOSED, null, 14L, null);
            });
            gate.countDown();
            assertThat(one.get()).isNotEqualTo(two.get());
            assertThat(writer.begin(retry, "caller-a", model, false, 2)).isTrue();
            assertThat(reader.finish(retry, SUCCESS, counts, 50L, 30L)).isTrue();
            assertThat(writer.finish(retry, SUCCESS, counts, 500L, 300L)).isFalse();
            var a = reader.aggregate(team, "caller-a", "model-a");
            assertThat(a.requests()).isOne();
            assertThat(a.attempts()).isEqualTo(2);
            assertThat(a.incomplete()).isOne();
            assertThat(a.clientClosed()).isOne();
            assertThat(a.reported()).isOne();
            assertThat(a.firstContentEvents()).isOne();
            assertThat(a.input()).isEqualByComparingTo("8");
            assertThat(a.output()).isEqualByComparingTo("3");
            assertThat(a.cached()).isEqualByComparingTo("2");
            assertThat(a.cacheCreation()).isEqualByComparingTo("4");
            assertThat(a.total()).isEqualByComparingTo("11");
            assertThat(reader.aggregate(team, "other", null).requests()).isZero();
            assertThat(reader.aggregate(team, null, "other").requests()).isZero();
            assertThat(reader.aggregate("other", "caller-a", "model-a").total()).isNull();
            var recent = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            long recentStarted = System.currentTimeMillis();
            assertThat(writer.begin(recent, "caller-a", model, true, recentStarted))
                    .isTrue();
            assertThat(reader.finish(recent, SUCCESS, counts, 52L, 31L)).isTrue();
            try (var c = db.getConnection();
                    var update = c.prepareStatement(
                            "UPDATE clever_llm_usage SET route_started_ms=NULL WHERE request_id IN (?,?)")) {
                update.setString(1, requestId);
                update.setString(2, recent.requestId());
                assertThat(update.executeUpdate()).isEqualTo(3);
            }
            assertThat(reader.diagnostics(team, requestId)).isEmpty();
            assertThat(reader.aggregate(team, "caller-a", "model-a").attempts()).isEqualTo(3);
            assertThat(reader.diagnostics("other", recent.requestId())).isEmpty();
            assertThat(reader.diagnostics(team, recent.requestId()))
                    .containsExactly(new LlmUsageStore.Attempt(
                            1,
                            null,
                            "chat",
                            "provider-a",
                            "vendor-model",
                            null,
                            true,
                            recentStarted,
                            "SUCCESS",
                            "provider_reported",
                            52L,
                            31L,
                            8L,
                            3L,
                            11L,
                            null));
            try (var c = replica.getConnection();
                    var q = c.prepareStatement(
                            "SELECT alias_name,provider_id,provider_model,duration_ns,first_content_ns FROM clever_llm_usage WHERE request_id=? AND attempt_no=2")) {
                q.setString(1, requestId);
                try (var r = q.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getString(1)).isEqualTo("chat");
                    assertThat(r.getString(2)).isEqualTo("provider-a");
                    assertThat(r.getString(3)).isEqualTo("vendor-model");
                    assertThat(r.getLong(4)).isEqualTo(50L);
                    assertThat(r.getLong(5)).isEqualTo(30L);
                }
            }
            exerciseRouteExplanation(db, writer, reader, team, recent.requestId());
            exerciseEstimates(db, writer, reader, team);
            exerciseSpending(db, writer, reader, threads, team, counts);
            exercisePostedSpend(db, writer, reader, threads);
            exercisePostingLimit(db, writer, reader, threads);
            exerciseAsyncDatabaseAccountingStrategy(db, replica);
            exerciseAudioSpend(db, writer, reader);
            exerciseScopedBudgets(db, writer, reader, threads);
            exerciseQuarterlyBudgets(db, writer, reader);
            exerciseConditionalBudgets(db, writer, reader, threads);
            exerciseProviderTagBudgets(db, replica, writer, reader);
            exerciseAccountAndMemberBudgets(db, replica, writer, reader);
            exercisePerMemberBudgets(db, writer, reader);
            exerciseRoutingSignals(db, replica, writer, reader, counts);
            exerciseAccountAttribution(db, writer, reader, counts);
            exerciseIdentityUsage(db, writer, reader, team);
        }
    }

    @Test
    void identityUsageRequiresOneBoundedTeamSelector() {
        var db = new HikariConfig();
        db.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID());
        String team = UUID.randomUUID().toString();
        String id = UUID.randomUUID().toString();
        try (var pool = new HikariDataSource(db)) {
            var store = new JdbcLlmUsageStore(pool);
            for (String bad : new String[] {null, LlmRegistry.PLATFORM, "@Platform", "team"}) {
                assertThatThrownBy(() -> store.identityUsage(bad, 0, 1, null, USER, 1))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            for (int limit : List.of(0, 1002)) {
                assertThatThrownBy(() -> store.identityUsage(team, 0, 1, null, USER, limit))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            for (long[] range : List.of(
                    new long[] {-1, 1}, new long[] {0, 0}, new long[] {0, 86_400_001}, new long[] {0, 253402300800000L
                    })) {
                assertThatThrownBy(() -> store.identityUsage(team, range[0], range[1], null, USER, 1))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThatThrownBy(() -> store.identityUsage(team, 0, 0, "bad", USER, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.identityUsage(team, 1, 2, id, USER, 1))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.identityUsage(team, 0, 2, id, USER, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static void exerciseIdentityUsage(
            HikariDataSource db, JdbcLlmUsageStore writer, LlmUsageStore reader, String otherTeam) throws Exception {
        String request = UUID.randomUUID().toString();
        String team = new JdbcIdentityStore(db)
                .createTeam("attribution-" + request, "", null, List.of())
                .id();
        var model = new LlmRegistry.Model("attribution-model", team, "chat", "provider", "wire", true, 1);
        String alice = "a".repeat(64), bob = "b".repeat(64), local = "c".repeat(64);
        String issuer = "d".repeat(64), mapping = "e".repeat(64);
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 0, 60_000, null);
        var mapped = route.withAttribution(new LlmUsageAttribution(alice, issuer, mapping));
        var other = route.withAttribution(new LlmUsageAttribution(bob, issuer, mapping));
        var reported = new LlmUsageStore.Counts(8, 3, 2L, 11);
        var estimate = new LlmUsageStore.Counts(5, 2, null, 7, null, true);

        var first = new LlmUsageStore.Key(request, 1);
        assertThat(writer.beginRouted(first, "shared", model, false, 100, 60_000, false, mapped))
                .isTrue();
        assertThat(writer.finish(first, SUCCESS, reported, 30, null)).isTrue();
        var retry = new LlmUsageStore.Key(request, 2);
        writer.recordDeferred(retry, "shared", model, true, 101, 60_000, false, mapped, null, null);
        // Replaying an existing admission must never substitute a different identity.
        writer.recordDeferred(retry, "shared", model, true, 101, 60_000, false, other, null, null);
        assertThat(writer.finish(retry, CLIENT_CLOSED, estimate, 33, null)).isTrue();

        var second = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.beginRouted(second, "shared", model, false, 102, 60_000, false, other))
                .isTrue();
        assertThat(writer.finish(second, SUCCESS, estimate, 20, null)).isTrue();
        var direct = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.beginRouted(
                        direct,
                        "direct",
                        model,
                        false,
                        102,
                        60_000,
                        false,
                        route.withAttribution(new LlmUsageAttribution(alice, issuer, null))))
                .isTrue();
        assertThat(writer.finish(direct, SUCCESS, reported, 40, null)).isTrue();
        var member = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.beginRouted(
                        member,
                        "local",
                        model,
                        true,
                        103,
                        60_000,
                        false,
                        route.withAttribution(new LlmUsageAttribution(local, null, null))))
                .isTrue();
        assertThat(writer.finish(member, CLIENT_CLOSED, reported, 25, null)).isTrue();
        var missing = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(missing, "shared", model, false, 103)).isTrue();
        assertThat(writer.finish(missing, SUCCESS, reported, 25, null)).isTrue();
        var outside = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.beginRouted(outside, "shared", model, false, 104, 60_000, false, mapped))
                .isTrue();
        assertThat(writer.finish(outside, SUCCESS, reported, 25, null)).isTrue();

        var rows = reader.identityUsage(team, 100, 104, null, IDENTITY, 1001);
        assertThat(rows)
                .extracting(
                        IdentityUsage::userKey,
                        IdentityUsage::issuerKey,
                        IdentityUsage::mappingKey,
                        IdentityUsage::attempts)
                .containsExactly(
                        tuple(null, null, null, 1L),
                        tuple(alice, issuer, null, 1L),
                        tuple(alice, issuer, mapping, 2L),
                        tuple(bob, issuer, mapping, 1L),
                        tuple(local, null, null, 1L));
        assertThat(rows.get(2).toString()).doesNotContain(alice, issuer, mapping);
        assertThat(reader.identityUsage(team, 100, 104, null, IDENTITY, 2)).isEqualTo(rows.subList(0, 2));
        assertThat(reader.identityUsage(team, 0, 0, request, IDENTITY, 10)).containsExactly(rows.get(2));
        assertThat(reader.identityUsage(otherTeam, 0, 0, request, IDENTITY, 10)).isEmpty();
        var users = reader.identityUsage(team, 100, 104, null, USER, 10);
        assertThat(users)
                .extracting(IdentityUsage::userKey, IdentityUsage::requests, IdentityUsage::attempts)
                .containsExactly(tuple(null, 1L, 1L), tuple(alice, 2L, 3L), tuple(bob, 1L, 1L), tuple(local, 1L, 1L));
        var user = users.get(1);
        assertThat(user.issuerKey()).isNull();
        assertThat(user.mappingKey()).isNull();
        assertThat(user.reported()).isEqualTo(2);
        assertThat(user.estimated()).isOne();
        assertThat(user.input()).isEqualByComparingTo("16");
        assertThat(user.output()).isEqualByComparingTo("6");
        assertThat(user.total()).isEqualByComparingTo("22");
        assertThat(user.estimatedTotal()).isEqualByComparingTo("7");
        assertThat(users.get(2).total()).isEqualByComparingTo("0");
        // Closing the client stream does not undo provider usage already received.
        assertThat(users.get(3).reported()).isOne();
        assertThat(users.get(3).input()).isEqualByComparingTo("8");
        assertThat(users.get(3).output()).isEqualByComparingTo("3");
        assertThat(users.get(3).total()).isEqualByComparingTo("11");
        var interrupted = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.beginRouted(interrupted, "shared", model, true, 105, 60_000, false, mapped))
                .isTrue();
        assertThat(writer.finish(interrupted, CLIENT_CLOSED, null, 15, null)).isTrue();
        var zero = new LlmUsageStore.Key(interrupted.requestId(), 2);
        assertThat(writer.beginRouted(zero, "shared", model, true, 106, 60_000, false, mapped))
                .isTrue();
        assertThat(writer.finish(zero, UPSTREAM_ERROR, new LlmUsageStore.Counts(0, 0, null, 0), 12, null))
                .isTrue();
        var interruptedReport = reader.identityUsage(team, 0, 0, interrupted.requestId(), USER, 1)
                .getFirst();
        assertThat(interruptedReport.attempts()).isEqualTo(2);
        assertThat(interruptedReport.reported()).isOne();
        assertThat(interruptedReport.estimated()).isZero();
        assertThat(interruptedReport.total()).isEqualByComparingTo("0");
        assertThat(reader.identityUsage(team, 100, 104, null, ISSUER, 10))
                .extracting(
                        IdentityUsage::issuerKey,
                        IdentityUsage::userKey,
                        IdentityUsage::attempts,
                        IdentityUsage::estimated)
                .containsExactly(tuple(null, null, 2L, 0L), tuple(issuer, null, 4L, 2L));
        assertThat(reader.identityUsage(team, 100, 104, null, MAPPING, 10))
                .extracting(
                        IdentityUsage::issuerKey,
                        IdentityUsage::mappingKey,
                        IdentityUsage::requests,
                        IdentityUsage::attempts)
                .containsExactly(
                        tuple(null, null, 2L, 2L), tuple(issuer, null, 1L, 1L), tuple(issuer, mapping, 2L, 3L));
        var queued = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                var prices = new LlmPriceSnapshot(writer);
                var async = new LlmAsyncUsageStore(writer, queue, prices)) {
            assertThat(async.beginRoutedAdmission(
                                    queued,
                                    "shared",
                                    model,
                                    false,
                                    System.currentTimeMillis(),
                                    60_000,
                                    false,
                                    other,
                                    null)
                            .admitted())
                    .isTrue();
            assertThat(async.finish(queued, SUCCESS, reported, 21, null)).isTrue();
        }
        var persisted = reader.identityUsage(team, 0, 0, queued.requestId(), IDENTITY, 1);
        assertThat(persisted)
                .extracting(IdentityUsage::userKey, IdentityUsage::issuerKey, IdentityUsage::mappingKey)
                .containsExactly(tuple(bob, issuer, mapping));
        assertThat(persisted.getFirst().total()).isEqualByComparingTo("11");
        try (var c = db.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_llm_usage SET attribution_mapping_key=? WHERE request_id=? AND attempt_no=1")) {
            update.setString(1, "sensitive-value");
            update.setString(2, request);
            assertThat(update.executeUpdate()).isOne();
            try {
                assertThatThrownBy(() -> reader.identityUsage(team, 0, 0, request, IDENTITY, 10))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Invalid stored usage attribution key");
            } finally {
                update.setString(1, mapping);
                assertThat(update.executeUpdate()).isOne();
            }
        }
        exerciseReportedSpend(db, writer, reader, team, mapped);
    }

    private static void exerciseReportedSpend(
            HikariDataSource db,
            LlmUsageStore writer,
            LlmUsageStore reader,
            String team,
            LlmRoutingSignal.Attempt route)
            throws Exception {
        var provider = UUID.randomUUID().toString();
        new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()))
                .createProvider(
                        new LlmRegistry.Provider(
                                provider, team, "reasoning", "https://example.invalid/v1", "openai", true, false, 0),
                        null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "reasoning", true, 1);
        var usd = LlmSpendStore.Currency.USD;
        var price = new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
        writer.spend().replacePricing(provider, model.providerModel(), 0, price);
        var split = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var inclusive = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var interrupted = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        for (var key : List.of(split, inclusive, interrupted)) {
            assertThat(writer.beginRouted(
                            key, "shared", model, !key.equals(split), System.currentTimeMillis(), 60_000, false, route))
                    .isTrue();
        }
        // Repricing an in-flight attempt must not change the rate captured at admission.
        writer.spend()
                .replacePricing(
                        provider,
                        model.providerModel(),
                        1,
                        new LlmSpendStore.Price(usd, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE));
        var counts = OpenAiChatJson.JSON
                .createObjectNode()
                .put("prompt_tokens", 100)
                .put("completion_tokens", 20)
                .put("total_tokens", 150);
        counts.putObject("completion_tokens_details").put("reasoning_tokens", 30);
        assertThat(writer.finish(split, SUCCESS, OpenAiChatJson.reported(counts), 15, null))
                .isTrue();
        counts.put("completion_tokens", 50);
        assertThat(writer.finish(inclusive, SUCCESS, OpenAiChatJson.reported(counts), 20, null))
                .isTrue();
        var reported = new LlmUsageStore.Counts(90, 10, null, 100);
        assertThat(writer.finish(interrupted, CLIENT_CLOSED, reported, 20, null))
                .isTrue();
        assertThat(reader.finish(interrupted, CLIENT_CLOSED, reported, 20, null))
                .isFalse();
        var user = reader.identityUsage(team, 0, 0, interrupted.requestId(), IDENTITY, 1)
                .getFirst();
        assertThat(user.reported()).isOne();
        assertThat(user.total()).isEqualByComparingTo("100");
        var aggregate = reader.aggregate(team, "shared", model.id(), provider);
        assertThat(aggregate.incomplete()).isOne();
        assertThat(aggregate.total()).isEqualByComparingTo("400");
        assertThat(aggregate.output()).isEqualByComparingTo("110");
        assertThat(reader.spend().totals(team, null, model.id(), provider))
                .singleElement()
                .satisfies(totals -> assertThat(totals.estimated()).isEqualByComparingTo("0.000400"));
    }

    /**
     * The gateway selects {@code LlmAsyncUsageStore.database(...)} (the transactional database accounting
     * strategy returned by {@link LlmAsyncUsageStore#fromSystem}) when {@code CLEVER_LLM_ACCOUNTING_MODE=database}.
     * This exercises that strategy end to end on the real engine: admission persists the durable hold before
     * settlement, two replicas over one database enforce a single shared budget, and the ledger and budget
     * reconcile exactly to the admitted traffic.
     */
    private static void exerciseAsyncDatabaseAccountingStrategy(HikariDataSource db, HikariDataSource replica)
            throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("async-db-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "async-db", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "wire", true, 0);
        registry.createModel(model);
        var spend = new JdbcLlmUsageStore(db).spend();
        spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.valueOf(6)));
        var left = new JdbcLlmUsageStore(db);
        var right = new JdbcLlmUsageStore(replica);
        var metrics = PlatformRuntimeMetrics.disabled();
        int attempts = 16;
        var admitted = new AtomicInteger();
        var budgetDenials = new AtomicInteger();
        var holdsAtAdmission = new AtomicInteger();
        var unexpected = java.util.Collections.synchronizedList(new ArrayList<String>());
        var admittedKeys = java.util.Collections.synchronizedList(new ArrayList<LlmUsageStore.Key>());
        try (var queueA = new LlmUsageWriteQueue(metrics);
                var queueB = new LlmUsageWriteQueue(metrics);
                var pricesA = new LlmPriceSnapshot(left);
                var pricesB = new LlmPriceSnapshot(right);
                var storeA = LlmAsyncUsageStore.database(left, queueA, pricesA);
                var storeB = LlmAsyncUsageStore.database(right, queueB, pricesB);
                var pool = Executors.newFixedThreadPool(attempts)) {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < attempts; i++) {
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                var store = i % 2 == 0 ? storeA : storeB;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        if (store.begin(key, "caller", model, false, System.currentTimeMillis(), 60_000)) {
                            admitted.incrementAndGet();
                            admittedKeys.add(key);
                            // Database accounting reserves the durable spend quote inside admission.
                            try (var c = replica.getConnection();
                                    var s = c.prepareStatement(
                                            "SELECT COUNT(*) FROM clever_llm_spend WHERE request_id=? AND quote_state='pending'")) {
                                s.setString(1, key.requestId());
                                try (var r = s.executeQuery()) {
                                    r.next();
                                    if (r.getInt(1) == 1) holdsAtAdmission.incrementAndGet();
                                }
                            }
                        } else {
                            // A freshly generated key cannot be a duplicate, so any false is not a budget denial.
                            unexpected.add("begin-false");
                        }
                    } catch (LlmSpendStore.Exceeded denied) {
                        budgetDenials.incrementAndGet();
                    } catch (Exception failure) {
                        unexpected.add(failure.getClass().getSimpleName() + ":" + failure.getMessage());
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) f.get(60, TimeUnit.SECONDS);
            pool.shutdown();
            // Every outcome is classified: admit or LlmSpendStore.Exceeded, nothing else.
            assertThat(unexpected)
                    .as("outcomes other than admitted or LlmSpendStore.Exceeded")
                    .isEmpty();
            assertThat(admitted.get()).isEqualTo(6);
            assertThat(budgetDenials.get()).isEqualTo(10);
            assertThat(admitted.get() + budgetDenials.get()).isEqualTo(attempts);
            // Every admission held a durable, pending quote at admission time.
            assertThat(holdsAtAdmission.get()).isEqualTo(6);
            // Database accounting settles synchronously; settle each admitted attempt via one replica.
            for (var key : admittedKeys) {
                assertThat(storeA.finish(key, SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5), 10, null))
                        .isTrue();
            }
        }
        // Ledger reconciliation read back directly; settlement is already committed, no drain needed.
        var ledger = new JdbcLlmUsageStore(db).aggregate(team, null, null);
        assertThat(ledger.requests()).isEqualTo(6);
        assertThat(ledger.attempts()).isEqualTo(6);
        assertThat(ledger.succeeded()).isEqualTo(6);
        assertThat(ledger.pending()).isZero();
        assertThat(ledger.total()).isEqualByComparingTo("30");
        var totals = spend.budget(team).totals();
        assertThat(totals.estimated()).isEqualByComparingTo("0.00003");
        assertThat(totals.held()).isZero();
        assertThat(totals.uncertain()).isZero();
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT COUNT(*),COALESCE(SUM(estimated_amount),0) FROM clever_llm_spend WHERE team_id=? AND quote_state='estimated'")) {
            s.setString(1, team);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).isEqualTo(6);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("0.00003");
            }
        }
    }

    private static void exerciseAudioSpend(HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("audio-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var provider = UUID.randomUUID().toString();
        new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()))
                .createProvider(
                        new LlmRegistry.Provider(
                                provider, team, "audio", "https://example.invalid/v1", "alibaba", true, false, 0),
                        null);
        var model = new LlmRegistry.Model(
                UUID.randomUUID().toString(),
                team,
                "audio",
                provider,
                "fun-asr",
                true,
                1,
                LlmRegistry.Capability.FUN_ASR);
        var usd = LlmSpendStore.Currency.USD;
        var spend = writer.spend();
        var budget = reader.spend();
        var hold = new BigDecimal("0.5");
        var audio = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.FUN_ASR, 1, 60_000, null);
        budget.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
        spend.replacePricing(
                model.providerId(),
                model.providerModel(),
                0,
                new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ZERO, hold));
        assertThatThrownBy(() -> admitRoute(writer, model, audio, true))
                .isInstanceOf(LlmSpendStore.PriceRequired.class);
        var original =
                new LlmSpendStore.Price(usd, BigDecimal.ZERO, null, BigDecimal.ZERO, hold, new BigDecimal("0.20"));
        spend.replacePricing(model.providerId(), model.providerModel(), 1, original);
        assertThat(reader.spend()
                        .pricing(model.providerId(), model.providerModel())
                        .price())
                .isEqualTo(original);
        var pending = admitRoute(writer, model, audio, false);
        assertThat(budget.budget(team).totals().held()).isEqualByComparingTo(hold);
        spend.replacePricing(
                model.providerId(),
                model.providerModel(),
                2,
                new LlmSpendStore.Price(usd, BigDecimal.ZERO, null, BigDecimal.ZERO, hold, new BigDecimal("0.40")));
        assertThatThrownBy(() -> admitRoute(
                        reader,
                        model,
                        new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.FUN_ASR, 1, 60_000, 2L),
                        false))
                .isInstanceOf(LlmSpendStore.PriceChanged.class);
        assertThat(reader.finishAudio(pending, CLIENT_CLOSED, 1250L, 1, null, false))
                .isTrue();
        assertThat(writer.finishAudio(pending, SUCCESS, 5000L, 1, null, false)).isFalse();
        var refunded = admitRoute(reader, model, audio, false);
        assertThat(writer.finishAudio(refunded, UPSTREAM_ERROR, null, 1, null, true))
                .isTrue();
        assertThat(budget.budget(team).totals().estimated()).isEqualByComparingTo("0.25");
        assertThat(budget.budget(team).totals().charged()).isEqualByComparingTo("0.25");
        var unknown = admitRoute(reader, model, audio, false);
        assertThat(writer.finishAudio(unknown, UPSTREAM_ERROR, null, 1, null, false))
                .isTrue();
        assertThat(budget.budget(team).totals().uncertain()).isEqualByComparingTo(hold);
        assertThatThrownBy(() -> admitRoute(writer, model, audio, false)).isInstanceOf(LlmSpendStore.Exceeded.class);
        var usage = reader.aggregate(team, null, model.id());
        assertThat(usage.attempts()).isEqualTo(3);
        assertThat(usage.total()).isNull();
        assertThat(usage.audioDurationMillis()).isEqualByComparingTo("1250");
    }

    private static void exerciseAccountAttribution(
            HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, LlmUsageStore.Counts counts)
            throws Exception {
        String request = UUID.randomUUID().toString();
        String team = new JdbcIdentityStore(db)
                .createTeam("accounts-" + request, "", null, List.of())
                .id();
        String primary = UUID.randomUUID().toString();
        String secondary = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        primary, team, "accounts", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", primary, "wire", true, 0);
        registry.createModel(model);
        var first = new LlmUsageStore.Key(request, 1);
        var retry = new LlmUsageStore.Key(request, 2);
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 0, 60_000, null);
        assertThat(writer.beginRouted(
                        first, "caller", model, false, System.currentTimeMillis(), 60_000, false, route, primary))
                .isTrue();
        assertThat(reader.finish(first, UPSTREAM_ERROR, null, 25L, null, true)).isTrue();

        new JdbcLlmQuotaStore(db)
                .replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(null, null, null, 100L));
        assertThat(reader.beginRouted(
                        retry, "caller", model, false, System.currentTimeMillis(), 60_000, false, route, secondary))
                .isTrue();
        assertThat(writer.diagnostics(team, request))
                .extracting(LlmUsageStore.Attempt::accountId)
                .containsExactly(primary, secondary);
        assertThat(writer.finish(retry, SUCCESS, counts, 50L, 30L)).isTrue();
        assertThat(reader.finish(retry, SUCCESS, counts, 55L, 31L)).isFalse();
        var aggregate = reader.aggregate(team, "caller", model.id(), primary);
        assertThat(aggregate.requests()).isOne();
        assertThat(aggregate.attempts()).isEqualTo(2);
        assertThat(aggregate.total()).isEqualByComparingTo(Long.toString(counts.total()));
    }

    private static void exerciseRouteExplanation(
            HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, String team, String requestId)
            throws Exception {
        String callerId = UUID.randomUUID().toString();
        String owner = UUID.randomUUID().toString();
        long now = Instant.now().getEpochSecond();
        new JdbcApiTokenStore(db)
                .create(new ApiTokenRecord(
                        callerId,
                        owner,
                        "llm-route-explanation",
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 3600,
                        null));
        String identityKey = "1".repeat(64);
        var explanation = new LlmUsageStore.RouteExplanation(
                "chat",
                "failover",
                200,
                LlmUsageStore.GUARDED_STREAM_PENDING,
                List.of(new LlmUsageStore.RouteSkip("primary", "target_cooldown")),
                List.of(new LlmUsageStore.RouteAttemptFailure(1, "upstream_rate_limited")));
        var explanationOwner = new LlmUsageStore.ExplanationOwner(team, callerId, identityKey, true);
        // An early completion cannot create or modify a future explanation.
        writer.finishGuardedStreamExplanation(explanationOwner, requestId, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        writer.saveExplanation(requestId, explanationOwner, explanation);
        // A retry after a lost commit response is accepted only for the identical owner and content.
        reader.saveExplanation(requestId, explanationOwner, explanation);
        assertThatThrownBy(() -> reader.saveExplanation(
                        requestId,
                        new LlmUsageStore.ExplanationOwner(
                                team, UUID.randomUUID().toString(), identityKey, true),
                        explanation))
                .isInstanceOf(SQLException.class);
        reader.finishGuardedStreamExplanation(
                new LlmUsageStore.ExplanationOwner(team, UUID.randomUUID().toString(), identityKey, true),
                requestId,
                LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        reader.finishGuardedStreamExplanation(
                new LlmUsageStore.ExplanationOwner(team, callerId, "2".repeat(64), true),
                requestId,
                LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        reader.finishGuardedStreamExplanation(
                new LlmUsageStore.ExplanationOwner(team, callerId, identityKey, false),
                requestId,
                LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        assertThat(reader.explanation(team, requestId, identityKey, null)).isEqualTo(explanation);
        assertThatThrownBy(() -> reader.saveExplanation(
                        requestId,
                        explanationOwner,
                        new LlmUsageStore.RouteExplanation(
                                "other",
                                "failover",
                                200,
                                LlmUsageStore.GUARDED_STREAM_PENDING,
                                explanation.skips(),
                                explanation.attemptFailures())))
                .isInstanceOf(SQLException.class);
        assertThat(reader.explanation(team, requestId, null, null)).isEqualTo(explanation);
        assertThat(reader.explanation(team, requestId, identityKey, null)).isEqualTo(explanation);
        String legacyId = UUID.randomUUID().toString();
        writer.saveExplanation(legacyId, explanationOwner, explanation);
        var releaseLegacy = new CountDownLatch(1);
        var legacyEntered = new CountDownLatch(1);
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                var prices = new LlmPriceSnapshot((JdbcLlmUsageStore) writer);
                var async = new LlmAsyncUsageStore((JdbcLlmUsageStore) writer, queue, prices)) {
            queue.submitLocal(legacyId, () -> {
                legacyEntered.countDown();
                try {
                    if (!releaseLegacy.await(5, TimeUnit.SECONDS)) throw new SQLException("timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException(interrupted);
                }
            });
            assertThat(legacyEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // No owner is present in async's local cache; preserve scope-only durable behavior.
            async.finishGuardedStreamExplanation(team, legacyId, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
            assertThat(reader.explanation(team, legacyId, identityKey, null)).isEqualTo(explanation);
            releaseLegacy.countDown();
            queue.close();
            assertThat(reader.explanation(team, legacyId, identityKey, null).reason())
                    .isEqualTo("guardrail_blocked");
        } finally {
            releaseLegacy.countDown();
        }
        var owned = ((JdbcLlmUsageStore) reader).ownedExplanation(team, requestId, identityKey);
        assertThat(owned.value()).isEqualTo(explanation);
        assertThat(owned.remainingMillis())
                .isBetween(1L, java.time.Duration.ofHours(24).toMillis());
        assertThat(((JdbcLlmUsageStore) reader).ownedExplanation(team, requestId, "2".repeat(64)))
                .isNull();
        assertThat(reader.explanation(team, requestId, null, owner)).isEqualTo(explanation);
        assertThat(reader.explanation(team, requestId, "2".repeat(64), null)).isNull();
        assertThat(reader.explanation(team, requestId, null, UUID.randomUUID().toString()))
                .isNull();
        assertThat(reader.explanation("other", requestId, identityKey, null)).isNull();

        var attempts = reader.explanationAttempts(team, requestId);
        assertThat(attempts).extracting(LlmUsageStore.Attempt::outcome).containsExactly("SUCCESS");
        reader.finishGuardedStreamExplanation(
                LlmRegistry.PLATFORM, requestId, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        assertThat(writer.explanation(team, requestId, identityKey, null)).isEqualTo(explanation);

        reader.finishGuardedStreamExplanation(explanationOwner, requestId, LlmUsageStore.GuardedStreamOutcome.BLOCKED);
        var blocked = writer.explanation(team, requestId, identityKey, null);
        assertThat(blocked.reason()).isEqualTo("guardrail_blocked");
        assertThat(blocked).usingRecursiveComparison().ignoringFields("reason").isEqualTo(explanation);
        writer.finishGuardedStreamExplanation(team, requestId, LlmUsageStore.GuardedStreamOutcome.COMPLETED);
        assertThat(reader.explanation(team, requestId, identityKey, null)).isEqualTo(blocked);
        assertThat(reader.explanationAttempts(team, requestId)).isEqualTo(attempts);

        try (var c = db.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_llm_route_explanation SET recorded_ms=0 WHERE request_id=?")) {
            update.setString(1, requestId);
            assertThat(update.executeUpdate()).isOne();
        }
        assertThat(reader.explanation(team, requestId, identityKey, null)).isNull();
        assertThat(((JdbcLlmUsageStore) reader).ownedExplanation(team, requestId, identityKey))
                .isNull();
        assertThat(reader.purgeExpiredExplanations()).isGreaterThanOrEqualTo(1);
        try (var c = db.getConnection();
                var row = c.prepareStatement("SELECT 1 FROM clever_llm_route_explanation WHERE request_id=?")) {
            row.setString(1, requestId);
            try (var result = row.executeQuery()) {
                assertThat(result.next()).isFalse();
            }
        }
        assertThat(reader.diagnostics(team, requestId)).hasSize(1);
    }

    private static void exerciseEstimates(HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, String team)
            throws Exception {
        String provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "estimates", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "estimated", provider, "gpt-4o", true, 0);
        registry.createModel(model);
        new JdbcLlmQuotaStore(db)
                .replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(null, null, null, 100L));
        String request = UUID.randomUUID().toString();
        var complete = new LlmUsageStore.Key(request, 1);
        var cutoff = new LlmUsageStore.Key(request, 2);
        var estimate = new LlmUsageStore.Counts(12, 4, null, 16, null, true);
        for (var key : List.of(complete, cutoff)) {
            assertThat(writer.begin(key, "estimated-caller", model, true, System.currentTimeMillis()))
                    .isTrue();
            var outcome = key.equals(complete) ? SUCCESS : CLIENT_CLOSED;
            assertThat(reader.finish(key, outcome, estimate, 500, 25L)).isTrue();
            assertThat(writer.finish(key, outcome, estimate, 501, 26L)).isFalse();
        }
        var report = reader.aggregate(team, "estimated-caller", model.id(), model.providerId());
        assertThat(report.requests()).isOne();
        assertThat(report.reported()).isZero();
        assertThat(report.incomplete()).isOne();
        assertThat(report.total()).isEqualByComparingTo("32");
        assertThat(report.cached()).isNull();
        assertThat(report.estimates().successful()).isOne();
        assertThat(report.estimates().attempts()).isEqualTo(2);
        assertThat(report.estimates().input()).isEqualByComparingTo("24");
        assertThat(report.estimates().output()).isEqualByComparingTo("8");
        assertThat(report.estimates().total()).isEqualByComparingTo("32");
        try (var c = db.getConnection();
                var q = c.prepareStatement(
                        "SELECT day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            q.setString(1, team);
            q.setString(2, model.id());
            try (var rows = q.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBigDecimal(1)).isEqualByComparingTo("32");
            }
        }
    }

    private static void exercisePostedSpend(
            HikariDataSource db, JdbcLlmUsageStore writer, LlmUsageStore reader, ExecutorService threads)
            throws Exception {
        var model = pricedTeam(db, writer);
        String team = model.teamId();
        var spend = writer.spend();
        var peer = reader.spend();
        var usd = LlmSpendStore.Currency.USD;
        var quarter = new LlmUsageStore.Counts(1, 0, null, 1);
        var held = budgetAttempt();
        assertThat(writer.begin(held, "caller", model, false, 0)).isTrue();
        var pricing = spend.pricing(model.providerId(), model.providerModel());
        var now = System.currentTimeMillis();
        // Keep one expired hold and append terminal quotes through the deferred writer.
        try (var c = db.getConnection();
                var expire =
                        c.prepareStatement("UPDATE clever_llm_spend SET hold_until=admitted_ms WHERE request_id=?")) {
            expire.setString(1, held.requestId());
            assertThat(expire.executeUpdate()).isOne();
        }
        for (int i = 0; i < 64; i++) {
            var key = budgetAttempt();
            writer.recordDeferred(key, "caller", model, false, now, 1000, false, null, null, pricing);
            if (i < 4) assertThat(reader.finish(key, SUCCESS, quarter, 1, null)).isTrue();
            else
                assertThat(reader.finish(key, UPSTREAM_ERROR, null, 1, null, i != 4))
                        .isTrue();
        }
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("3");
        assertPosting(db, team, 0, "0");

        // A provider refusal must leave both the markers and the team amount untouched.
        var scope = LlmSpendStore.Scope.PROVIDER;
        var block = LlmSpendStore.Enforcement.BLOCK;
        spend.replaceScopedBudget(
                team,
                scope,
                model.providerId(),
                new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, block, List.of()));
        assertThat(allowed(reader, budgetAttempt(), model)).isFalse();
        assertPosting(db, team, 0, "0");
        spend.replaceScopedBudget(
                team, scope, model.providerId(), new LlmSpendStore.ScopedBudget(1, usd, null, block, List.of()));
        var later = budgetAttempt();
        assertThat(allowed(reader, later, model)).isTrue();
        assertPosting(db, team, 64, "2");
        assertThat(spend.budget(team).totals().charged()).isEqualByComparingTo("4");

        // Changing the exact window must include the previous batch and exclude the
        // two open holds from the subtotal. A late estimate uses the original price.
        spend.replacePricing(
                model.providerId(),
                model.providerModel(),
                1,
                new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var terms = new LlmSpendStore.Budget(1, usd, new BigDecimal("4.25"), LlmSpendStore.Period.MONTH, "UTC");
        peer.replaceBudget(team, terms);
        assertThat(writer.finish(held, SUCCESS, quarter, 1, null)).isTrue();
        assertThat(reader.finish(held, SUCCESS, quarter, 1, null)).isFalse();
        assertThat(spend.budget(team).totals().charged()).isEqualByComparingTo("3.25");
        var start = new CountDownLatch(1);
        var first = threads.submit(() -> {
            start.await();
            return allowed(writer, budgetAttempt(), model);
        });
        var second = threads.submit(() -> {
            start.await();
            return allowed(reader, budgetAttempt(), model);
        });
        start.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isNotEqualTo(second.get(10, TimeUnit.SECONDS));
        assertPosting(db, team, 65, "2.25");
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("4.25");
        assertThat(allowed(reader, budgetAttempt(), model)).isFalse();
        assertThat(reader.finish(later, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(allowed(writer, budgetAttempt(), model)).isTrue();
        assertThat(allowed(reader, budgetAttempt(), model)).isFalse();
        assertThat(spend.budget(team).totals().charged()).isEqualByComparingTo("4.25");
    }

    private static void exercisePostingLimit(
            HikariDataSource db, JdbcLlmUsageStore writer, LlmUsageStore reader, ExecutorService threads)
            throws Exception {
        var model = pricedTeam(db, writer);
        String team = model.teamId();
        var spend = writer.spend();
        var peer = reader.spend();
        var usd = LlmSpendStore.Currency.USD;
        var limit = new BigDecimal("18.25");
        var quarter = new LlmUsageStore.Counts(1, 0, null, 1);
        spend.replaceBudget(team, new LlmSpendStore.Budget(1, usd, limit));
        // One pending $1 hold keeps the posted subtotal from being the whole charged amount.
        var held = budgetAttempt();
        assertThat(writer.begin(held, "caller", model, false, 0)).isTrue();
        var pricing = spend.pricing(model.providerId(), model.providerModel());
        long now = System.currentTimeMillis();
        // Any subset of 64 contains every request ID and every attempt number.
        for (int i = 0; i < 13; i++) {
            String retryId = UUID.randomUUID().toString();
            for (int attempt = 1; attempt <= 5; attempt++) {
                var key = new LlmUsageStore.Key(retryId, attempt);
                writer.recordDeferred(key, "caller", model, false, now, 1000, false, null, null, pricing);
                assertThat(reader.finish(key, SUCCESS, quarter, 1, null)).isTrue();
            }
        }
        // Race the two replicas for the last dollar using distinct request keys.
        var writerKey = budgetAttempt();
        var readerKey = budgetAttempt();
        var start = new CountDownLatch(1);
        var fromWriter = threads.submit(() -> {
            start.await();
            return allowed(writer, writerKey, model);
        });
        var fromReader = threads.submit(() -> {
            start.await();
            return allowed(reader, readerKey, model);
        });
        start.countDown();
        boolean writerWon = fromWriter.get(10, TimeUnit.SECONDS);
        assertThat(fromReader.get(10, TimeUnit.SECONDS)).isNotEqualTo(writerWon);
        var second = writerWon ? writerKey : readerKey;
        var refused = writerWon ? readerKey : writerKey;
        // One warm admission posts at most 64 distinct (request ID, attempt) pairs.
        assertPosting(db, team, 64, "16");
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("18.25");
        // The loser of the race can retry, but the budget is still full.
        assertThat(allowed(reader, refused, model)).isFalse();
        assertPosting(db, team, 64, "16");
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("18.25");
        // Releasing the second hold frees budget for exactly one retry.
        assertThat(reader.finish(second, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(allowed(writer, refused, model)).isTrue();
        assertPosting(db, team, 64, "16");
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("18.25");
        // Ignoring the remaining quarter would leave exactly enough room for another dollar.
        assertThat(writer.finish(held, SUCCESS, quarter, 1, null)).isTrue();
        assertThat(allowed(reader, budgetAttempt(), model)).isFalse();
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("17.50");
    }

    private static void assertPosting(HikariDataSource db, String team, int rows, String amount) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        SELECT b.posted_amount, (SELECT COUNT(*) FROM clever_llm_spend s
                          WHERE s.team_id=b.team_id AND s.team_posted=TRUE)
                        FROM clever_llm_team_budget b WHERE b.team_id=?
                        """)) {
            s.setString(1, team);
            try (var result = s.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(result.getBigDecimal(1)).isEqualByComparingTo(amount);
                assertThat(result.getInt(2)).isEqualTo(rows);
            }
        }
    }

    private static void exerciseSpending(
            HikariDataSource db,
            LlmUsageStore writer,
            LlmUsageStore reader,
            ExecutorService threads,
            String team,
            LlmUsageStore.Counts counts)
            throws Exception {
        String providerId = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        providerId, team, "priced", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model =
                new LlmRegistry.Model(UUID.randomUUID().toString(), team, "priced", providerId, "wire/Model", true, 0);
        registry.createModel(model);
        new JdbcLlmQuotaStore(db)
                .replace(
                        team,
                        LlmQuotaStore.Scope.MODEL,
                        model.id(),
                        0,
                        new LlmQuotaStore.Limits(10L, null, null, null));
        var usd = LlmSpendStore.Currency.USD;
        var eur = LlmSpendStore.Currency.EUR;
        var spend = writer.spend();
        var peer = reader.spend();
        var price = new LlmSpendStore.Price(
                usd, new BigDecimal("100000"), new BigDecimal("50000"), new BigDecimal("200000"), BigDecimal.ONE);
        assertThat(spend.replacePricing(providerId, model.providerModel(), 0, price)
                        .version())
                .isOne();
        assertThat(peer.pricing(providerId, "wire/model").price()).isNull();
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.ONE));
        var one = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var two = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var simultaneous = new CountDownLatch(1);
        var first = threads.submit(() -> {
            simultaneous.await();
            return allowed(writer, one, model);
        });
        var second = threads.submit(() -> {
            simultaneous.await();
            return allowed(reader, two, model);
        });
        simultaneous.countDown();
        boolean firstAdmitted = first.get();
        assertThat(second.get()).isNotEqualTo(firstAdmitted);
        var admitted = firstAdmitted ? one : two;
        assertThat(peer.budget(team).totals().held()).isEqualByComparingTo(BigDecimal.ONE);
        try (var c = db.getConnection();
                var query = c.prepareStatement(
                        "SELECT requests_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            query.setString(1, team);
            query.setString(2, model.id());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isOne();
            }
        }
        spend.replacePricing(
                providerId,
                model.providerModel(),
                1,
                new LlmSpendStore.Price(eur, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE));
        assertThat(reader.finish(admitted, SUCCESS, counts, 55, null)).isTrue();
        assertThat(writer.finish(admitted, SUCCESS, counts, 56, null)).isFalse();
        var state = peer.budget(team);
        assertThat(state.totals().estimated()).isEqualByComparingTo("1.3");
        assertThat(state.totals().held()).isEqualByComparingTo("0");
        assertThat(reader.aggregate(team, null, model.id()).attempts()).isOne();
        assertThatThrownBy(() -> peer.replaceBudget(team, new LlmSpendStore.Budget(1, eur, BigDecimal.TEN)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThatThrownBy(() -> writer.begin(
                        new LlmUsageStore.Key(UUID.randomUUID().toString(), 1), "caller-a", model, false, 0))
                .isInstanceOf(LlmSpendStore.PriceRequired.class);

        // Move a recorded charge into the preceding UTC day without waiting for midnight.
        try (var c = db.getConnection();
                var update = c.prepareStatement("UPDATE clever_llm_spend SET admitted_ms=? WHERE request_id=?")) {
            update.setLong(1, state.startsAtMs() - 1);
            update.setString(2, admitted.requestId());
            assertThat(update.executeUpdate()).isOne();
        }
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        peer.replaceBudget(team, new LlmSpendStore.Budget(1, eur, BigDecimal.ONE));
        var abandoned = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(abandoned, "caller-a", model, false, 0, 1)).isTrue();
        Thread.sleep(20);
        assertThat(peer.budget(team).totals().uncertain()).isEqualByComparingTo("1");
        assertThat(reader.finish(abandoned, UPSTREAM_ERROR, null, 75, null, true))
                .isTrue();
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        assertThat(peer.totals(team, null, model.id(), providerId)).anySatisfy(row -> {
            assertThat(row.currency()).isEqualTo(usd);
            assertThat(row.estimated()).isEqualByComparingTo("1.3");
        });
        var observed = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(observed, "caller-a", model, false, 0)).isTrue();
        assertThat(reader.finish(observed, SUCCESS, new LlmUsageStore.Counts(5, 4, null, 9, null, true), 80, 1L))
                .isTrue();
        var unresolved = peer.budget(team).totals();
        assertThat(unresolved.estimated()).isEqualByComparingTo("0");
        assertThat(unresolved.uncertain()).isEqualByComparingTo("1");
    }

    private static void exerciseRoutingSignals(
            HikariDataSource db,
            HikariDataSource replica,
            LlmUsageStore writer,
            LlmUsageStore reader,
            LlmUsageStore.Counts counts)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        String team = identities
                .createTeam("routing-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String foreign = identities
                .createTeam("routing-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String modelId = UUID.randomUUID().toString();
        String provider = UUID.randomUUID().toString();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var registry = new JdbcLlmRegistry(db, cipher);
        var peer = new JdbcLlmRegistry(replica, cipher);
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "priced-route", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var local = new LlmRegistry.Model(modelId, team, "alias", provider, "wire/Model", true, 0);
        var external = new LlmRegistry.Model(modelId, foreign, "alias", provider, "wire/Model", true, 0);
        var chat = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 7, 60_000, null);
        var messages = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.MESSAGES, 7, 60_000, null);
        var busy = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_BUSY));
        var latency = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_LATENCY));
        var cost = List.of(routingRoute(local, LlmRegistry.RoutingStrategy.LEAST_COST));
        var pending = admitRoute(writer, local, chat, true);
        var foreignPending = admitRoute(reader, external, chat, true);
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isOne();
        assertThat(reader.finish(pending, SUCCESS, counts, 500, 35L)).isTrue();
        assertThat(writer.finish(foreignPending, SUCCESS, counts, 20, 1L)).isTrue();
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isZero();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, true)
                        .get(provider)
                        .latencyNanos())
                .isEqualTo(35.0);

        var sample = admitRoute(reader, local, chat, false);
        var quicker = admitRoute(writer, local, messages, false);
        var previous = admitRoute(
                writer, local, new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 6, 60_000, null), false);
        assertThat(writer.finish(sample, SUCCESS, counts, 80, null)).isTrue();
        assertThat(writer.finish(quicker, SUCCESS, counts, 1, null)).isTrue();
        assertThat(writer.finish(previous, SUCCESS, counts, 1, null)).isTrue();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .latencyNanos())
                .isEqualTo(80.0);
        var expired = admitRoute(writer, local, chat, false);
        try (var c = db.getConnection();
                var update = c.prepareStatement(
                        "UPDATE clever_llm_usage SET route_started_ms=0,route_expires_at_ms=0 WHERE team_id=?")) {
            update.setString(1, team);
            update.executeUpdate();
        }
        assertThat(expired).isNotNull();
        assertThat(peer.routingSignals(latency, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .latencyNanos())
                .isNull();
        assertThat(peer.routingSignals(busy, LlmRoutingSignal.Kind.CHAT, false)
                        .get(provider)
                        .inFlight())
                .isZero();

        var price = new LlmSpendStore.Price(
                LlmSpendStore.Currency.USD, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.ONE);
        writer.spend().replacePricing(provider, local.providerModel(), 0, price);
        var quote = peer.routingSignals(cost, LlmRoutingSignal.Kind.CHAT, false)
                .get(provider)
                .price();
        assertThat(quote.version()).isOne();
        writer.spend().replacePricing(provider, local.providerModel(), quote.version(), null);
        long attempts = reader.aggregate(team, null, modelId).attempts();
        assertThatThrownBy(() -> admitRoute(
                        reader,
                        local,
                        new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 7, 60_000, quote.version()),
                        false))
                .isInstanceOf(LlmSpendStore.PriceChanged.class);
        assertThat(writer.aggregate(team, null, modelId).attempts()).isEqualTo(attempts);
    }

    private static void exerciseScopedBudgets(
            HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, ExecutorService threads) throws Exception {
        var directory = new JdbcIdentityStore(db);
        String team = directory
                .createTeam("budgets-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String otherTeam = directory
                .createTeam("budget-other-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String caller = issueBudgetCaller(db, team);
        String otherCaller = issueBudgetCaller(db, team);
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        String unpriced = UUID.randomUUID().toString();
        for (String id : List.of(provider, unpriced)) {
            registry.createProvider(
                    new LlmRegistry.Provider(
                            id,
                            LlmRegistry.PLATFORM,
                            "budget-" + id,
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
        }
        // The governed attempt is attributed to the consuming team even when the provider is platform-owned.
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "budget-chat", provider, "wire", true, 0);
        var differentProvider =
                new LlmRegistry.Model(UUID.randomUUID().toString(), team, "unpriced-chat", unpriced, "wire", true, 0);
        var otherTeamModel =
                new LlmRegistry.Model(UUID.randomUUID().toString(), otherTeam, "other-chat", provider, "wire", true, 0);
        var spend = writer.spend();
        var peer = reader.spend();
        var callerScope = LlmSpendStore.Scope.CALLER;
        var providerScope = LlmSpendStore.Scope.PROVIDER;
        var warn = LlmSpendStore.Enforcement.WARN;
        var block = LlmSpendStore.Enforcement.BLOCK;
        var usd = LlmSpendStore.Currency.USD;
        var rate = new BigDecimal("1000000");
        var two = new BigDecimal("2");
        var count = new LlmUsageStore.Counts(1, 0, null, 1);
        spend.replacePricing(provider, "wire", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        assertThatThrownBy(() -> spend.scopedBudget(otherTeam, callerScope, caller))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> spend.scopedBudget(team, callerScope, caller.toUpperCase(Locale.ROOT)))
                .isInstanceOf(NoSuchElementException.class);

        var alerting = new LlmSpendStore.ScopedBudget(0, usd, two, warn, List.of(100, 50));
        var create = new CountDownLatch(1);
        var writeFirst = threads.submit(() -> tryCreateBudget(create, spend, team, caller, alerting));
        var writeSecond = threads.submit(() -> tryCreateBudget(create, peer, team, caller, alerting));
        create.countDown();
        assertThat(writeFirst.get()).isNotEqualTo(writeSecond.get());
        assertThat(peer.scopedBudget(team, callerScope, caller).budget().thresholds())
                .containsExactly(50, 100);
        spend.replaceScopedBudget(
                team, providerScope, unpriced, new LlmSpendStore.ScopedBudget(0, usd, two, block, List.of()));
        assertThatThrownBy(() -> writer.begin(budgetAttempt(), caller, differentProvider, false, 0))
                .isInstanceOf(LlmSpendStore.PriceRequired.class)
                .hasMessageContaining("provider");
        spend.replaceScopedBudget(
                team, providerScope, provider, new LlmSpendStore.ScopedBudget(0, usd, two, block, List.of(50, 100)));

        var refunded = budgetAttempt();
        assertThat(writer.begin(refunded, caller, model, false, 0)).isTrue();
        assertThat(peer.alerts(team, 100)).isEmpty();
        assertThat(reader.finish(refunded, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(peer.alerts(team, 100)).isEmpty();
        long startsAt = spend.scopedBudget(team, callerScope, caller).startsAtMs();
        var prior = budgetAttempt();
        assertThat(writer.begin(prior, caller, model, false, 0)).isTrue();
        try (var c = db.getConnection();
                var update = c.prepareStatement("UPDATE clever_llm_spend SET admitted_ms=? WHERE request_id=?")) {
            update.setLong(1, startsAt - 1);
            update.setString(2, prior.requestId());
            assertThat(update.executeUpdate()).isOne();
        }
        assertThat(reader.finish(prior, SUCCESS, count, 1, null)).isTrue();
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().charged())
                .isEqualByComparingTo("0");
        assertThat(peer.alerts(team, 100)).hasSize(2).allSatisfy(alert -> {
            assertThat(alert.resetsAtMs()).isEqualTo(startsAt);
            assertThat(alert.thresholdPercent()).isEqualTo(50);
        });

        var simultaneous = new CountDownLatch(1);
        var one = budgetAttempt();
        var twoKey = budgetAttempt();
        var three = budgetAttempt();
        var first = threads.submit(() -> tryBudgetAdmission(simultaneous, writer, one, caller, model));
        var second = threads.submit(() -> tryBudgetAdmission(simultaneous, reader, twoKey, caller, model));
        var third = threads.submit(() -> tryBudgetAdmission(simultaneous, reader, three, caller, model));
        simultaneous.countDown();
        var admitted = new ArrayList<LlmUsageStore.Key>();
        if (first.get()) admitted.add(one);
        if (second.get()) admitted.add(twoKey);
        if (third.get()) admitted.add(three);
        assertThat(admitted).hasSize(2);
        assertThat(peer.scopedBudget(team, providerScope, provider).totals().held())
                .isEqualByComparingTo("2");
        assertThat(peer.alerts(team, 100)).hasSize(2);
        assertThat(writer.begin(budgetAttempt(), otherCaller, otherTeamModel, false, 0))
                .isTrue();
        var finalizing = new CountDownLatch(1);
        var finishFirst = threads.submit(() -> {
            finalizing.await();
            return writer.finish(admitted.get(0), SUCCESS, count, 1, null);
        });
        var finishSecond = threads.submit(() -> {
            finalizing.await();
            return reader.finish(admitted.get(1), SUCCESS, count, 1, null);
        });
        finalizing.countDown();
        assertThat(finishFirst.get()).isTrue();
        assertThat(finishSecond.get()).isTrue();
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().estimated())
                .isEqualByComparingTo("2");
        assertThat(peer.alerts(team, 100)).hasSize(6);
        assertThat(peer.alerts(otherTeam, 100)).isEmpty();

        peer.replaceScopedBudget(
                team, providerScope, provider, new LlmSpendStore.ScopedBudget(1, usd, two, warn, List.of(50, 100)));
        spend.replaceScopedBudget(
                team, callerScope, caller, new LlmSpendStore.ScopedBudget(1, usd, two, block, List.of(50, 100)));
        assertThatThrownBy(() -> writer.begin(budgetAttempt(), caller, model, false, 0))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("caller");
        var differentlyCased = budgetAttempt();
        assertThat(writer.begin(differentlyCased, caller.toUpperCase(Locale.ROOT), model, false, 0))
                .isTrue();
        assertThat(reader.finish(differentlyCased, SUCCESS, count, 1, null)).isTrue();
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().estimated())
                .isEqualByComparingTo("2");
        assertThat(peer.scopedBudget(team, providerScope, provider).totals().estimated())
                .isEqualByComparingTo("3");
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, new BigDecimal("3")));
        assertThatThrownBy(() -> writer.begin(budgetAttempt(), otherCaller, model, false, 0))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("team");
        assertThat(peer.alerts(team, 100)).hasSize(6);
        // A warning policy delivers a newly configured threshold after uncertain spend is finalized.
        peer.replaceBudget(team, new LlmSpendStore.Budget(1, usd, null));
        spend.replaceScopedBudget(
                team,
                providerScope,
                provider,
                new LlmSpendStore.ScopedBudget(2, usd, two, warn, List.of(50, 100, 150, 200)));
        assertThat(peer.alerts(team, 100)).hasSize(7).anySatisfy(alert -> {
            assertThat(alert.thresholdPercent()).isEqualTo(150);
            assertThat(alert.charged()).isEqualByComparingTo("3");
        });
        var uncertain = budgetAttempt();
        assertThat(writer.begin(uncertain, otherCaller, model, false, 0)).isTrue();
        assertThat(peer.alerts(team, 100)).hasSize(7);
        assertThat(reader.finish(uncertain, UPSTREAM_ERROR, null, 1, null)).isTrue();
        assertThat(peer.scopedBudget(team, providerScope, provider).totals().uncertain())
                .isEqualByComparingTo("1");
        assertThat(peer.alerts(team, 100)).hasSize(8).anySatisfy(alert -> {
            assertThat(alert.thresholdPercent()).isEqualTo(200);
            assertThat(alert.charged()).isEqualByComparingTo("4");
        });
        assertThat(peer.alerts(team, 2)).hasSize(2);
        exerciseAlertLeases(db, spend, peer, threads, team);
    }

    private static void exerciseQuarterlyBudgets(HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("quarter-budgets-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String caller = issueBudgetCaller(db, team);
        String provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "quarter-" + provider, "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "quarter", provider, "priced", true, 0);
        var unpriced =
                new LlmRegistry.Model(UUID.randomUUID().toString(), team, "unpriced", provider, "unpriced", true, 0);
        var spend = writer.spend();
        var peer = reader.spend();
        var usd = LlmSpendStore.Currency.USD;
        var callerScope = LlmSpendStore.Scope.CALLER;
        var providerScope = LlmSpendStore.Scope.PROVIDER;
        var quarter = LlmSpendStore.Period.QUARTER;
        var block = LlmSpendStore.Enforcement.BLOCK;
        var warn = LlmSpendStore.Enforcement.WARN;
        String teamTimezone = "America/New_York";
        String callerTimezone = "UTC";
        String providerTimezone = "Asia/Tokyo";
        try (var connection = db.getConnection();
                var insert = connection.prepareStatement(
                        "INSERT INTO clever_llm_team_budget (team_id,version,currency,daily_limit) VALUES (?,1,'USD',1)")) {
            insert.setString(1, team);
            assertThat(insert.executeUpdate()).isOne();
        }
        var dailyState = peer.budget(team);
        var day = dailyState.budget();
        assertThat(day.period()).isEqualTo(LlmSpendStore.Period.DAY);
        assertThat(day.timezone()).isEqualTo("UTC");
        assertThat(day.dailyLimit()).isEqualByComparingTo("1");
        var rate = new BigDecimal("1000000");
        spend.replacePricing(provider, "priced", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        var callerDay = spend.replaceScopedBudget(
                team, callerScope, caller, new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, block, List.of()));
        var earlySpend = budgetAttempt();
        assertThat(writer.begin(earlySpend, caller, model, false, 0)).isTrue();
        // Select a current quarter that started before today's UTC window, even on the first day of a quarter.
        long priorDay = dailyState.startsAtMs() - 1;
        String widerQuarter =
                quarter.window(System.currentTimeMillis(), providerTimezone).startsAtMs() <= priorDay
                        ? providerTimezone
                        : teamTimezone;
        setSpendAdmission(db, earlySpend, priorDay);
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().charged())
                .isEqualByComparingTo("0");
        var eur = LlmSpendStore.Currency.EUR;
        assertThatThrownBy(() -> peer.replaceBudget(
                        team, new LlmSpendStore.Budget(day.version(), eur, BigDecimal.ONE, quarter, widerQuarter)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThatThrownBy(() -> peer.replaceScopedBudget(
                        team,
                        callerScope,
                        caller,
                        new LlmSpendStore.ScopedBudget(
                                callerDay.budget().version(),
                                eur,
                                BigDecimal.ONE,
                                block,
                                List.of(),
                                quarter,
                                widerQuarter)))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(reader.finish(earlySpend, UPSTREAM_ERROR, null, 1, null, true))
                .isTrue();

        var teamBudget = spend.replaceBudget(
                team, new LlmSpendStore.Budget(day.version(), usd, BigDecimal.ONE, quarter, teamTimezone));
        var callerWrite = spend.replaceScopedBudget(
                team,
                callerScope,
                caller,
                new LlmSpendStore.ScopedBudget(
                        callerDay.budget().version(),
                        usd,
                        BigDecimal.ONE,
                        block,
                        List.of(100),
                        quarter,
                        callerTimezone));
        var providerWrite = peer.replaceScopedBudget(
                team,
                providerScope,
                provider,
                new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, block, List.of(100), quarter, providerTimezone));

        assertThat(peer.budget(team)).isEqualTo(teamBudget);
        var callerBudget = peer.scopedBudget(team, callerScope, caller);
        var providerBudget = spend.scopedBudget(team, providerScope, provider);
        assertThat(callerBudget).isEqualTo(callerWrite);
        assertThat(providerBudget).isEqualTo(providerWrite);
        assertThat(List.of(teamBudget.resetsAtMs(), callerBudget.resetsAtMs(), providerBudget.resetsAtMs()))
                .doesNotHaveDuplicates();
        long sharedStart = callerBudget.startsAtMs();
        String priorDailyAlert = insertLegacyDailyAlert(db, team, caller, sharedStart);
        assertThat(peer.alerts(team, 100)).singleElement().satisfies(alert -> {
            assertThat(alert.id()).isEqualTo(priorDailyAlert);
            assertThat(alert.period()).isEqualTo(LlmSpendStore.Period.DAY);
            assertThat(alert.resetsAtMs()).isEqualTo(sharedStart + 86_400_000);
        });

        // A held unit is visible to the second replica before settlement.
        var prior = budgetAttempt();
        assertThat(writer.begin(prior, caller, model, false, 0)).isTrue();
        assertThat(peer.budget(team).totals().held()).isEqualByComparingTo("1");
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().held()).isEqualByComparingTo("1");
        assertThat(peer.scopedBudget(team, providerScope, provider).totals().held())
                .isEqualByComparingTo("1");
        assertQuarterlyDenial(reader, caller, model, "team", teamBudget.resetsAtMs());
        assertThat(peer.alerts(team, 100)).hasSize(1);

        // Moving the pending attempt before the current boundary emulates late settlement.
        long beforeAll =
                Math.min(teamBudget.startsAtMs(), Math.min(callerBudget.startsAtMs(), providerBudget.startsAtMs())) - 1;
        setSpendAdmission(db, prior, beforeAll);
        var count = new LlmUsageStore.Counts(1, 0, null, 1);
        assertThat(reader.finish(prior, SUCCESS, count, 1, null)).isTrue();
        assertThat(peer.budget(team).totals().charged()).isEqualByComparingTo("0");
        assertThat(peer.scopedBudget(team, callerScope, caller).totals().charged())
                .isEqualByComparingTo("0");
        assertThat(peer.scopedBudget(team, providerScope, provider).totals().charged())
                .isEqualByComparingTo("0");
        var previousCaller = quarter.window(beforeAll, callerTimezone);
        var previousProvider = quarter.window(beforeAll, providerTimezone);
        assertThat(peer.alerts(team, 100))
                .filteredOn(alert -> alert.period() == quarter)
                .extracting(
                        LlmSpendStore.Alert::scope,
                        LlmSpendStore.Alert::period,
                        LlmSpendStore.Alert::startsAtMs,
                        LlmSpendStore.Alert::resetsAtMs)
                .containsExactlyInAnyOrder(
                        tuple(callerScope, quarter, previousCaller.startsAtMs(), previousCaller.resetsAtMs()),
                        tuple(providerScope, quarter, previousProvider.startsAtMs(), previousProvider.resetsAtMs()));

        var active = budgetAttempt();
        assertThat(reader.begin(active, caller, model, false, 0)).isTrue();
        long insideAll =
                Math.max(teamBudget.startsAtMs(), Math.max(callerBudget.startsAtMs(), providerBudget.startsAtMs()));
        setSpendAdmission(db, active, insideAll);
        assertThat(writer.finish(active, SUCCESS, count, 1, null)).isTrue();
        assertThat(writer.finish(active, SUCCESS, count, 1, null)).isFalse();
        assertThat(peer.budget(team).totals().estimated()).isEqualByComparingTo("1");
        var alerts = peer.alerts(team, 100);
        assertThat(alerts).hasSize(5).allSatisfy(alert -> {
            assertThat(alert.thresholdPercent()).isEqualTo(100);
            assertThat(alert.charged()).isEqualByComparingTo("1");
        });
        assertThat(alerts)
                .extracting(
                        LlmSpendStore.Alert::scope,
                        LlmSpendStore.Alert::period,
                        LlmSpendStore.Alert::startsAtMs,
                        LlmSpendStore.Alert::resetsAtMs)
                .contains(
                        tuple(callerScope, quarter, callerBudget.startsAtMs(), callerBudget.resetsAtMs()),
                        tuple(providerScope, quarter, providerBudget.startsAtMs(), providerBudget.resetsAtMs()));

        var disabledTeam = spend.replaceBudget(
                team, new LlmSpendStore.Budget(teamBudget.budget().version(), usd, null, quarter, teamTimezone));
        assertQuarterlyDenial(writer, caller, model, "caller", callerBudget.resetsAtMs());
        var warnedCaller = peer.replaceScopedBudget(
                team,
                callerScope,
                caller,
                new LlmSpendStore.ScopedBudget(
                        callerBudget.budget().version(),
                        usd,
                        BigDecimal.ONE,
                        warn,
                        List.of(100),
                        quarter,
                        callerTimezone));
        assertQuarterlyDenial(writer, caller, model, "provider", providerBudget.resetsAtMs());

        peer.replaceScopedBudget(
                team,
                providerScope,
                provider,
                new LlmSpendStore.ScopedBudget(1, usd, BigDecimal.ZERO, block, List.of(), quarter, providerTimezone));
        assertQuarterlyDenial(writer, caller, unpriced, "provider", providerBudget.resetsAtMs());
        spend.replaceScopedBudget(
                team,
                callerScope,
                caller,
                new LlmSpendStore.ScopedBudget(
                        warnedCaller.budget().version(),
                        usd,
                        BigDecimal.ZERO,
                        block,
                        List.of(),
                        quarter,
                        callerTimezone));
        assertQuarterlyDenial(reader, caller, unpriced, "caller", callerBudget.resetsAtMs());
        peer.replaceBudget(
                team,
                new LlmSpendStore.Budget(disabledTeam.budget().version(), usd, BigDecimal.ZERO, quarter, teamTimezone));
        assertQuarterlyDenial(writer, caller, unpriced, "team", teamBudget.resetsAtMs());
        assertThat(reader.aggregate(team, caller, null).attempts()).isEqualTo(3);
        assertThat(peer.alerts(team, 100)).hasSize(5);
        var daily = LlmSpendStore.Period.DAY;
        String localZone = "America/New_York";
        long localReset = daily.window(System.currentTimeMillis(), localZone).resetsAtMs();
        var localDisabled = spend.replaceBudget(
                team, new LlmSpendStore.Budget(teamBudget.budget().version() + 2, usd, null, daily, localZone));
        var localCaller = peer.replaceScopedBudget(
                team,
                callerScope,
                caller,
                new LlmSpendStore.ScopedBudget(
                        warnedCaller.budget().version() + 1, usd, BigDecimal.ZERO, block, List.of(), daily, localZone));
        assertThat(spend.scopedBudget(team, callerScope, caller).budget()).isEqualTo(localCaller.budget());
        assertSpendDenial(writer, caller, unpriced, "caller", daily, localReset);
        peer.replaceScopedBudget(
                team,
                callerScope,
                caller,
                new LlmSpendStore.ScopedBudget(
                        localCaller.budget().version(), usd, null, block, List.of(), daily, localZone));

        var localProvider = spend.replaceScopedBudget(
                team,
                providerScope,
                provider,
                new LlmSpendStore.ScopedBudget(2, usd, BigDecimal.ZERO, block, List.of(), daily, localZone));
        assertThat(peer.scopedBudget(team, providerScope, provider).budget()).isEqualTo(localProvider.budget());
        assertSpendDenial(reader, caller, unpriced, "provider", daily, localReset);

        var localTeam = peer.replaceBudget(
                team,
                new LlmSpendStore.Budget(localDisabled.budget().version(), usd, BigDecimal.ZERO, daily, localZone));
        assertThat(spend.budget(team).budget()).isEqualTo(localTeam.budget());
        assertSpendDenial(writer, caller, unpriced, "team", daily, localReset);
        assertThat(reader.aggregate(team, caller, null).attempts()).isEqualTo(3);
    }

    private static void exerciseConditionalBudgets(
            HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader, ExecutorService threads) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("conditional-budgets-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String caller = issueBudgetCaller(db, team);
        String provider = UUID.randomUUID().toString();
        String otherProvider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        for (String id : List.of(provider, otherProvider))
            registry.createProvider(
                    new LlmRegistry.Provider(id, team, id, "https://example.invalid/v1", "openai", true, false, 0),
                    null);
        var model = new LlmRegistry.Model(
                "a" + UUID.randomUUID().toString().substring(1), team, "one", provider, "priced", true, 0);
        var differentModel =
                new LlmRegistry.Model(model.id().toUpperCase(Locale.ROOT), team, "two", provider, "priced", true, 0);
        var differentProvider = new LlmRegistry.Model(model.id(), team, "one", otherProvider, "priced", true, 0);
        String differentCaller = caller.toUpperCase(Locale.ROOT);
        if (caller.equals(differentCaller)) differentCaller = caller + "-other";
        var match = new LlmQuotaPolicy.Match(caller, model.id(), provider);
        var spend = writer.spend();
        var peer = reader.spend();
        var usd = LlmSpendStore.Currency.USD;
        var day = LlmSpendStore.Period.DAY;
        var zero = new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ZERO, day, "UTC");
        var one = new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ONE, day, "UTC");
        var saved = spend.createConditionalBudget(team, match, zero);
        String id = saved.budget().id();
        assertThat(peer.conditionalBudgets(team)).containsExactly(saved);
        assertSpendDenial(reader, caller, model, "conditional", day, saved.resetsAtMs());
        assertThat(writer.aggregate(team, null, null).attempts()).isZero();
        assertThat(peer.conditionalBudget(team, id).totals().held()).isZero();
        assertThatThrownBy(() -> reader.begin(budgetAttempt(), caller, model, false, 0))
                .isInstanceOf(LlmSpendStore.Exceeded.class);

        var enabled = peer.replaceConditionalBudget(team, id, saved.budget().version(), one);
        assertThatThrownBy(() -> writer.begin(budgetAttempt(), caller, model, false, 0))
                .isInstanceOfSatisfying(
                        LlmSpendStore.PriceRequired.class, e -> assertThat(e).hasMessageContaining("conditional"));
        assertThat(writer.aggregate(team, null, null).attempts()).isZero();
        for (String target : List.of(provider, otherProvider))
            spend.replacePricing(
                    target,
                    "priced",
                    0,
                    new LlmSpendStore.Price(usd, BigDecimal.valueOf(1_000_000), null, BigDecimal.ZERO, BigDecimal.ONE));
        var used = new LlmUsageStore.Counts(1, 0, 0L, 1);
        var misCaller = budgetAttempt();
        var misModel = budgetAttempt();
        var misProvider = budgetAttempt();
        assertThat(writer.begin(misCaller, differentCaller, model, false, 0)).isTrue();
        assertThat(reader.begin(misModel, caller, differentModel, false, 0)).isTrue();
        assertThat(writer.begin(misProvider, caller, differentProvider, false, 0))
                .isTrue();
        for (var usage : List.of(misCaller, misModel, misProvider))
            assertThat(reader.finish(usage, SUCCESS, used, 1, null)).isTrue();
        assertThat(peer.conditionalBudget(team, id).totals().charged()).isZero();

        var simultaneous = new CountDownLatch(1);
        var keys = List.of(budgetAttempt(), budgetAttempt());
        var first = threads.submit(() -> beginConditionalAttempt(writer, simultaneous, keys.getFirst(), caller, model));
        var second = threads.submit(() -> beginConditionalAttempt(reader, simultaneous, keys.getLast(), caller, model));
        simultaneous.countDown();
        boolean firstAdmitted = first.get();
        assertThat(second.get()).isNotEqualTo(firstAdmitted);
        assertThat(peer.conditionalBudget(team, id).totals().held()).isEqualByComparingTo("1");
        assertThat(reader.aggregate(team, null, null).attempts()).isEqualTo(4);
        assertThat(writer.finish(firstAdmitted ? keys.getFirst() : keys.getLast(), SUCCESS, used, 1, null))
                .isTrue();
        var settled = peer.conditionalBudget(team, id).totals();
        assertThat(settled.estimated()).isEqualByComparingTo("1");
        assertThat(settled.held()).isZero();
        assertSpendDenial(reader, caller, model, "conditional", day, saved.resetsAtMs());
        assertThatThrownBy(() -> peer.replaceConditionalBudget(
                        team,
                        id,
                        enabled.budget().version(),
                        new LlmSpendStore.ConditionalTerms(LlmSpendStore.Currency.EUR, BigDecimal.ONE, day, "UTC")))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThatThrownBy(() ->
                        peer.deleteConditionalBudget(team, id, saved.budget().version()))
                .isInstanceOf(LlmRegistry.Conflict.class);
        peer.deleteConditionalBudget(team, id, enabled.budget().version());
        assertThat(spend.conditionalBudgets(team)).isEmpty();
        assertThat(reader.aggregate(team, null, null).attempts()).isEqualTo(4);
        assertThat(peer.createConditionalBudget(team, match, one).totals().estimated())
                .isEqualByComparingTo("1");
    }

    private static void exerciseProviderTagBudgets(
            HikariDataSource db, HikariDataSource replica, LlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("tagged-spend-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String caller = issueBudgetCaller(db, team);
        String providerId = UUID.randomUUID().toString();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var owningRegistry = new JdbcLlmRegistry(db, cipher);
        var servingRegistry = new JdbcLlmRegistry(replica, cipher);
        var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        String base = "http://127.0.0.1:21222/v1";
        var original = new LlmRegistry.Provider(providerId, team, "tag fixture", base, "openai", true, true, 0);
        owningRegistry.createProvider(original, "test-key");
        var alias = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "tagged", providerId, "priced", true, 0);
        owningRegistry.createModel(alias);
        var usd = LlmSpendStore.Currency.USD;
        var day = LlmSpendStore.Period.DAY;
        writer.spend()
                .replacePricing(
                        providerId,
                        "priced",
                        0,
                        new LlmSpendStore.Price(
                                usd, BigDecimal.valueOf(1_000_000), null, BigDecimal.ZERO, BigDecimal.ONE));
        var counted = new LlmUsageStore.Counts(1, 0, 0L, 1);
        var legacy = budgetAttempt();
        assertThat(writer.begin(legacy, caller, alias, false, 0)).isTrue();
        assertThat(reader.finish(legacy, SUCCESS, counted, 1, null)).isTrue();
        var firstTags = Map.of("region", "CN", "tier", "沙盒");
        var secondTags = Map.of("region", "cn", "tier", "沙盒");
        var any = new LlmQuotaPolicy.Match(null, alias.id(), null);
        var terms = new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ONE, day, "UTC");
        var firstBudget = reader.spend().createConditionalBudget(team, any, firstTags, terms);
        String firstId = firstBudget.budget().id();
        assertThat(firstBudget.totals().charged()).isZero();
        owningRegistry.updateProvider(
                new LlmRegistry.Provider(
                        providerId, team, original.name(), base, original.adapter(), true, true, 0, firstTags),
                false,
                null);
        var firstRoute = servingRegistry.resolve(team, "tagged");
        var firstModel = servingRegistry.dispatchCurrent(firstRoute, policy, (model, wire, endpoint, secret) -> model);
        assertThat(firstModel.selectedProviderTags()).isEqualTo(firstTags);
        var firstKey = budgetAttempt();
        assertThat(writer.begin(firstKey, caller, firstModel, true, 0)).isTrue();
        assertThat(reader.spend().conditionalBudget(team, firstId).totals().held())
                .isEqualByComparingTo("1");

        servingRegistry.updateProvider(
                new LlmRegistry.Provider(
                        providerId, team, original.name(), base, original.adapter(), true, true, 1, secondTags),
                false,
                null);
        assertThatThrownBy(() ->
                        servingRegistry.dispatchCurrent(firstRoute, policy, (model, wire, endpoint, secret) -> model))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(reader.finish(firstKey, SUCCESS, counted, 1, null)).isTrue();
        assertThat(reader.spend().conditionalBudget(team, firstId).totals().estimated())
                .isEqualByComparingTo("1");

        var secondModel = servingRegistry.dispatchCurrent(
                servingRegistry.resolve(team, "tagged"), policy, (model, wire, endpoint, secret) -> model);
        assertThat(secondModel.selectedProviderTags()).isEqualTo(secondTags);
        var secondBudget = writer.spend().createConditionalBudget(team, any, secondTags, terms);
        String secondId = secondBudget.budget().id();
        assertThat(secondBudget.totals().charged()).isZero();
        var secondKey = budgetAttempt();
        assertThat(reader.begin(secondKey, caller, secondModel, false, 0)).isTrue();
        assertThat(writer.finish(secondKey, SUCCESS, counted, 1, null)).isTrue();
        assertThat(writer.spend().conditionalBudget(team, secondId).totals().estimated())
                .isEqualByComparingTo("1");
        assertThat(writer.spend().conditionalBudget(team, firstId).totals().estimated())
                .isEqualByComparingTo("1");
        assertSpendDenial(reader, caller, secondModel, "conditional", day, secondBudget.resetsAtMs());
        assertThat(writer.aggregate(team, null, null).attempts()).isEqualTo(3);
        try (var c = db.getConnection();
                var select = c.prepareStatement(
                        "SELECT COUNT(*) FROM clever_llm_usage_provider_tag WHERE request_id IN (?,?)")) {
            select.setString(1, firstKey.requestId());
            select.setString(2, secondKey.requestId());
            try (var rows = select.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(4);
            }
        }
    }

    private static void exercisePerMemberBudgets(HikariDataSource db, LlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        var owner = identities.createUser("owner-" + UUID.randomUUID(), null, null, "hash", false, List.of());
        var scope = LlmSpendStore.Scope.MEMBER;
        var catalog = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        var usd = LlmSpendStore.Currency.USD;
        var provider = UUID.randomUUID().toString();
        catalog.createProvider(
                new LlmRegistry.Provider(
                        provider,
                        LlmRegistry.PLATFORM,
                        provider,
                        "https://example.invalid/v1",
                        "openai",
                        true,
                        false,
                        0),
                null);
        var budget = new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
        for (int i = 0; i < 2; i++) {
            String team = identities
                    .createTeam("member-" + UUID.randomUUID(), "", owner.id(), List.of())
                    .id();
            var model = new LlmRegistry.Model(
                    UUID.randomUUID().toString(),
                    team,
                    "alias",
                    provider,
                    "priced",
                    true,
                    1,
                    LlmRegistry.Capability.CHAT,
                    null,
                    null,
                    Map.of(),
                    null,
                    Map.of(),
                    owner.id());
            var state = writer.spend().replaceScopedBudget(team, scope, team, budget);
            assertThat(state.totals().charged()).isZero();
            if (i == 0) {
                // The unpriced, unmetered fast path must not create a usage row.
                assertThatThrownBy(() -> reader.begin(budgetAttempt(), "token", model, false, 0))
                        .isInstanceOf(LlmSpendStore.PriceRequired.class);
                assertThat(reader.aggregate(team, null, null).attempts()).isZero();
                writer.spend()
                        .replacePricing(
                                provider,
                                "priced",
                                0,
                                new LlmSpendStore.Price(
                                        usd, new BigDecimal("1000000"), null, BigDecimal.ZERO, BigDecimal.ONE));
            }
            var start = new CountDownLatch(1);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var first = pool.submit(() -> raceMember(writer, start, model, "first"));
                var second = pool.submit(() -> raceMember(reader, start, model, "second"));
                start.countDown();
                var a = first.get(15, TimeUnit.SECONDS);
                var b = second.get(15, TimeUnit.SECONDS);
                assertThat(a == null).isNotEqualTo(b == null);
                assertThat(reader.spend()
                                .scopedBudget(team, scope, team)
                                .totals()
                                .held())
                        .isEqualByComparingTo("1");
                assertThat(writer.finish(a == null ? b : a, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 10, null))
                        .isTrue();
            }
            assertSpendDenial(reader, "third", model, "team member", LlmSpendStore.Period.DAY, state.resetsAtMs());
            var service = new LlmRegistry.Model(model.id(), team, "alias", provider, "priced", true, 1);
            var key = budgetAttempt();
            assertThat(reader.begin(key, "service", service, false, 0)).isTrue();
            assertThat(writer.finish(key, SUCCESS, new LlmUsageStore.Counts(2, 0, null, 2), 10, null))
                    .isTrue();
            assertThat(reader.spend().scopedBudget(team, scope, team).totals().estimated())
                    .isEqualByComparingTo("1");
            assertThat(reader.aggregate(team, null, null).attempts()).isEqualTo(2);
        }
    }

    private static LlmUsageStore.Key raceMember(
            LlmUsageStore store, CountDownLatch start, LlmRegistry.Model model, String caller) throws Exception {
        var key = budgetAttempt();
        start.await();
        try {
            assertThat(store.begin(key, caller, model, false, 0)).isTrue();
            return key;
        } catch (LlmSpendStore.Exceeded denied) {
            assertThat(denied.targetOnly()).isFalse();
            return null;
        }
    }

    private static void exerciseAccountAndMemberBudgets(
            HikariDataSource db, HikariDataSource replica, LlmUsageStore writer, LlmUsageStore reader)
            throws Exception {
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        var owner = identities.createUser("spend-owner-" + UUID.randomUUID(), null, null, "hash", true, List.of());
        var outsider = identities.createUser("spend-other-" + UUID.randomUUID(), null, null, "hash", true, List.of());
        var team = identities
                .createTeam("member-spend-" + UUID.randomUUID(), "", owner.id(), List.of())
                .id();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var catalog = new JdbcLlmRegistry(db, cipher);
        var registry = new JdbcLlmRegistry(replica, cipher);
        var accounts = new JdbcLlmProviderAccountStore(db, cipher);
        String provider = UUID.randomUUID().toString();
        String model = UUID.randomUUID().toString();
        String alias = "credential-spend-" + UUID.randomUUID();
        var registered = new LlmRegistry.Provider(
                provider,
                LlmRegistry.PLATFORM,
                provider,
                "http://127.0.0.1:21222/v1",
                "openai",
                true,
                true,
                0,
                Map.of("region", "provider"));
        catalog.createProvider(registered, "primary-fixture");
        catalog.createModel(new LlmRegistry.Model(model, LlmRegistry.PLATFORM, alias, provider, "priced", true, 0));
        catalog.grantModel(model, team);
        var grant = catalog.models(team, "", 10).getFirst();
        assertThat(accounts.replacePrimaryTags(provider, 0, Map.of("region", "CN"))
                        .providerVersion())
                .isEqualTo(1);
        assertThatThrownBy(() -> accounts.replacePrimaryTags(provider, 0, Map.of()))
                .isInstanceOf(LlmRegistry.Conflict.class);
        var secondary = accounts.replaceSecondary(
                        provider, 1, 0, true, true, "secondary-fixture", Map.of("region", "cn"))
                .accounts()
                .getLast();
        var jwt = new LocalJwtService(Optional.of("llm-member-budget-test-only-signing-key"));
        var auth = new AuthService(
                CleverConfig.fromSystem(),
                jwt,
                new JdbcApiTokenStore(db),
                identities,
                new SessionTokenService(new JdbcSessionTokenStore(db)));
        var access = new LlmCallerAccess(
                auth,
                registry,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                LlmOidcCallers.disabled(),
                registry,
                new JdbcLlmProviderAccountStore(replica, cipher));
        var firstCaller = budgetCaller(catalog, access, jwt, team, owner.id(), grant.id());
        var secondCaller = budgetCaller(catalog, access, jwt, team, owner.id(), grant.id());
        var nonMember = budgetCaller(catalog, access, jwt, team, outsider.id(), grant.id());
        var usd = LlmSpendStore.Currency.USD;
        var day = LlmSpendStore.Period.DAY;
        var terms = new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ONE, day, "UTC");
        var any = new LlmQuotaPolicy.Match(null, null, null);
        var member = new LlmSpendStore.ConditionalSelectors(any, Map.of(), null, Map.of(), owner.id());
        var memberBudget = writer.spend().createConditionalBudget(team, member, terms);
        var selectors = new LlmSpendStore.ConditionalSelectors(
                any, Map.of("region", "provider"), provider, Map.of("region", "CN"), owner.id());
        var tagged = reader.spend().createConditionalBudget(team, selectors, terms);
        assertThatThrownBy(() -> reader.spend()
                        .createConditionalBudget(
                                team,
                                new LlmSpendStore.ConditionalSelectors(any, Map.of(), null, Map.of(), outsider.id()),
                                terms))
                .isInstanceOf(NoSuchElementException.class);
        writer.spend()
                .replacePricing(
                        provider,
                        "priced",
                        0,
                        new LlmSpendStore.Price(
                                usd, BigDecimal.valueOf(1_000_000), null, BigDecimal.ZERO, BigDecimal.ONE));

        var route = access.candidates(firstCaller, alias).getFirst();
        var primarySelection =
                access.providerAccounts(firstCaller, route).choices().getFirst();
        var primaryModel =
                access.dispatchAccount(firstCaller, route, primarySelection, (id, picked, wire, uri, secret) -> {
                    assertThat(secret).isEqualTo("primary-fixture");
                    return picked;
                });
        assertThat(primaryModel.selectedAccountId()).isEqualTo(provider);
        assertThat(primaryModel.selectedAccountTags()).containsExactly(Map.entry("region", "CN"));
        assertThat(primaryModel.selectedMemberId()).isEqualTo(owner.id());
        var first = budgetAttempt();
        assertThat(writer.begin(first, firstCaller.credentialId(), primaryModel, false, 0))
                .isTrue();
        assertThat(reader.spend()
                        .conditionalBudget(team, tagged.budget().id())
                        .totals()
                        .held())
                .isEqualByComparingTo("1");

        accounts.replacePrimaryTags(provider, 1, Map.of("region", "new"));
        assertThat(reader.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 0, 0L, 1), 1, null))
                .isTrue();
        assertThat(reader.spend()
                        .conditionalBudget(team, tagged.budget().id())
                        .totals()
                        .estimated())
                .isEqualByComparingTo("1");

        var fresh = access.candidates(secondCaller, alias).getFirst();
        var backup = access.providerAccounts(secondCaller, fresh).choices().getLast();
        var secondModel = access.dispatchAccount(secondCaller, fresh, backup, (id, picked, wire, uri, secret) -> {
            assertThat(secret).isEqualTo("secondary-fixture");
            return picked;
        });
        assertThat(secondModel.selectedAccountId()).isEqualTo(secondary.id());
        assertThat(secondModel.selectedAccountTags()).containsExactly(Map.entry("region", "cn"));
        assertThat(secondModel.selectedMemberId()).isEqualTo(owner.id());
        assertSpendDenial(
                reader, secondCaller.credentialId(), secondModel, "conditional", day, memberBudget.resetsAtMs());

        var unrelated = access.dispatchAccount(nonMember, fresh, backup, (id, picked, wire, uri, secret) -> picked);
        assertThat(unrelated.selectedMemberId()).isNull();
        var unrelatedAttempt = budgetAttempt();
        assertThat(reader.begin(unrelatedAttempt, nonMember.credentialId(), unrelated, false, 0))
                .isTrue();
        assertThat(writer.finish(unrelatedAttempt, SUCCESS, new LlmUsageStore.Counts(1, 0, 0L, 1), 1, null))
                .isTrue();
        var backupTags =
                new LlmSpendStore.ConditionalSelectors(any, Map.of(), secondary.id(), Map.of("region", "cn"), null);
        var backupBudget = writer.spend().createConditionalBudget(team, backupTags, terms);
        assertThat(backupBudget.totals().estimated()).isEqualByComparingTo("1");
        var caseVariant = reader.spend()
                .createConditionalBudget(
                        team,
                        new LlmSpendStore.ConditionalSelectors(
                                any, Map.of(), secondary.id(), Map.of("region", "CN"), null),
                        terms);
        assertThat(caseVariant.totals().estimated()).isZero();
        assertThat(reader.spend()
                        .conditionalBudget(team, memberBudget.budget().id())
                        .totals()
                        .estimated())
                .isEqualByComparingTo("1");
        assertThat(reader.aggregate(team, null, null).attempts()).isEqualTo(2);
    }

    private static LlmCallerAccess.Caller budgetCaller(
            JdbcLlmRegistry registry,
            LlmCallerAccess access,
            LocalJwtService jwt,
            String team,
            String owner,
            String model)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                owner,
                "member-budget-fixture-" + UUID.randomUUID(),
                Set.of("llm.invoke"),
                Set.of(team),
                false,
                now,
                now + 3600,
                null);
        registry.issue(token, Set.of(model));
        return access.verify(new GatewayRequest(
                "GET",
                "/v1/models",
                null,
                Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                new byte[0],
                null));
    }

    private static boolean beginConditionalAttempt(
            LlmUsageStore store, CountDownLatch start, LlmUsageStore.Key key, String caller, LlmRegistry.Model model)
            throws Exception {
        start.await();
        try {
            return store.begin(key, caller, model, false, 0);
        } catch (LlmSpendStore.Exceeded denied) {
            assertThat(denied).hasMessageContaining("conditional");
            return false;
        }
    }

    private static String insertLegacyDailyAlert(HikariDataSource db, String team, String caller, long startsAt)
            throws Exception {
        String target = StableKeyHash.composite(team, StableKeyHash.composite("CALLER", caller));
        String id = StableKeyHash.composite(target, startsAt + ":100");
        try (var connection = db.getConnection();
                var insert = connection.prepareStatement(
                        """
                        INSERT INTO clever_llm_budget_alert
                          (id,team_id,scope_kind,target_id,threshold_percent,period_start_ms,currency,budget_limit,
                           charged_amount,created_at_ms,status,attempts,next_attempt_ms,lease_active)
                        VALUES (?,?,'CALLER',?,100,?,'USD',1,1,?,'DELIVERED',1,0,FALSE)
                        """)) {
            insert.setString(1, id);
            insert.setString(2, team);
            insert.setString(3, caller);
            insert.setLong(4, startsAt);
            insert.setLong(5, startsAt);
            assertThat(insert.executeUpdate()).isOne();
        }
        return id;
    }

    private static void setSpendAdmission(HikariDataSource db, LlmUsageStore.Key request, long time) throws Exception {
        try (var connection = db.getConnection();
                var update =
                        connection.prepareStatement("UPDATE clever_llm_spend SET admitted_ms=? WHERE request_id=?")) {
            update.setLong(1, time);
            update.setString(2, request.requestId());
            assertThat(update.executeUpdate()).isOne();
        }
    }

    private static void assertQuarterlyDenial(
            LlmUsageStore store, String caller, LlmRegistry.Model model, String scope, long resetsAt) {
        assertSpendDenial(store, caller, model, scope, LlmSpendStore.Period.QUARTER, resetsAt);
    }

    private static void assertSpendDenial(
            LlmUsageStore store,
            String caller,
            LlmRegistry.Model model,
            String scope,
            LlmSpendStore.Period period,
            long resetsAt) {
        assertThatThrownBy(() -> store.begin(budgetAttempt(), caller, model, false, 0))
                .isInstanceOfSatisfying(LlmSpendStore.Exceeded.class, exceeded -> {
                    assertThat(exceeded).hasMessageContaining(scope);
                    assertThat(exceeded.period()).isEqualTo(period);
                    assertThat(exceeded.resetsAtMs()).isEqualTo(resetsAt);
                    assertThat(exceeded.retryAfter()).isPositive();
                    assertThat(resetsAt - exceeded.retryAfter() * 1_000)
                            .isCloseTo(System.currentTimeMillis(), within(30_000L));
                });
    }

    private static String issueBudgetCaller(HikariDataSource db, String team) throws Exception {
        String id = "budget-caller-" + UUID.randomUUID();
        long now = Instant.now().getEpochSecond();
        new JdbcApiTokenStore(db)
                .create(new ApiTokenRecord(
                        id,
                        "subject-" + id,
                        "spend scope",
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 3600,
                        null));
        return id;
    }

    private static boolean tryCreateBudget(
            CountDownLatch start, LlmSpendStore store, String team, String caller, LlmSpendStore.ScopedBudget budget)
            throws Exception {
        start.await();
        try {
            return store.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, caller, budget)
                            .budget()
                            .version()
                    == 1;
        } catch (LlmRegistry.Conflict conflict) {
            return false;
        }
    }

    private static boolean tryBudgetAdmission(
            CountDownLatch start, LlmUsageStore store, LlmUsageStore.Key key, String caller, LlmRegistry.Model model)
            throws Exception {
        start.await();
        try {
            return store.begin(key, caller, model, false, 0);
        } catch (LlmSpendStore.Exceeded exhausted) {
            assertThat(exhausted.getMessage()).contains("provider");
            return false;
        }
    }

    private static LlmUsageStore.Key budgetAttempt() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }

    private static void exerciseAlertLeases(
            HikariDataSource db, LlmSpendStore spend, LlmSpendStore peer, ExecutorService threads, String team)
            throws Exception {
        var start = new CountDownLatch(1);
        var first = threads.submit(() -> {
            start.await();
            return spend.claimPendingAlerts(50, 60_000);
        });
        var second = threads.submit(() -> {
            start.await();
            return peer.claimPendingAlerts(50, 60_000);
        });
        start.countDown();
        var claimed = new ArrayList<LlmSpendStore.Alert>();
        for (var batch : List.of(first.get(), second.get())) {
            batch.stream().filter(alert -> alert.team().equals(team)).forEach(claimed::add);
        }
        assertThat(claimed).hasSize(8);
        assertThat(new HashSet<>(claimed.stream().map(LlmSpendStore.Alert::id).toList()))
                .hasSize(8);
        assertThat(claimed).allSatisfy(alert -> assertThat(alert.attempts()).isOne());
        var retry = claimed.removeFirst();
        for (var alert : claimed)
            assertThat(peer.completeAlert(alert.id(), 1, true)).isTrue();
        assertThat(spend.completeAlert(retry.id(), 1, false)).isTrue();
        assertThat(peer.completeAlert(retry.id(), 1, true)).isFalse();
        assertThat(alert(peer, team, retry.id()).nextAttemptAtMs()).isPositive();
        for (int attempt = 2; attempt <= 6; attempt++) {
            expireAlert(db, retry.id());
            var acquired = peer.claimPendingAlerts(50, 60_000).stream()
                    .filter(alert -> alert.id().equals(retry.id()))
                    .findFirst()
                    .orElseThrow();
            assertThat(acquired.attempts()).isEqualTo(attempt);
            assertThat(spend.completeAlert(retry.id(), attempt - 1, true)).isFalse();
            if (attempt < 6)
                assertThat(spend.completeAlert(retry.id(), attempt, false)).isTrue();
        }
        expireAlert(db, retry.id());
        assertThat(peer.claimPendingAlerts(50, 60_000))
                .noneMatch(alert -> alert.id().equals(retry.id()));
        assertThat(alert(peer, team, retry.id()).status()).isEqualTo(LlmSpendStore.AlertStatus.FAILED);
        assertThat(peer.completeAlert(retry.id(), 6, true)).isFalse();
        assertThat(peer.alerts(team, 100))
                .filteredOn(alert -> !alert.id().equals(retry.id()))
                .hasSize(7)
                .allSatisfy(alert -> assertThat(alert.status()).isEqualTo(LlmSpendStore.AlertStatus.DELIVERED));
    }

    private static LlmSpendStore.Alert alert(LlmSpendStore store, String team, String id) throws Exception {
        return store.alerts(team, 100).stream()
                .filter(alert -> id.equals(alert.id()))
                .findFirst()
                .orElseThrow();
    }

    private static void expireAlert(HikariDataSource db, String id) throws Exception {
        try (var c = db.getConnection();
                var update = c.prepareStatement("UPDATE clever_llm_budget_alert SET next_attempt_ms=0 WHERE id=?")) {
            update.setString(1, id);
            assertThat(update.executeUpdate()).isOne();
        }
    }

    private static LlmUsageStore.Key admitRoute(
            LlmUsageStore store, LlmRegistry.Model model, LlmRoutingSignal.Attempt route, boolean streaming)
            throws Exception {
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(store.beginRouted(key, "caller", model, streaming, 0, 61_000, false, route))
                .isTrue();
        return key;
    }

    private static LlmRegistry.Route routingRoute(LlmRegistry.Model model, LlmRegistry.RoutingStrategy strategy) {
        return new LlmRegistry.Route(
                model.teamId(),
                model.name(),
                model.id(),
                model.version(),
                model.providerId(),
                7,
                "https://example.invalid/v1",
                0,
                "openai",
                strategy,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                model.providerModel());
    }

    private static boolean allowed(LlmUsageStore store, LlmUsageStore.Key key, LlmRegistry.Model model)
            throws Exception {
        try {
            return store.begin(key, "caller-a", model, false, 0);
        } catch (LlmSpendStore.Exceeded exhausted) {
            return false;
        }
    }

    @Test
    void requestAndAttemptMetricsHaveFixedDimensions() {
        var metrics = new PlatformRuntimeMetrics();
        var before = metrics.prometheus()
                .lines()
                .filter(s -> s.startsWith("clever_llm_"))
                .map(s -> s.split(" ")[0])
                .toList();
        for (int i = 0; i < 40; i++) {
            metrics.llmAttemptStarted(1);
            metrics.llmAttemptStarted(2);
            metrics.llmAttemptFinished(TIMEOUT, 110L, null);
            metrics.llmAttemptFinished(SUCCESS, 300L, 50L);
            metrics.llmKnownTokens(8, 3, 2L, 11);
        }
        String after = metrics.prometheus();
        assertThat(after.lines()
                        .filter(s -> s.startsWith("clever_llm_"))
                        .map(s -> s.split(" ")[0])
                        .toList())
                .isEqualTo(before);
        assertThat(after)
                .contains(
                        "clever_llm_requests_total 40\n",
                        "clever_llm_attempts_total 80\n",
                        "clever_llm_input_tokens_total 320\n",
                        "clever_llm_cached_tokens_total 80\n",
                        "clever_llm_total_tokens_total 440\n",
                        "clever_llm_first_content_seconds_count 40\n",
                        "clever_llm_attempt_duration_seconds_count 80\n");
    }
}
