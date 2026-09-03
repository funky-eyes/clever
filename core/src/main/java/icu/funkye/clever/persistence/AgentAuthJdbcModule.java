package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/** Owns additive schema required by dual user + agent authentication. */
public final class AgentAuthJdbcModule implements JdbcMigrationModule {
    @Override
    public String id() {
        return "agent-auth";
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "API token purpose for agent credentials",
                        AgentAuthJdbcModule::addPurposeColumn),
                new JdbcMigration(2, "Bind durable tasks to their agent credential",
                        AgentAuthJdbcModule::addTaskAgentColumn));
    }

    private static void addPurposeColumn(Connection connection) throws SQLException {
        addColumnIfMissing(connection, "clever_api_token", "purpose",
                "ALTER TABLE clever_api_token ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT 'USER'");
    }

    private static void addTaskAgentColumn(Connection connection) throws SQLException {
        addColumnIfMissing(connection, "clever_task_binding", "agent_id",
                "ALTER TABLE clever_task_binding ADD COLUMN agent_id VARCHAR(64)");
    }

    private static void addColumnIfMissing(Connection connection, String table, String column, String ddl)
            throws SQLException {
        if (columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema;
        try {
            schema = connection.getSchema();
        } catch (SQLException | AbstractMethodError unsupported) {
            schema = null;
        }
        if (columnExists(metadata, catalog, schema, table, column)) return true;
        if (columnExists(metadata, catalog, schema, table.toUpperCase(java.util.Locale.ROOT),
                column.toUpperCase(java.util.Locale.ROOT))) return true;
        return columnExists(metadata, catalog, schema, table.toLowerCase(java.util.Locale.ROOT),
                column.toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean columnExists(DatabaseMetaData metadata, String catalog, String schema,
                                        String table, String column) throws SQLException {
        try (ResultSet columns = metadata.getColumns(catalog, schema, table, column)) {
            return columns.next();
        }
    }
}
