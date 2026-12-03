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
            store.createPolicy(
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
            store.replace(team, LlmQuotaStore.Scope.MODEL, "model", 1, new LlmQuotaStore.Limits(4L, 2L, 100L, 1000L));
            try (var connection = db.getConnection()) {
                assertThat(original.sameConfiguration(JdbcLlmQuotaSnapshot.load(connection)))
                        .isFalse();
            }
        }
    }
}
