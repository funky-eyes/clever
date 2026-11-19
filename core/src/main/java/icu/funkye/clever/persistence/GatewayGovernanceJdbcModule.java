package icu.funkye.clever.persistence;

import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Durable policy configuration and circuit state shared by every Clever replica. */
public final class GatewayGovernanceJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "gateway-governance";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(GatewayGovernanceStore.class, new JdbcGatewayGovernanceStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(
                1, "gateway circuit breaker and header policy governance", GatewayGovernanceJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_gateway_circuit_breaker (
                      gateway_id VARCHAR(128) NOT NULL PRIMARY KEY,
                      enabled BOOLEAN NOT NULL,
                      failure_threshold INTEGER NOT NULL,
                      success_threshold INTEGER NOT NULL,
                      open_seconds INTEGER NOT NULL,
                      half_open_max_probes INTEGER NOT NULL,
                      version BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_gateway_circuit_state (
                      gateway_id VARCHAR(128) NOT NULL PRIMARY KEY,
                      state VARCHAR(16) NOT NULL,
                      consecutive_failures INTEGER NOT NULL,
                      half_open_successes INTEGER NOT NULL,
                      half_open_probes INTEGER NOT NULL,
                      open_until BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_gateway_header_policy (
                      gateway_id VARCHAR(128) NOT NULL PRIMARY KEY,
                      passthrough_headers TEXT NOT NULL,
                      remove_headers TEXT NOT NULL,
                      version BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
        }
    }
}
