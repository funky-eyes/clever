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
        return List.of(new JdbcMigration(1, "API token purpose for agent credentials",
                AgentAuthJdbcModule::addPurposeColumn));
    }

    private static void addPurposeColumn(Connection connection) throws SQLException {
        if (columnExists(connection, "clever_api_token", "purpose")) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE clever_api_token ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT 'USER'");
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = connection.getSchema();
        if (columnExists(metadata, catalog, schema, table, column)) return true;
        if (columnExists(metadata, catalog, schema, table.toUpperCase(java.util.Locale.ROOT), column.toUpperCase(java.util.Locale.ROOT))) return true;
        return columnExists(metadata, catalog, schema, table.toLowerCase(java.util.Locale.ROOT), column.toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean columnExists(DatabaseMetaData metadata, String catalog, String schema,
                                        String table, String column) throws SQLException {
        try (ResultSet columns = metadata.getColumns(catalog, schema, table, column)) {
            return columns.next();
        }
    }
}
