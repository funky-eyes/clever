package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Additive searchable projections for dual-identity data-plane audit records. */
public final class DataPlaneAuditJdbcModule implements JdbcMigrationModule {
    @Override
    public String id() {
        return "data-plane-audit";
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "Agent identity projections for audit records",
                DataPlaneAuditJdbcModule::addAgentAuditColumns));
    }

    private static void addAgentAuditColumns(Connection connection) throws SQLException {
        addColumnIfMissing(connection, "clever_audit_trail", "agent_id",
                "ALTER TABLE clever_audit_trail ADD COLUMN agent_id VARCHAR(64)");
        addColumnIfMissing(connection, "clever_audit_trail", "agent_name",
                "ALTER TABLE clever_audit_trail ADD COLUMN agent_name VARCHAR(512)");
        createIndexIfMissing(connection, "clever_audit_trail", "idx_clever_audit_agent_time",
                "CREATE INDEX idx_clever_audit_agent_time ON clever_audit_trail(agent_id,timestamp)");
    }

    private static void addColumnIfMissing(Connection connection, String table, String column, String ddl)
            throws SQLException {
        if (columnExists(connection, table, column)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        }
    }

    private static void createIndexIfMissing(Connection connection, String table, String index, String ddl)
            throws SQLException {
        if (indexExists(connection, table, index)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = schema(connection);
        return hasColumn(metadata, catalog, schema, table, column)
                || hasColumn(metadata, catalog, schema, table.toUpperCase(Locale.ROOT), column.toUpperCase(Locale.ROOT))
                || hasColumn(metadata, catalog, schema, table.toLowerCase(Locale.ROOT), column.toLowerCase(Locale.ROOT));
    }

    private static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String schema = schema(connection);
        return hasIndex(metadata, catalog, schema, table, index)
                || hasIndex(metadata, catalog, schema, table.toUpperCase(Locale.ROOT), index.toUpperCase(Locale.ROOT))
                || hasIndex(metadata, catalog, schema, table.toLowerCase(Locale.ROOT), index.toLowerCase(Locale.ROOT));
    }

    private static String schema(Connection connection) {
        try {
            return connection.getSchema();
        } catch (SQLException | AbstractMethodError unsupported) {
            return null;
        }
    }

    private static boolean hasColumn(DatabaseMetaData metadata, String catalog, String schema,
                                     String table, String column) throws SQLException {
        try (ResultSet columns = metadata.getColumns(catalog, schema, table, column)) {
            return columns.next();
        }
    }

    private static boolean hasIndex(DatabaseMetaData metadata, String catalog, String schema,
                                    String table, String index) throws SQLException {
        try (ResultSet indexes = metadata.getIndexInfo(catalog, schema, table, false, false)) {
            while (indexes.next()) {
                String name = indexes.getString("INDEX_NAME");
                if (name != null && name.equalsIgnoreCase(index)) return true;
            }
            return false;
        }
    }
}
