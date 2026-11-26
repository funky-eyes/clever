package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** JDBC module owning authoritative workload/agent identities and their credentials. */
public final class WorkloadJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<Set<String>> STRING_SET = new TypeReference<>() {};

    @Override
    public String id() {
        return "workload";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(WorkloadStore.class, new JdbcWorkloadStore(context.dataSource()));
        stores.add(WorkloadCredentialStore.class, new JdbcWorkloadCredentialStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "authoritative workload and agent catalog", WorkloadJdbcModule::createTable),
                new JdbcMigration(2, "hashed workload bearer credentials", WorkloadJdbcModule::createCredentialTable),
                new JdbcMigration(3, "workload Virtual Server authorization scope", WorkloadJdbcModule::addServerScope),
                new JdbcMigration(
                        4,
                        "normalized workload Virtual Server references",
                        WorkloadJdbcModule::createServerReferenceTable));
    }

    private static void createTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_workload (
                      id VARCHAR(36) PRIMARY KEY,
                      kind VARCHAR(32) NOT NULL,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      permissions_json TEXT NOT NULL,
                      teams_json TEXT,
                      servers_json TEXT,
                      enabled BOOLEAN NOT NULL,
                      created_by VARCHAR(64) NOT NULL,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
    }

    private static void createCredentialTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_workload_credential (
                      id VARCHAR(36) PRIMARY KEY,
                      workload_id VARCHAR(36) NOT NULL,
                      name VARCHAR(255) NOT NULL,
                      workload_name_hash CHAR(64) NOT NULL UNIQUE,
                      secret_hash CHAR(64) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT,
                      FOREIGN KEY(workload_id) REFERENCES clever_workload(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void addServerScope(Connection connection) throws SQLException {
        if (!columnExists(connection, "clever_workload", "servers_json")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE clever_workload ADD COLUMN servers_json TEXT");
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/WorkloadJdbcModule.java:95", e);
                if (!columnExists(connection, "clever_workload", "servers_json")) throw e;
            }
        }
        // Workloads created before this capability are deliberately migrated to an empty allowlist, not to
        // unrestricted access. Explicit all_servers=true is represented by NULL only after this migration exists.
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE clever_workload SET servers_json='[]' WHERE servers_json IS NULL");
        }
    }

    private static void createServerReferenceTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_workload_server (
                      workload_id VARCHAR(36) NOT NULL,
                      server_id VARCHAR(36) NOT NULL,
                      PRIMARY KEY(workload_id,server_id),
                      FOREIGN KEY(workload_id) REFERENCES clever_workload(id) ON DELETE CASCADE,
                      FOREIGN KEY(server_id) REFERENCES clever_server(id)
                    )
                    """);
        }
        ensureServerReferenceIndex(connection);
        backfillServerReferences(connection);
    }

    private static void backfillServerReferences(Connection connection) throws SQLException {
        try (PreparedStatement workloads = connection.prepareStatement(
                        "SELECT id,servers_json FROM clever_workload WHERE servers_json IS NOT NULL");
                ResultSet rows = workloads.executeQuery();
                PreparedStatement serverExists = connection.prepareStatement("SELECT 1 FROM clever_server WHERE id=?");
                PreparedStatement referenceExists = connection.prepareStatement(
                        "SELECT 1 FROM clever_workload_server WHERE workload_id=? AND server_id=?");
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO clever_workload_server(workload_id,server_id) VALUES (?,?)")) {
            while (rows.next()) {
                String workloadId = rows.getString(1);
                Set<String> serverIds;
                try {
                    serverIds = JSON.readValue(rows.getString(2), STRING_SET);
                } catch (Exception e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/WorkloadJdbcModule.java:139", e);
                    throw new SQLException("Invalid servers_json for Workload " + workloadId, e);
                }
                if (serverIds == null || serverIds.isEmpty()) continue;
                for (String serverId : serverIds) {
                    serverExists.setString(1, serverId);
                    try (ResultSet found = serverExists.executeQuery()) {
                        if (!found.next()) {
                            throw new SQLException(
                                    "Workload " + workloadId + " references missing Virtual Server " + serverId);
                        }
                    }
                    referenceExists.setString(1, workloadId);
                    referenceExists.setString(2, serverId);
                    try (ResultSet found = referenceExists.executeQuery()) {
                        if (found.next()) continue;
                    }
                    insert.setString(1, workloadId);
                    insert.setString(2, serverId);
                    insert.executeUpdate();
                }
            }
        }
    }

    private static void ensureServerReferenceIndex(Connection connection) throws SQLException {
        String index = "idx_workload_server_server";
        if (indexExists(connection, "clever_workload_server", index)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + index + " ON clever_workload_server(server_id)");
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/WorkloadJdbcModule.java:171", e);
            if (!indexExists(connection, "clever_workload_server", index)) throw e;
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

    private static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName : candidates(table)) {
            try (ResultSet rs = metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String name = rs.getString("INDEX_NAME");
                    if (name != null && index.equalsIgnoreCase(name)) return true;
                }
            }
        }
        return false;
    }

    private static List<String> candidates(String identifier) {
        return List.of(identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
    }
}
