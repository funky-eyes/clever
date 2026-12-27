package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcLlmQuotaSnapshotTest {
    @Test
    void capturesQuotaConfigurationAndTreatsCountersAsNonConfigChanges() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("quota-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "model", true, 0));
            var store = new JdbcLlmQuotaStore(db);
            store.replace(team, LlmQuotaStore.Scope.MODEL, "model", 0, new LlmQuotaStore.Limits(3L, 2L, 100L, 1000L));
            var rule = store.createPolicy(
                    team,
                    new LlmQuotaPolicy.Definition(
                            "rule",
                            true,
                            new LlmQuotaPolicy.Match(null, "model", null),
                            LlmQuotaPolicy.Group.TEAM,
                            LlmQuotaPolicy.Window.MINUTE,
                            5,
                            List.of()));
            JdbcLlmQuotaSnapshot original;
            try (var connection = db.getConnection()) {
                original = JdbcLlmQuotaSnapshot.load(connection);
            }
            var key = new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, "model");
            assertThat(original.limits().get(key).limits().rpm()).isEqualTo(3L);
            assertThat(original.policies().get(team)).hasSize(1);
            try (var connection = db.getConnection();
                    var update = connection.prepareStatement(
                            "UPDATE clever_llm_quota SET requests_used=2 WHERE team_id=? AND scope_kind='MODEL' AND target_id='model'")) {
                update.setString(1, team);
                assertThat(update.executeUpdate()).isOne();
            }
            try (var connection = db.getConnection()) {
                var counterChange = JdbcLlmQuotaSnapshot.load(connection);
                assertThat(counterChange.limits().get(key).requests()).isEqualTo(2);
                assertThat(original.sameConfiguration(counterChange)).isTrue();
            }
            try (var connection = db.getConnection()) {
                connection.setAutoCommit(false);
                assertThat(JdbcLlmQuotaStore.reserveDeferred(
                                connection, team, LlmQuotaStore.Scope.MODEL, "model", 1_000, 61_000, true))
                        .isTrue();
                connection.commit();
            }
            try (var connection = db.getConnection()) {
                var replayed = JdbcLlmQuotaSnapshot.load(connection).limits().get(key);
                assertThat(replayed.requests()).isZero();
                assertThat(replayed.minuteTokens()).isEqualByComparingTo("0");
                assertThat(replayed.dayTokens()).isEqualByComparingTo("1");
            }
            try (var connection = db.getConnection()) {
                connection.setAutoCommit(false);
                JdbcLlmQuotaPolicies.reserveDeferred(
                        connection,
                        new JdbcLlmQuotaSnapshot.DeferredRate(
                                rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 0),
                        61_000);
                JdbcLlmQuotaPolicies.reserveDeferred(
                        connection,
                        new JdbcLlmQuotaSnapshot.DeferredRate(
                                rule.id(), rule.version() + 1, team, LlmQuotaPolicy.Window.MINUTE, 1),
                        61_000);
                assertThat(JdbcLlmQuotaSnapshot.load(connection, 61_000).counters())
                        .isEmpty();
                JdbcLlmQuotaPolicies.reserveDeferred(
                        connection,
                        new JdbcLlmQuotaSnapshot.DeferredRate(
                                rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1),
                        61_000);
                connection.commit();
            }
            try (var connection = db.getConnection()) {
                assertThat(JdbcLlmQuotaSnapshot.load(connection, 61_000)
                                .counters()
                                .get(new JdbcLlmQuotaSnapshot.CounterKey(rule.id(), team))
                                .used())
                        .isOne();
                assertThat(JdbcLlmQuotaSnapshot.load(connection, 120_000).counters())
                        .isEmpty();
                // Filtering the snapshot does not delete a row an in-flight settlement may still lock.
                assertThat(JdbcLlmQuotaSnapshot.load(connection, 119_999).counters())
                        .hasSize(1);
            }
            store.replace(team, LlmQuotaStore.Scope.MODEL, "model", 1, new LlmQuotaStore.Limits(4L, 2L, 100L, 1000L));
            try (var connection = db.getConnection()) {
                assertThat(original.sameConfiguration(JdbcLlmQuotaSnapshot.load(connection)))
                        .isFalse();
                var fixed = JdbcLlmQuotaSnapshot.load(connection, 61_000);
                var revised = store.replacePolicy(
                        team,
                        rule.id(),
                        rule.version(),
                        LlmQuotaPolicy.fromJson(
                                """
                        {"name":"combined","limits":{"rpm":2,"tpm":4,"concurrency":1}}
                        """));
                connection.setAutoCommit(false);
                JdbcLlmQuotaPolicies.reserveDeferred(
                        connection,
                        new JdbcLlmQuotaSnapshot.DeferredRate(
                                rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1),
                        61_000);
                var current = JdbcLlmQuotaSnapshot.load(connection, 61_000);
                assertThat(current.policies().get(team)).containsExactly(revised);
                assertThat(current.counters()).isEmpty();
                assertThat(fixed.sameConfiguration(current)).isFalse();
                // Even an orphaned counter from the previous format must never seed a local composite window.
                try (var insert = connection.prepareStatement(
                        "INSERT INTO clever_llm_rate_counter(policy_id,bucket_id,window_slot,requests_used) VALUES(?,?,1,2)")) {
                    insert.setString(1, rule.id());
                    insert.setString(2, team);
                    assertThat(insert.executeUpdate()).isOne();
                }
                var orphaned = JdbcLlmQuotaSnapshot.load(connection, 61_000);
                assertThat(orphaned.counters()).isEmpty();
                assertThat(current.sameConfiguration(orphaned)).isTrue();
                connection.rollback();
            }
        }
    }
}
