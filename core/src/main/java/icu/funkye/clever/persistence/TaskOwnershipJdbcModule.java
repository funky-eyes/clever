package icu.funkye.clever.persistence;

import icu.funkye.clever.tasks.TaskBinding;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Durable task ownership schema isolated from the legacy core bootstrap DDL. */
public final class TaskOwnershipJdbcModule implements JdbcMigrationModule {
    @Override
    public String id() {
        return "task-ownership";
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(
                1, "bind asynchronous tasks to workload identity", TaskOwnershipJdbcModule::addWorkloadOwnership));
    }

    private static void addWorkloadOwnership(Connection connection) throws SQLException {
        ensureColumn(connection, "clever_task_binding", "creator_workload_id", "VARCHAR(64)");
        ensureColumn(connection, "clever_provider_task_binding", "creator_workload_id", "VARCHAR(64)");
        markLegacyRows(connection, "clever_task_binding");
        markLegacyRows(connection, "clever_provider_task_binding");
    }

    private static void markLegacyRows(Connection connection, String table) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE " + table + " SET creator_workload_id=? WHERE creator_workload_id IS NULL")) {
            ps.setString(1, TaskBinding.LEGACY_UNKNOWN_WORKLOAD);
            ps.executeUpdate();
        }
    }

    private static void ensureColumn(Connection connection, String table, String column, String definition)
            throws SQLException {
        if (columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/TaskOwnershipJdbcModule.java:47", e);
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
