package icu.funkye.clever.persistence;

import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.llm.LlmJdbcChatCache;
import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSharedChatCache;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmFileStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmJobStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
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
        stores.add(LlmFileStore.class, new JdbcLlmFileStore(context.dataSource()));
        var usage = new JdbcLlmUsageStore(context.dataSource());
        stores.add(LlmJobStore.class, new JdbcLlmJobStore(context.dataSource(), usage.objectEvents()));
        stores.add(LlmQuotaStore.class, new JdbcLlmQuotaStore(context.dataSource()));
        stores.add(LlmCallerStore.class, registry);
        stores.add(
                LlmProviderAccountStore.class,
                new JdbcLlmProviderAccountStore(context.dataSource(), context.secretCipher()));
        stores.add(LlmUsageStore.class, usage);
        String dialect = context.dialect().id();
        if (supportsSharedChatCache(dialect)) {
            stores.add(LlmSharedChatCache.class, new LlmJdbcChatCache(context.dataSource(), "mysql".equals(dialect)));
        }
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
                                connection, "clever_llm_model", "capability", "VARCHAR(16) NOT NULL DEFAULT 'chat'")),
                new JdbcMigration(
                        7,
                        "Platform LLM catalog and team grants",
                        connection ->
                                createPlatformCatalog(connection, dialect.id().equalsIgnoreCase("mysql"))),
                new JdbcMigration(8, "Platform LLM usage and quotas", connection -> {
                    boolean mysql = dialect.id().equalsIgnoreCase("mysql");
                    try (var sql = connection.createStatement()) {
                        for (String table : List.of("clever_llm_quota", "clever_llm_usage")) {
                            sql.executeUpdate("INSERT INTO clever_llm_scope(id,team_id) SELECT DISTINCT t.id,t.id FROM "
                                    + table + " x JOIN clever_team t ON t.id=x.team_id WHERE NOT EXISTS "
                                    + "(SELECT 1 FROM clever_llm_scope s WHERE s.id=t.id)");
                            addScopeForeignKey(connection, sql, table, "fk_" + table + "_scope");
                            dropForeignKey(connection, sql, mysql, table, "team_id", "clever_team");
                        }
                    }
                }),
                new JdbcMigration(9, "Weighted LLM routing policies", connection -> {
                    JdbcSchemaMigrator.ensureColumn(
                            connection,
                            "clever_llm_model",
                            "routing_strategy",
                            "VARCHAR(24) NOT NULL DEFAULT 'failover'");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "primary_weight", "INTEGER NOT NULL DEFAULT 1");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_fallback", "target_weight", "INTEGER NOT NULL DEFAULT 1");
                }),
                new JdbcMigration(
                        10,
                        "LLM retry policy",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "retry_policy", "VARCHAR(256)")),
                new JdbcMigration(11, "LLM target health and cooldown", LlmJdbcModule::createHealth),
                new JdbcMigration(12, "LLM prices, spend estimates and team budgets", LlmJdbcModule::createSpend),
                new JdbcMigration(13, "LLM routing observations", LlmJdbcModule::createRoutingObservations),
                new JdbcMigration(14, "Anthropic prompt cache policy and creation usage", connection -> {
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "anthropic_prompt_cache", "VARCHAR(8)");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_usage", "cache_creation_tokens", "BIGINT");
                }),
                new JdbcMigration(
                        15,
                        "LLM attempt diagnostics fallback attribution",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_usage", "route_fallback", "BOOLEAN")),
                new JdbcMigration(16, "Conditional LLM request quota policies", LlmJdbcModule::createRatePolicies),
                new JdbcMigration(17, "LLM Chat guardrails and exact response cache policy", connection -> {
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "chat_policy_version", "BIGINT NOT NULL DEFAULT 0");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_guardrails", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "chat_cache_ttl_seconds", "INTEGER NOT NULL DEFAULT 0");
                }),
                new JdbcMigration(18, "LLM external Chat guardrails and semantic response cache policy", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_external_guardrails", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "chat_inspector_secret_enc", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_semantic_cache", "TEXT");
                }),
                new JdbcMigration(19, "LLM semantic Chat routing and ensemble policy", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_semantic_routing", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_ensemble", "TEXT");
                }),
                new JdbcMigration(
                        20, "Scoped LLM spend budgets and threshold alerts", LlmJdbcModule::createScopedBudgets),
                new JdbcMigration(21, "Chat audio output model capability", connection -> {
                    try (var sql = connection.createStatement()) {
                        sql.execute(
                                dialect.id().equalsIgnoreCase("mysql")
                                        ? "ALTER TABLE clever_llm_model MODIFY COLUMN capability VARCHAR(24) NOT NULL DEFAULT 'chat'"
                                        : "ALTER TABLE clever_llm_model ALTER COLUMN capability SET DATA TYPE VARCHAR(24)");
                    }
                }),
                new JdbcMigration(22, "Provider-backed LLM file ownership", LlmJdbcModule::createFiles),
                new JdbcMigration(23, "Provider-backed LLM job ownership and usage", LlmJdbcModule::createJobs),
                new JdbcMigration(24, "LLM request routing explanations", LlmJdbcModule::createExplanations),
                new JdbcMigration(25, "LLM provider key accounts", LlmJdbcModule::createProviderAccounts),
                new JdbcMigration(26, "Calendar-quarter LLM spend budgets", LlmJdbcModule::addBudgetPeriods),
                new JdbcMigration(27, "Conditional LLM spend budgets", LlmJdbcModule::createConditionalBudgets),
                new JdbcMigration(
                        28, "LLM provider resource tags and spend attribution", LlmJdbcModule::createProviderTags),
                new JdbcMigration(29, "Headroom Chat compression policy", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_headroom", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "chat_headroom_secret_enc", "TEXT");
                }),
                new JdbcMigration(
                        30,
                        "LLM credential account and team member attribution",
                        LlmJdbcModule::addCredentialAttribution),
                new JdbcMigration(31, "LLM routing priority tiers", connection -> {
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_model", "primary_priority_tier", "INTEGER NOT NULL DEFAULT 0");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_fallback", "priority_tier", "INTEGER NOT NULL DEFAULT 0");
                }),
                new JdbcMigration(
                        32,
                        "Provider-reported LLM audio duration",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_usage", "audio_duration_ms", "BIGINT")),
                new JdbcMigration(
                        33,
                        "LLM routing tags",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "routing_tags", "TEXT")),
                new JdbcMigration(34, "LLM audio duration rate and admission snapshot", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_price", "audio_rate", "DECIMAL(38,12)");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_spend", "audio_rate", "DECIMAL(38,12)");
                }),
                new JdbcMigration(
                        35,
                        "LLM per-target inference timeouts",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "attempt_timeouts", "TEXT")),
                new JdbcMigration(
                        36,
                        "LLM model caller IP restrictions",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "allowed_cidrs", "TEXT")),
                new JdbcMigration(
                        37,
                        "Governed LLM passthrough mounts",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "passthrough_match", "TEXT")),
                new JdbcMigration(
                        38,
                        "LLM Chat cache backend",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection,
                                "clever_llm_model",
                                "chat_cache_backend",
                                "VARCHAR(12) NOT NULL DEFAULT 'memory'")),
                new JdbcMigration(
                        39,
                        "LLM per-target Responses surfaces",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "responses_surfaces", "TEXT")),
                new JdbcMigration(40, "LLM per-target caller IP restrictions", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_model", "primary_allowed_cidrs", "TEXT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_fallback", "allowed_cidrs", "TEXT");
                }),
                new JdbcMigration(
                        41,
                        "LLM per-target reasoning effort mappings",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "effort_mappings", "TEXT")),
                new JdbcMigration(42, "LLM background target health", LlmJdbcModule::createBackgroundHealth),
                new JdbcMigration(
                        43,
                        "LLM provider request parameters",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_provider", "request_parameters", "TEXT")),
                new JdbcMigration(
                        44, "Shared SQL LLM Chat cache", connection -> createChatCache(connection, dialect.id())),
                new JdbcMigration(
                        45,
                        "LLM per-target instruction policies",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "instruction_policies", "TEXT")),
                new JdbcMigration(46, "Pseudonymous LLM usage attribution", connection -> {
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_usage", "attribution_user_key", "CHAR(64)");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_usage", "attribution_issuer_key", "CHAR(64)");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_usage", "attribution_mapping_key", "CHAR(64)");
                    JdbcSchemaMigrator.ensureIndex(
                            connection,
                            "idx_llm_usage_team_started",
                            "clever_llm_usage",
                            false,
                            "team_id",
                            "started_ms");
                }),
                new JdbcMigration(
                        47,
                        "LLM consistent hash inputs and per-target retries",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection, "clever_llm_model", "routing_options", "TEXT")),
                new JdbcMigration(48, "LLM conditional caller and model budget tags", LlmJdbcModule::budgetTags),
                new JdbcMigration(
                        49,
                        "LLM Chat cache reuse scope",
                        connection -> JdbcSchemaMigrator.ensureColumn(
                                connection,
                                "clever_llm_model",
                                "chat_cache_scope",
                                "VARCHAR(12) NOT NULL DEFAULT 'caller'")),
                new JdbcMigration(50, "LLM team budget terminal spend projection", connection -> {
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_spend", "team_posted", "BOOLEAN NOT NULL DEFAULT FALSE");
                    JdbcSchemaMigrator.ensureIndex(
                            connection,
                            "idx_llm_spend_unposted",
                            "clever_llm_spend",
                            false,
                            "team_id",
                            "currency",
                            "team_posted",
                            "admitted_ms");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_team_budget", "posted_currency", "VARCHAR(3)");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_team_budget", "posted_version", "BIGINT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_team_budget", "posted_start_ms", "BIGINT");
                    JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_team_budget", "posted_end_ms", "BIGINT");
                    JdbcSchemaMigrator.ensureColumn(
                            connection, "clever_llm_team_budget", "posted_amount", "DECIMAL(50,12)");
                }),
                new JdbcMigration(51, "LLM blocking budget balances", LlmJdbcModule::createBudgetBalances));
    }

    private static void createBudgetBalances(Connection c) throws SQLException {
        // Existing terminal quotes need no rewrite. A legacy insert after cutover defaults to 0.
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_spend", "balance_phase", "SMALLINT NOT NULL DEFAULT 2");
        try (var sql = c.createStatement()) {
            sql.executeUpdate("ALTER TABLE clever_llm_spend ALTER COLUMN balance_phase SET DEFAULT 0");
            sql.executeUpdate(
                    "UPDATE clever_llm_spend SET balance_phase=1 WHERE balance_phase=2 AND quote_state='pending'");
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_budget_balance (
                      team_id VARCHAR(36) NOT NULL, scope_kind VARCHAR(12) NOT NULL, target_key VARCHAR(64) NOT NULL,
                      policy_version BIGINT NOT NULL, currency VARCHAR(3) NOT NULL,
                      starts_at_ms BIGINT NOT NULL, resets_at_ms BIGINT NOT NULL,
                      settled_amount DECIMAL(50,12) NOT NULL CHECK (settled_amount >= 0),
                      pending_amount DECIMAL(50,12) NOT NULL CHECK (pending_amount >= 0),
                      PRIMARY KEY(team_id,scope_kind,target_key),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                c, "idx_llm_spend_balance_phase", "clever_llm_spend", false, "team_id", "balance_phase", "quote_state");
        JdbcSchemaMigrator.ensureIndex(
                c,
                "idx_llm_spend_terminal",
                "clever_llm_spend",
                false,
                "team_id",
                "currency",
                "balance_phase",
                "team_posted",
                "admitted_ms");
    }

    private static void budgetTags(Connection c) throws SQLException {
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "caller_tags", "TEXT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "model_tags", "TEXT");
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                CREATE TABLE IF NOT EXISTS clever_llm_budget_tags (
                  team_id VARCHAR(36) NOT NULL, subject_key VARCHAR(88) NOT NULL, version BIGINT NOT NULL, tags TEXT,
                  PRIMARY KEY(team_id,subject_key), FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                )
                """);
            for (String kind : List.of("caller", "model", "target")) {
                sql.execute(
                        """
                    CREATE TABLE IF NOT EXISTS clever_llm_usage_%s_tag (
                      request_id VARCHAR(36) NOT NULL, attempt_no INTEGER NOT NULL,
                      tag_key VARCHAR(63) NOT NULL, tag_value VARCHAR(256) NOT NULL,
                      PRIMARY KEY (request_id,attempt_no,tag_key),
                      FOREIGN KEY (request_id,attempt_no)
                        REFERENCES clever_llm_usage(request_id,attempt_no) ON DELETE CASCADE
                    )
                    """
                                .formatted(kind));
            }
        }
    }

    private static boolean supportsSharedChatCache(String dialect) {
        return "postgresql".equals(dialect) || "mysql".equals(dialect);
    }

    private static void createChatCache(Connection connection, String dialect) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE clever_llm_model SET chat_cache_backend='auto'"
                    + " WHERE chat_cache_backend='redis' OR chat_policy_version=0 AND chat_cache_backend='memory'");
            sql.executeUpdate("ALTER TABLE clever_llm_model ALTER COLUMN chat_cache_backend SET DEFAULT 'auto'");
            if (!supportsSharedChatCache(dialect)) return;
            boolean mysql = "mysql".equals(dialect);
            sql.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_chat_cache (
                      slot INTEGER PRIMARY KEY, digest VARCHAR(64) NOT NULL, generation VARCHAR(36) NOT NULL,
                      expires_at BIGINT NOT NULL, reply %s NOT NULL, partition_digest VARCHAR(64), embedding %s)
                    """
                            .formatted(mysql ? "MEDIUMBLOB" : "BYTEA", mysql ? "BLOB" : "BYTEA"));
            JdbcSchemaMigrator.ensureIndex(
                    connection,
                    "idx_llm_chat_partition",
                    "clever_llm_chat_cache",
                    false,
                    "partition_digest",
                    "expires_at",
                    "slot");
        }
    }

    private static void createJobs(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_job (
                      id VARCHAR(64) PRIMARY KEY, kind VARCHAR(24) NOT NULL, team_id VARCHAR(36) NOT NULL,
                      caller_id VARCHAR(64) NOT NULL, alias_name VARCHAR(128) NOT NULL, model_id VARCHAR(36) NOT NULL,
                      provider_id VARCHAR(36) NOT NULL, provider_version BIGINT NOT NULL, provider_model VARCHAR(255) NOT NULL,
                      upstream_id VARCHAR(255) NOT NULL, upstream_id_hash CHAR(64) NOT NULL, created_at BIGINT NOT NULL,
                      revision BIGINT NOT NULL, public_snapshot TEXT NOT NULL, job_status VARCHAR(32) NOT NULL,
                      terminal BOOLEAN NOT NULL, input_tokens BIGINT, output_tokens BIGINT, trained_tokens BIGINT,
                      trained_model VARCHAR(512),
                      UNIQUE(provider_id,kind,upstream_id_hash),
                      FOREIGN KEY(team_id) REFERENCES clever_llm_scope(id) ON DELETE CASCADE)
                    """);
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_job_input (
                      job_id VARCHAR(64) NOT NULL, field_name VARCHAR(32) NOT NULL, public_id VARCHAR(64) NOT NULL,
                      upstream_id VARCHAR(255) NOT NULL, alias_name VARCHAR(128) NOT NULL, model_id VARCHAR(36) NOT NULL,
                      PRIMARY KEY(job_id,field_name),
                      FOREIGN KEY(job_id) REFERENCES clever_llm_job(id) ON DELETE CASCADE)
                    """);
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_job_event (
                      job_id VARCHAR(64) NOT NULL, public_id VARCHAR(96) NOT NULL, native_id VARCHAR(255) NOT NULL,
                      PRIMARY KEY(job_id,public_id), FOREIGN KEY(job_id) REFERENCES clever_llm_job(id) ON DELETE CASCADE)
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection, "idx_llm_job_page", "clever_llm_job", false, "team_id", "kind", "created_at", "id");
        JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_file", "source_job_id", "VARCHAR(64)");
        JdbcSchemaMigrator.ensureColumn(
                connection, "clever_llm_file", "output_deleted", "BOOLEAN DEFAULT FALSE NOT NULL");
    }

    private static void createProviderAccounts(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_provider_account (
                      id VARCHAR(36) PRIMARY KEY, provider_id VARCHAR(36) NOT NULL UNIQUE,
                      version BIGINT NOT NULL, enabled BOOLEAN NOT NULL, secret_enc TEXT,
                      bound_adapter VARCHAR(32), bound_base_url VARCHAR(2048),
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE
                    )
                    """);
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_provider_account_limit (
                      provider_id VARCHAR(36) NOT NULL, account_id VARCHAR(36) NOT NULL,
                      version BIGINT NOT NULL, cooldown_until_ms BIGINT NOT NULL, last_rate_limit_at_ms BIGINT NOT NULL,
                      rate_limit_count BIGINT NOT NULL, last_reason VARCHAR(32) NOT NULL,
                      PRIMARY KEY(provider_id,account_id),
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureColumn(connection, "clever_llm_usage", "account_id", "VARCHAR(36)");
        JdbcSchemaMigrator.ensureIndex(
                connection,
                "idx_llm_usage_account",
                "clever_llm_usage",
                false,
                "provider_id",
                "account_id",
                "started_ms");
    }

    private static void createExplanations(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_route_explanation (
                      request_id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL,
                      caller_id VARCHAR(64) NOT NULL, identity_key CHAR(64), local_token BOOLEAN NOT NULL,
                      recorded_ms BIGINT NOT NULL, alias_name VARCHAR(128), route_strategy VARCHAR(32),
                      response_status INTEGER NOT NULL, response_reason VARCHAR(40) NOT NULL, decisions_json TEXT NOT NULL,
                      FOREIGN KEY(team_id) REFERENCES clever_llm_scope(id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection, "idx_llm_explanation_expiry", "clever_llm_route_explanation", false, "recorded_ms");
    }

    private static void createFiles(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_file (
                      id VARCHAR(64) PRIMARY KEY, team_id VARCHAR(36) NOT NULL,
                      alias_name VARCHAR(128) NOT NULL, model_id VARCHAR(36) NOT NULL,
                      provider_id VARCHAR(36) NOT NULL, provider_version BIGINT NOT NULL,
                      upstream_id VARCHAR(255) NOT NULL, upstream_id_hash CHAR(64) NOT NULL,
                      filename VARCHAR(255) NOT NULL, purpose VARCHAR(32) NOT NULL,
                      size_bytes BIGINT NOT NULL, created_at BIGINT NOT NULL, file_status VARCHAR(16),
                      expires_at BIGINT,
                      UNIQUE(provider_id,upstream_id_hash),
                      FOREIGN KEY(team_id,model_id) REFERENCES clever_llm_model(team_id,id) ON DELETE CASCADE,
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE)
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection, "idx_llm_file_page", "clever_llm_file", false, "team_id", "created_at", "id");
    }

    private static void createRatePolicies(Connection connection) throws SQLException {
        try (var sql = connection.createStatement()) {
            sql.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_rate_policy (
                      id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) NOT NULL,
                      version BIGINT NOT NULL, enabled BOOLEAN NOT NULL, definition TEXT NOT NULL,
                      FOREIGN KEY(team_id) REFERENCES clever_llm_scope(id) ON DELETE CASCADE)
                    """);
            sql.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_rate_counter (
                      policy_id VARCHAR(36) NOT NULL, bucket_id VARCHAR(64) NOT NULL,
                      window_slot BIGINT NOT NULL, requests_used BIGINT NOT NULL,
                      PRIMARY KEY(policy_id,bucket_id),
                      FOREIGN KEY(policy_id) REFERENCES clever_llm_rate_policy(id) ON DELETE CASCADE)
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection, "idx_llm_rate_policy_team", "clever_llm_rate_policy", false, "team_id", "enabled");
    }

    private static void createRoutingObservations(Connection c) throws SQLException {
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "route_kind", "VARCHAR(16)");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "route_provider_version", "BIGINT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "route_model_key", "VARCHAR(64)");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "route_started_ms", "BIGINT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "route_expires_at_ms", "BIGINT");
        JdbcSchemaMigrator.ensureIndex(
                c,
                "idx_llm_route_latency",
                "clever_llm_usage",
                false,
                "team_id",
                "model_id",
                "provider_id",
                "route_provider_version",
                "route_model_key",
                "route_kind",
                "streaming",
                "route_started_ms");
        JdbcSchemaMigrator.ensureIndex(
                c,
                "idx_llm_route_active",
                "clever_llm_usage",
                false,
                "team_id",
                "model_id",
                "provider_id",
                "route_provider_version",
                "route_model_key",
                "outcome",
                "route_expires_at_ms");
    }

    private static void createSpend(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_price (
                      provider_id VARCHAR(36) NOT NULL, model_key VARCHAR(64) NOT NULL, version BIGINT NOT NULL,
                      currency VARCHAR(3), input_rate DECIMAL(38,12), cached_rate DECIMAL(38,12),
                      output_rate DECIMAL(38,12), hold_amount DECIMAL(38,12),
                      PRIMARY KEY(provider_id,model_key),
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE
                    )
                    """);
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_team_budget (
                      team_id VARCHAR(36) PRIMARY KEY, version BIGINT NOT NULL, currency VARCHAR(3) NOT NULL,
                      daily_limit DECIMAL(38,12),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_spend (
                      request_id VARCHAR(36) NOT NULL, attempt_no INTEGER NOT NULL, team_id VARCHAR(36) NOT NULL,
                      price_version BIGINT NOT NULL, currency VARCHAR(3) NOT NULL,
                      input_rate DECIMAL(38,12) NOT NULL, cached_rate DECIMAL(38,12) NOT NULL,
                      output_rate DECIMAL(38,12) NOT NULL, hold_amount DECIMAL(38,12) NOT NULL,
                      admitted_ms BIGINT NOT NULL, hold_until BIGINT NOT NULL, quote_state VARCHAR(12) NOT NULL,
                      estimated_amount DECIMAL(38,12),
                      PRIMARY KEY(request_id,attempt_no),
                      FOREIGN KEY(request_id,attempt_no) REFERENCES clever_llm_usage(request_id,attempt_no) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                c, "idx_llm_spend_team_day", "clever_llm_spend", false, "team_id", "currency", "admitted_ms");
    }

    private static void createConditionalBudgets(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_conditional_budget (
                      team_id VARCHAR(36) NOT NULL, id VARCHAR(36) NOT NULL, version BIGINT NOT NULL,
                      caller_id VARCHAR(64), model_id VARCHAR(36), provider_id VARCHAR(36),
                      currency VARCHAR(3) NOT NULL, spend_limit DECIMAL(38,12),
                      budget_period VARCHAR(8) NOT NULL, budget_timezone VARCHAR(64) NOT NULL,
                      PRIMARY KEY(team_id,id),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createScopedBudgets(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_scoped_budget (
                      team_id VARCHAR(36) NOT NULL, scope_kind VARCHAR(8) NOT NULL, target_key VARCHAR(64) NOT NULL,
                      version BIGINT NOT NULL, currency VARCHAR(3) NOT NULL, daily_limit DECIMAL(38,12),
                      enforcement VARCHAR(5) NOT NULL, thresholds VARCHAR(80) NOT NULL,
                      PRIMARY KEY(team_id,scope_kind,target_key),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_budget_alert (
                      id VARCHAR(64) PRIMARY KEY, team_id VARCHAR(36) NOT NULL, scope_kind VARCHAR(8) NOT NULL,
                      target_id VARCHAR(64) NOT NULL, threshold_percent INTEGER NOT NULL, period_start_ms BIGINT NOT NULL,
                      currency VARCHAR(3) NOT NULL, budget_limit DECIMAL(38,12) NOT NULL,
                      charged_amount DECIMAL(38,12) NOT NULL, created_at_ms BIGINT NOT NULL, status VARCHAR(9) NOT NULL,
                      attempts INTEGER NOT NULL, next_attempt_ms BIGINT NOT NULL, lease_active BOOLEAN NOT NULL,
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                c, "idx_llm_alert_team", "clever_llm_budget_alert", false, "team_id", "created_at_ms", "id");
        JdbcSchemaMigrator.ensureIndex(
                c, "idx_llm_alert_ready", "clever_llm_budget_alert", false, "status", "next_attempt_ms", "id");
    }

    private static void createHealth(Connection c) throws SQLException {
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_model", "health_policy", "VARCHAR(128)");
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_target_health (
                      model_id VARCHAR(36) NOT NULL, provider_id VARCHAR(36) NOT NULL,
                      model_version BIGINT NOT NULL, provider_version BIGINT NOT NULL,
                      generation BIGINT NOT NULL, failures INTEGER NOT NULL,
                      cooldown_until BIGINT NOT NULL, recovery_id VARCHAR(36), recovery_until BIGINT NOT NULL,
                      PRIMARY KEY(model_id,provider_id),
                      FOREIGN KEY(model_id) REFERENCES clever_llm_model(id) ON DELETE CASCADE,
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createBackgroundHealth(Connection c) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_background_health (
                      model_id VARCHAR(36) PRIMARY KEY, provider_id VARCHAR(36) NOT NULL,
                      model_version BIGINT NOT NULL, provider_version BIGINT NOT NULL,
                      due_at BIGINT NOT NULL, lease_id VARCHAR(36), lease_until BIGINT NOT NULL,
                      unhealthy_until BIGINT NOT NULL, checked_at BIGINT, status_code INTEGER,
                      FOREIGN KEY(model_id) REFERENCES clever_llm_model(id) ON DELETE CASCADE,
                      FOREIGN KEY(provider_id) REFERENCES clever_llm_provider(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void addBudgetPeriods(Connection c) throws SQLException {
        for (String table : List.of("clever_llm_team_budget", "clever_llm_scoped_budget")) {
            JdbcSchemaMigrator.ensureColumn(c, table, "budget_period", "VARCHAR(8) NOT NULL DEFAULT 'DAY'");
            JdbcSchemaMigrator.ensureColumn(c, table, "budget_timezone", "VARCHAR(64) NOT NULL DEFAULT 'UTC'");
        }
        JdbcSchemaMigrator.ensureColumn(
                c, "clever_llm_budget_alert", "budget_period", "VARCHAR(8) NOT NULL DEFAULT 'DAY'");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_budget_alert", "period_reset_ms", "BIGINT");
    }

    private static void createPlatformCatalog(Connection c, boolean mysql) throws SQLException {
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_scope (
                      id VARCHAR(36) PRIMARY KEY, team_id VARCHAR(36) UNIQUE,
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE
                    )
                    """);
            sql.executeUpdate(
                    """
                    INSERT INTO clever_llm_scope(id,team_id)
                    SELECT DISTINCT p.team_id,p.team_id FROM clever_llm_provider p
                    WHERE p.team_id <> '@platform'
                    AND NOT EXISTS (SELECT 1 FROM clever_llm_scope s WHERE s.id=p.team_id)
                    """);
            sql.executeUpdate(
                    """
                    INSERT INTO clever_llm_scope(id)
                    SELECT '@platform' WHERE NOT EXISTS (SELECT 1 FROM clever_llm_scope WHERE id='@platform')
                    """);
            addScopeForeignKey(c, sql, "clever_llm_provider", "fk_llm_provider_scope");
            dropForeignKey(c, sql, mysql, "clever_llm_provider", "team_id", "clever_team");
            addScopeForeignKey(c, sql, "clever_llm_model", "fk_llm_model_scope");
            JdbcSchemaMigrator.ensureColumn(c, "clever_llm_model", "catalog_model_id", "VARCHAR(36)");
            if (mysql) dropForeignKey(c, sql, true, "clever_llm_model", "provider_id", "clever_llm_provider");
            sql.execute(
                    mysql
                            ? "ALTER TABLE clever_llm_model MODIFY COLUMN provider_id VARCHAR(36) NULL"
                            : "ALTER TABLE clever_llm_model ALTER COLUMN provider_id DROP NOT NULL");
            if (llmForeignKey(c, "clever_llm_model", "provider_id", "clever_llm_provider") == null)
                sql.execute(
                        """
                        ALTER TABLE clever_llm_model ADD CONSTRAINT fk_llm_model_provider
                        FOREIGN KEY(team_id,provider_id) REFERENCES clever_llm_provider(team_id,id) ON DELETE CASCADE
                        """);
            if (llmForeignKey(c, "clever_llm_model", "catalog_model_id", "clever_llm_model") == null)
                sql.execute(
                        """
                        ALTER TABLE clever_llm_model ADD CONSTRAINT fk_llm_model_catalog
                        FOREIGN KEY(catalog_model_id) REFERENCES clever_llm_model(id)
                        """);
        }
        JdbcSchemaMigrator.ensureIndex(
                c, "uq_llm_team_catalog_model", "clever_llm_model", true, "team_id", "catalog_model_id");
        JdbcSchemaMigrator.ensureIndex(
                c, "idx_llm_catalog_model_team", "clever_llm_model", false, "catalog_model_id", "team_id");
    }

    private static void addScopeForeignKey(Connection c, Statement sql, String table, String name) throws SQLException {
        if (llmForeignKey(c, table, "team_id", "clever_llm_scope") == null)
            sql.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + name
                    + " FOREIGN KEY(team_id) REFERENCES clever_llm_scope(id) ON DELETE CASCADE");
    }

    private static void dropForeignKey(
            Connection c, Statement sql, boolean mysql, String table, String column, String parent)
            throws SQLException {
        String key = llmForeignKey(c, table, column, parent);
        if (key != null) {
            String quote = c.getMetaData().getIdentifierQuoteString().strip();
            sql.execute("ALTER TABLE " + table + " DROP " + (mysql ? "FOREIGN KEY " : "CONSTRAINT ") + quote
                    + key.replace(quote, quote + quote) + quote);
        }
    }

    private static String llmForeignKey(Connection c, String table, String column, String parent) throws SQLException {
        var metadata = c.getMetaData();
        for (String name : List.of(table, table.toUpperCase(java.util.Locale.ROOT))) {
            try (var keys = metadata.getImportedKeys(c.getCatalog(), c.getSchema(), name)) {
                while (keys.next()) {
                    if (column.equalsIgnoreCase(keys.getString("FKCOLUMN_NAME"))
                            && parent.equalsIgnoreCase(keys.getString("PKTABLE_NAME")))
                        return keys.getString("FK_NAME");
                }
            }
        }
        return null;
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

    private static void createProviderTags(Connection c) throws SQLException {
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_provider", "resource_tags", "TEXT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "provider_tags", "TEXT");
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_usage_provider_tag (
                      request_id VARCHAR(36) NOT NULL, attempt_no INTEGER NOT NULL,
                      tag_key VARCHAR(63) NOT NULL, tag_value VARCHAR(256) NOT NULL,
                      PRIMARY KEY (request_id,attempt_no,tag_key),
                      FOREIGN KEY (request_id,attempt_no)
                        REFERENCES clever_llm_usage(request_id,attempt_no) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void addCredentialAttribution(Connection c) throws SQLException {
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_provider", "primary_account_tags", "TEXT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_provider_account", "tags", "TEXT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "account_tags", "TEXT");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "account_id", "VARCHAR(36)");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_conditional_budget", "member_id", "VARCHAR(36)");
        JdbcSchemaMigrator.ensureColumn(c, "clever_llm_usage", "member_id", "VARCHAR(36)");
        try (var sql = c.createStatement()) {
            sql.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_llm_usage_account_tag (
                      request_id VARCHAR(36) NOT NULL, attempt_no INTEGER NOT NULL,
                      tag_key VARCHAR(63) NOT NULL, tag_value VARCHAR(256) NOT NULL,
                      PRIMARY KEY (request_id,attempt_no,tag_key),
                      FOREIGN KEY (request_id,attempt_no)
                        REFERENCES clever_llm_usage(request_id,attempt_no) ON DELETE CASCADE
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
