package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** JDBC module owning authoritative workload/agent identities and their credentials. */
public final class WorkloadJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "workload"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(WorkloadStore.class, new JdbcWorkloadStore(context.dataSource()));
        stores.add(WorkloadCredentialStore.class, new JdbcWorkloadCredentialStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "authoritative workload and agent catalog", WorkloadJdbcModule::createTable),
                new JdbcMigration(2, "hashed workload bearer credentials", WorkloadJdbcModule::createCredentialTable));
    }

    private static void createTable(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_workload (
                      id VARCHAR(36) PRIMARY KEY,
                      kind VARCHAR(32) NOT NULL,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      permissions_json TEXT NOT NULL,
                      teams_json TEXT,
                      enabled BOOLEAN NOT NULL,
                      created_by VARCHAR(64) NOT NULL,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
    }

    private static void createCredentialTable(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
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
}
