package icu.funkye.clever.persistence;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolCircuitBreakerStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Rolling-window distributed Tool circuit breaker persistence. */
public final class ToolCircuitBreakerJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "tool-circuit-breaker";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(ToolCircuitBreakerStore.class, new JdbcToolCircuitBreakerStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "tool circuit breaker", ToolCircuitBreakerJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_tool_circuit_state (
                      scope_key VARCHAR(64) NOT NULL PRIMARY KEY,
                      state VARCHAR(16) NOT NULL,
                      consecutive_failures INTEGER NOT NULL,
                      open_until BIGINT NOT NULL,
                      probe_started_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_tool_circuit_event (
                      event_id VARCHAR(64) NOT NULL PRIMARY KEY,
                      scope_key VARCHAR(64) NOT NULL,
                      event_at BIGINT NOT NULL,
                      success BOOLEAN NOT NULL
                    )
                    """);
        }
        JdbcSchemaMigrator.ensureIndex(
                connection,
                "clever_tool_circuit_event_scope_idx",
                "clever_tool_circuit_event",
                false,
                "scope_key",
                "event_at");
    }
}
