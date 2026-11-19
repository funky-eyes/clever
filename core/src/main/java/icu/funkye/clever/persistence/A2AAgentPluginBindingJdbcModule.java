package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Durable ContextForge-compatible per-team/per-A2A-agent plugin binding storage. */
public final class A2AAgentPluginBindingJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "a2a-agent-plugin-binding";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(A2AAgentPluginBindingStore.class, new JdbcA2AAgentPluginBindingStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "a2a agent plugin bindings", A2AAgentPluginBindingJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_a2a_agent_plugin_binding (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      team_id VARCHAR(128) NOT NULL,
                      agent_name VARCHAR(512) NOT NULL,
                      plugin_id VARCHAR(255) NOT NULL,
                      mode VARCHAR(32) NOT NULL,
                      priority INTEGER NOT NULL,
                      config_json TEXT NOT NULL,
                      on_error VARCHAR(32) NOT NULL,
                      binding_reference_id VARCHAR(255),
                      created_at BIGINT NOT NULL,
                      created_by VARCHAR(255) NOT NULL,
                      updated_at BIGINT NOT NULL,
                      updated_by VARCHAR(255) NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection,
                "clever_a2a_agent_plugin_binding_ref_idx",
                "clever_a2a_agent_plugin_binding",
                false,
                "binding_reference_id");
        JdbcSchemaMigrator.ensureIndex(
                connection,
                "clever_a2a_agent_plugin_binding_resolve_idx",
                "clever_a2a_agent_plugin_binding",
                false,
                "team_id",
                "agent_name",
                "priority");
    }
}
