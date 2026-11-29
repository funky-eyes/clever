package icu.funkye.clever.persistence;

import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageStore;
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
        stores.add(LlmCallerStore.class, registry);
        stores.add(LlmUsageStore.class, new JdbcLlmUsageStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "Team LLM providers and model aliases", LlmJdbcModule::createTables),
                new JdbcMigration(2, "API token model grants", LlmJdbcModule::createGrants),
                new JdbcMigration(3, "Attributed LLM usage attempts", LlmJdbcModule::createUsage));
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
