package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcPluginRuntimeStore;
import icu.funkye.clever.plugins.PluginRuntimeStore;

import java.util.List;

/** Durable multi-replica plugin runtime overrides. */
public final class PluginRuntimeJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "plugin-runtime";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(PluginRuntimeStore.class, new JdbcPluginRuntimeStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "plugin runtime global and mode overrides", connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute(
                        """
                        CREATE TABLE IF NOT EXISTS clever_plugin_runtime_global (
                          runtime_key VARCHAR(32) NOT NULL PRIMARY KEY,
                          globally_enabled BOOLEAN NOT NULL,
                          updated_at BIGINT NOT NULL,
                          updated_by VARCHAR(255) NOT NULL
                        )
                        """);
                statement.execute(
                        """
                        CREATE TABLE IF NOT EXISTS clever_plugin_runtime_mode (
                          plugin_name VARCHAR(255) NOT NULL PRIMARY KEY,
                          mode VARCHAR(32) NOT NULL,
                          updated_at BIGINT NOT NULL,
                          updated_by VARCHAR(255) NOT NULL
                        )
                        """);
            }
        }));
    }
}
