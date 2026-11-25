package icu.funkye.clever.persistence;

import icu.funkye.clever.mcpapps.AppBridgeSessionStore;
import icu.funkye.clever.mcpapps.JdbcAppBridgeSessionStore;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Runtime store and schema ownership for MCP Apps. The historical AppBridge table remains a core migration. */
public final class McpAppsJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "mcp_apps";
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(
                        1, "persist MCP Apps AppBridge lifecycle state", McpAppsJdbcModule::addLifecycleState),
                new JdbcMigration(
                        2,
                        "bind MCP Apps AppBridge sessions to workload identity",
                        McpAppsJdbcModule::addWorkloadBinding));
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(AppBridgeSessionStore.class, new JdbcAppBridgeSessionStore(context.dataSource()));
    }

    private static void addLifecycleState(Connection connection) throws SQLException {
        ensureColumn(
                connection, "clever_appbridge_session", "lifecycle_state", "VARCHAR(32) NOT NULL DEFAULT 'created'");
    }

    private static void addWorkloadBinding(Connection connection) throws SQLException {
        ensureColumn(connection, "clever_appbridge_session", "workload_id", "VARCHAR(36)");
        // Pre-v2 rows do not record whether they were created by a human-only principal or by a delegated workload.
        // AppBridge sessions are short-lived, so invalidate the ambiguous rows instead of silently treating them as
        // human sessions and allowing a workload identity switch to reuse an old security binding.
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM clever_appbridge_session");
        }
    }

    private static void ensureColumn(Connection connection, String table, String column, String definition)
            throws SQLException {
        if (columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/McpAppsJdbcModule.java:57", e);
            if (!columnExists(connection, table, column)) throw e;
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName : candidates(table)) {
            for (String columnName : candidates(column)) {
                try (ResultSet rs = metadata.getColumns(connection.getCatalog(), schema, tableName, columnName)) {
                    if (rs.next()) return true;
                }
            }
        }
        return false;
    }

    private static List<String> candidates(String identifier) {
        return List.of(identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
    }
}
