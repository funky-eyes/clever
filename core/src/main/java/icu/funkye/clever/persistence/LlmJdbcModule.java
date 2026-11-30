package icu.funkye.clever.persistence;

import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

public final class LlmJdbcModule implements JdbcMigrationModule, JdbcStoreModule {
    @Override
    public String id() {
        return "llm";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        var registry = new JdbcLlmRegistry(context.dataSource(), context.secretCipher());
        stores.add(LlmRegistry.class, registry);
        stores.add(LlmQuotaStore.class, new JdbcLlmQuotaStore(context.dataSource()));
        stores.add(LlmCallerStore.class, registry);
        stores.add(LlmUsageStore.class, new JdbcLlmUsageStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "Team LLM providers and model aliases", LlmJdbcModule::createTables),
                new JdbcMigration(2, "API token model grants", LlmJdbcModule::createGrants),
                new JdbcMigration(3, "Attributed LLM usage attempts", LlmJdbcModule::createUsage),
                new JdbcMigration(4, "Shared LLM quota windows and expiring leases", LlmJdbcModule::createQuotas),
                new JdbcMigration(
                        5, "Ordered LLM fallback targets and provider quota leases", LlmJdbcModule::createTargets),
                new JdbcMigration(
                        6,
                        "LLM model capability",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "capability", "VARCHAR(16) NOT NULL DEFAULT 'chat'")));
    }

    private static void createTargets(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_fallback (
                      team_id VARCHAR(36) NOT NULL, model_id VARCHAR(36) NOT NULL, priority INTEGER NOT NULL,
                      provider_id VARCHAR(36) NOT NULL, provider_model VARCHAR(255) NOT NULL,
                      PRIMARY KEY(team_id,model_id,priority), UNIQUE(team_id,model_id,provider_id),
                      FOREIGN KEY(team_id,model_id) REFERENCES clever_llm_model(team_id,id) ON DELETE CASCADE,
                      FOREIGN KEY(team_id,provider_id) REFERENCES clever_llm_provider(team_id,id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "provider_lease_ms", "BIGINT");
        JdbcSchemaMigrator.ensureIndex(
                c,
                "idx_llm_lease_provider",
                "clever_llm_usage",
                false,
                "team_id",
                "provider_id",
                "outcome",
                "provider_lease_ms");
    }

    private static void createTables(Connection connection) throws SQLException {
        try (Statement sql = connection.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_provider (
                      id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL,
                      name VARCHAR(128) NOT NULL, base_url VARCHAR(2048) NOT NULL,
                      adapter VARCHAR(32) NOT NULL, secret_enc TEXT, enabled BOOLEAN NOT NULL,
                      version BIGINT NOT NULL, UNIQUE(team_id,id), UNIQUE(team_id,name),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_model (
                      id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL,
                      name VARCHAR(128) NOT NULL, provider_id VARCHAR(36) NOT NULL,
                      provider_model VARCHAR(255) NOT NULL, enabled BOOLEAN NOT NULL, version BIGINT NOT NULL,
                      UNIQUE(team_id,name), UNIQUE(team_id,id),
                      FOREIGN KEY(team_id,provider_id) REFERENCES clever_llm_provider(team_id,id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createGrants(Connection c) throws SQLException {
        try (Statement sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_token_model (
                      token_id VARCHAR(64) NOT NULL, team_id VARCHAR(36) NOT NULL, model_id VARCHAR(36) NOT NULL,
                      PRIMARY KEY(token_id, model_id),
                      FOREIGN KEY(token_id) REFERENCES clever_api_token(jti) ON DELETE CASCADE,
                      FOREIGN KEY(team_id,model_id) REFERENCES clever_llm_model(team_id,id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createQuotas(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_quota (
                      team_id VARCHAR(36) NOT NULL, scope_kind VARCHAR(6) NOT NULL, target_id VARCHAR(64) NOT NULL,
                      caller_fk VARCHAR(64), model_fk VARCHAR(36), enabled BOOLEAN NOT NULL, version BIGINT NOT NULL,
                      rpm BIGINT, concurrency_limit BIGINT, tpm BIGINT, daily_tokens BIGINT,
                      minute_slot BIGINT NOT NULL DEFAULT 0, day_slot BIGINT NOT NULL DEFAULT 0,
                      requests_used BIGINT NOT NULL DEFAULT 0, minute_used DECIMAL(38,0) NOT NULL DEFAULT 0,
                      day_used DECIMAL(38,0) NOT NULL DEFAULT 0, PRIMARY KEY(team_id,scope_kind,target_id),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE,
                      FOREIGN KEY(caller_fk) REFERENCES clever_api_token(jti) ON DELETE CASCADE,
                      FOREIGN KEY(team_id,model_fk) REFERENCES clever_llm_model(team_id,id) ON DELETE CASCADE
                    )
                    """);
        }
        for (String scope : List.of("caller", "model")) {
            String lease = scope + "_lease_ms";
            JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", lease, "BIGINT");
            JdbcSchemaMigrator.ensureIndex(
                    c, "idx_llm_lease_" + scope, "clever_llm_usage", false, "team_id", scope + "_id", "outcome", lease);
        }
    }

    private static void createUsage(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_usage (
                     request_id VARCHAR(36) NOT NULL, attempt_no INTEGER NOT NULL,
                     team_id VARCHAR(36) NOT NULL, caller_id VARCHAR(64) NOT NULL, model_id VARCHAR(36) NOT NULL,
                     alias_name VARCHAR(128) NOT NULL, provider_id VARCHAR(36) NOT NULL, provider_model VARCHAR(255) NOT NULL,
                     streaming BOOLEAN NOT NULL, started_ms BIGINT NOT NULL, outcome VARCHAR(32) NOT NULL,
                     usage_state VARCHAR(32) NOT NULL, duration_ns BIGINT, first_content_ns BIGINT,
                     input_tokens BIGINT, output_tokens BIGINT, cached_tokens BIGINT, total_tokens BIGINT,
                     PRIMARY KEY(request_id,attempt_no), FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(c, "idx_llm_usage_caller", "clever_llm_usage", false, "team_id", "caller_id");
        JdbcSchemaMigrator.ensureIndex(c, "idx_llm_usage_model", "clever_llm_usage", false, "team_id", "model_id");
    }
}
