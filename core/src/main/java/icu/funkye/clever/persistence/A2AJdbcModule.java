package icu.funkye.clever.persistence;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** JDBC extension module for A2A agent registration. */
public final class A2AJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "a2a";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(A2AAgentStore.class, new JdbcA2AAgentStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "A2A agents", A2AJdbcModule::createTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_a2a_agent (
                      id VARCHAR(36) PRIMARY KEY,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      endpoint_url VARCHAR(2048) NOT NULL,
                      agent_type VARCHAR(32) NOT NULL,
                      protocol_version VARCHAR(32) NOT NULL,
                      description TEXT,
                      passthrough_headers_json TEXT NOT NULL,
                      auth_type VARCHAR(64),
                      auth_config_enc TEXT,
                      tags_json TEXT NOT NULL,
                      timeout_ms BIGINT,
                      enabled BOOLEAN NOT NULL,
                      visibility VARCHAR(16) NOT NULL,
                      team_id VARCHAR(64),
                      owner_id VARCHAR(64),
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
        }
    }
}
