package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcToolPluginBindingStore;
import icu.funkye.clever.plugins.ToolPluginBindingStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Durable ContextForge-compatible per-team/per-tool plugin binding storage. */
public final class ToolPluginBindingJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "tool-plugin-binding";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(ToolPluginBindingStore.class, new JdbcToolPluginBindingStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "tool plugin bindings", ToolPluginBindingJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_tool_plugin_binding (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      team_id VARCHAR(128) NOT NULL,
                      tool_name VARCHAR(512) NOT NULL,
                      plugin_id VARCHAR(255) NOT NULL,
                      mode VARCHAR(32) NOT NULL,
                      priority INTEGER NOT NULL,
                      config_json TEXT NOT NULL,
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
                "clever_tool_plugin_binding_ref_idx",
                "clever_tool_plugin_binding",
                false,
                "binding_reference_id");
        JdbcSchemaMigrator.ensureIndex(
                connection,
                "clever_tool_plugin_binding_resolve_idx",
                "clever_tool_plugin_binding",
                false,
                "team_id",
                "tool_name",
                "priority");
    }
}
