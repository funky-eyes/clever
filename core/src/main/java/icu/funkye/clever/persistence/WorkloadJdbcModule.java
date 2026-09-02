package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** JDBC module owning authoritative workload/agent identities and their authorization scopes. */
public final class WorkloadJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "workload"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(WorkloadStore.class, new JdbcWorkloadStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "authoritative workload and agent catalog", WorkloadJdbcModule::createTable));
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
}
