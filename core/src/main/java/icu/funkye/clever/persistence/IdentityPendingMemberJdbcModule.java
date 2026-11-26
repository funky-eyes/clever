package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Durable pre-login Team assignments for trusted external OIDC identities. */
public final class IdentityPendingMemberJdbcModule implements JdbcMigrationModule {
    @Override
    public String id() {
        return "identity-pending-member";
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(
                1, "pre-login external identity Team assignments", IdentityPendingMemberJdbcModule::createTable));
    }

    private static void createTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_pending_external_team_member (
                      id VARCHAR(36) PRIMARY KEY,
                      team_id VARCHAR(36) NOT NULL,
                      match_hash CHAR(64) NOT NULL,
                      issuer VARCHAR(1024) NOT NULL,
                      match_type VARCHAR(32) NOT NULL,
                      match_value VARCHAR(1024) NOT NULL,
                      role_name VARCHAR(128) NOT NULL,
                      created_at BIGINT NOT NULL,
                      UNIQUE(team_id,match_hash),
                      FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE,
                      FOREIGN KEY(role_name) REFERENCES clever_role(name)
                    )
                    """);
        }
        ensureIndex(
                connection, "idx_clever_pending_external_match", "clever_pending_external_team_member", "match_hash");
        ensureIndex(connection, "idx_clever_pending_external_team", "clever_pending_external_team_member", "team_id");
    }

    private static void ensureIndex(Connection connection, String index, String table, String... columns)
            throws SQLException {
        if (indexExists(connection, table, index)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + index + " ON " + table + "(" + String.join(",", columns) + ")");
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/IdentityPendingMemberJdbcModule.java:53", e);
            if (!indexExists(connection, table, index)) throw e;
        }
    }

    private static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName : candidates(table)) {
            try (ResultSet rs = metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String found = rs.getString("INDEX_NAME");
                    if (found != null && index.equalsIgnoreCase(found)) return true;
                }
            }
        }
        return false;
    }

    private static List<String> candidates(String identifier) {
        return List.of(identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
    }
}
