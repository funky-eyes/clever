package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLlmBudgetSnapshotTest {
    @Test
    void peerMemberChargesAreDataButTagEditsChangePolicy() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            var team = identities.createTeam("team", "", null, List.of()).id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var usage = new JdbcLlmUsageStore(db);
            var spend = usage.spend();
            var scope = LlmSpendStore.Scope.MEMBER;
            var usd = LlmSpendStore.Currency.USD;
            spend.replacePricing(
                    "provider",
                    "native",
                    0,
                    new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            var policy =
                    new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of());
            assertThatThrownBy(() -> spend.replaceScopedBudget(team, scope, "other", policy))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> spend.replaceScopedBudget(
                            team,
                            scope,
                            team,
                            new LlmSpendStore.ScopedBudget(
                                    0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.WARN, List.of())))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> spend.replaceScopedBudget(
                            team,
                            scope,
                            team,
                            new LlmSpendStore.ScopedBudget(
                                    0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of(80))))
                    .isInstanceOf(IllegalArgumentException.class);
            spend.replaceScopedBudget(team, scope, team, policy);
            try (var c = db.getConnection()) {
                var initial = JdbcLlmBudgetSnapshot.load(c);
                for (String member : List.of("alice", "Alice", "")) {
                    var model = new LlmRegistry.Model(
                            "model",
                            team,
                            "chat",
                            "provider",
                            "native",
                            true,
                            0,
                            LlmRegistry.Capability.CHAT,
                            null,
                            null,
                            Map.of(),
                            null,
                            Map.of(),
                            member.isEmpty() ? null : member);
                    var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                    assertThat(usage.begin(key, "token", model, false, 0)).isTrue();
                    assertThat(usage.finish(
                                    key,
                                    LlmStreamOutcome.SUCCESS,
                                    new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000),
                                    10,
                                    null))
                            .isTrue();
                }
                var loaded = JdbcLlmBudgetSnapshot.load(c);
                assertThat(loaded.sameConfiguration(initial)).isTrue();
                assertThat(loaded.members()).hasSize(2);
                for (String member : List.of("alice", "Alice")) {
                    var key = new JdbcLlmBudgetSnapshot.ScopedKey(team, scope, StableKeyHash.sha256(member));
                    assertThat(loaded.members().get(key).estimated()).isEqualByComparingTo("1");
                }
                assertThat(loaded.scoped().values().iterator().next().totals().charged())
                        .isZero();
                var key = new LlmBudgetTags.Key(team, "team/" + team);
                spend.replaceBudgetTags(key, new LlmBudgetTags.Assignment(0, Map.of("region", "east")));
                assertThat(loaded.sameConfiguration(JdbcLlmBudgetSnapshot.load(c)))
                        .isFalse();
                assertThatThrownBy(() -> spend.budgetTags(new LlmBudgetTags.Key(team, "unknown/id")))
                        .isInstanceOf(java.util.NoSuchElementException.class);
            }
        }
    }

    @Test
    void loadsTeamScopedAndConditionalChargedBaselinesWithoutChangingConfiguration() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("budget-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            var usage = new JdbcLlmUsageStore(db);
            var price = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            usage.spend().replacePricing("provider", "upstream", 0, price);
            usage.spend().replaceBudget(team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.TEN));
            usage.spend()
                    .replaceScopedBudget(
                            team,
                            LlmSpendStore.Scope.PROVIDER,
                            "provider",
                            new LlmSpendStore.ScopedBudget(
                                    0,
                                    LlmSpendStore.Currency.USD,
                                    BigDecimal.TEN,
                                    LlmSpendStore.Enforcement.BLOCK,
                                    List.of()));
            usage.spend()
                    .createConditionalBudget(
                            team,
                            new LlmQuotaPolicy.Match(null, "model", null),
                            new LlmSpendStore.ConditionalTerms(
                                    LlmSpendStore.Currency.USD, BigDecimal.TEN, LlmSpendStore.Period.DAY, "UTC"));
            JdbcLlmBudgetSnapshot initial;
            try (var c = db.getConnection()) {
                initial = JdbcLlmBudgetSnapshot.load(c);
            }
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            usage.recordDeferred(
                    key,
                    "caller",
                    model,
                    false,
                    System.currentTimeMillis(),
                    1000,
                    false,
                    null,
                    null,
                    new LlmSpendStore.Pricing(1, price));
            usage.finish(
                    key, LlmStreamOutcome.SUCCESS, new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000), 10, null);
            // Team balances are fully represented by the spend ledger. Only scoped totals need usage attributes.
            try (var c = db.getConnection();
                    var query = c.createStatement()) {
                query.execute("SET QUERY_STATISTICS TRUE");
                assertThat(usage.spend().budget(team).totals().charged()).isEqualByComparingTo("1");
                try (var count = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE SQL_STATEMENT LIKE 'SELECT s.currency,%' AND SQL_STATEMENT LIKE '%clever_llm_spend%'
                          AND SQL_STATEMENT NOT LIKE '%clever_llm_usage%'
                        """)) {
                    assertThat(count.next()).isTrue();
                    assertThat(count.getLong(1))
                            .as("team balance without usage join")
                            .isOne();
                }
            }
            try (var c = db.getConnection()) {
                var loaded = JdbcLlmBudgetSnapshot.load(c);
                assertThat(initial.sameConfiguration(loaded)).isTrue();
                assertThat(loaded.teams().get(team).totals().charged()).isEqualByComparingTo("1");
                var scoped = loaded.scoped()
                        .get(new JdbcLlmBudgetSnapshot.ScopedKey(
                                team, LlmSpendStore.Scope.PROVIDER, StableKeyHash.sha256("provider")));
                assertThat(scoped.totals().charged()).isEqualByComparingTo("1");
                assertThat(loaded.conditional().get(team).getFirst().totals().charged())
                        .isEqualByComparingTo("1");
            }
        }
    }

    @Test
    void oneProviderAggregateForOneHundredTargetsInTheSameWindow() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("budget-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            var spend = new JdbcLlmUsageStore(db).spend();
            for (int i = 0; i < 100; i++) {
                String id = "provider" + i;
                registry.createProvider(
                        new LlmRegistry.Provider(id, team, id, "https://example.invalid/v1", "openai", true, false, 0),
                        null);
                spend.replaceScopedBudget(
                        team,
                        LlmSpendStore.Scope.PROVIDER,
                        id,
                        new LlmSpendStore.ScopedBudget(
                                0,
                                LlmSpendStore.Currency.USD,
                                BigDecimal.TEN,
                                LlmSpendStore.Enforcement.BLOCK,
                                List.of()));
            }
            try (var c = db.getConnection();
                    var query = c.createStatement()) {
                query.execute("SET QUERY_STATISTICS TRUE");
                var snapshot = JdbcLlmBudgetSnapshot.load(c);
                assertThat(snapshot.scoped()).hasSize(100);
                assertThat(snapshot.scoped().values())
                        .allSatisfy(s -> assertThat(s.totals().charged()).isEqualByComparingTo("0"));
                try (var count = query.executeQuery(
                        """
                        SELECT COALESCE(SUM(EXECUTION_COUNT),0) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                        WHERE SQL_STATEMENT LIKE 'SELECT s.currency,%' AND SQL_STATEMENT LIKE '%GROUP BY s.currency,u.provider_id%'
                        """)) {
                    assertThat(count.next()).isTrue();
                    assertThat(count.getLong(1)).isOne();
                }
            }
        }
    }
}
