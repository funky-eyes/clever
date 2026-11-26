package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Retains historical schema migrations; active rate limits are replica-local. */
public final class RateLimitJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    private static final String WINDOW_TABLE = "clever_rate_limit_window";
    private static final String WINDOW_EXPIRY_INDEX = "clever_rate_limit_expiry_idx";
    private static final String STATE_TABLE = "clever_rate_limit_state";
    private static final String STATE_EXPIRY_INDEX = "clever_rate_limit_state_expiry_idx";
    private static final String EVENT_TABLE = "clever_rate_limit_event";
    private static final String EVENT_SCOPE_INDEX = "clever_rate_limit_event_scope_idx";
    private static final String EVENT_EXPIRY_INDEX = "clever_rate_limit_event_expiry_idx";

    @Override
    public String id() {
        return "rate-limit";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        // Migration history must remain discoverable, but no JDBC rate limiter is registered.
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(
                        1, "distributed MCP fixed-window rate limits", RateLimitJdbcModule::createWindowSchema),
                new JdbcMigration(
                        2,
                        "distributed sliding-window and token-bucket rate limits",
                        RateLimitJdbcModule::createAlgorithmSchema));
    }

    private static void createWindowSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_rate_limit_window (
                      policy_id VARCHAR(128) NOT NULL,
                      scope_hash CHAR(64) NOT NULL,
                      window_start BIGINT NOT NULL,
                      request_count BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      PRIMARY KEY(policy_id,scope_hash,window_start)
                    )
                    """);
        }
        ensureIndex(
                connection,
                WINDOW_TABLE,
                WINDOW_EXPIRY_INDEX,
                "CREATE INDEX " + WINDOW_EXPIRY_INDEX + " ON " + WINDOW_TABLE + "(expires_at)");
    }

    private static void createAlgorithmSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            // This row is the portable SELECT ... FOR UPDATE serialization point for a policy/scope.
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_rate_limit_state (
                      policy_id VARCHAR(128) NOT NULL,
                      scope_hash CHAR(64) NOT NULL,
                      algorithm VARCHAR(32) NOT NULL,
                      balance_micros BIGINT NOT NULL,
                      last_refill_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      PRIMARY KEY(policy_id,scope_hash)
                    )
                    """);
            // Sliding-window events are retained only for one active window plus cleanup slack.
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_rate_limit_event (
                      policy_id VARCHAR(128) NOT NULL,
                      scope_hash CHAR(64) NOT NULL,
                      event_id CHAR(36) NOT NULL,
                      occurred_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      PRIMARY KEY(policy_id,scope_hash,event_id)
                    )
                    """);
        }
        ensureIndex(
                connection,
                STATE_TABLE,
                STATE_EXPIRY_INDEX,
                "CREATE INDEX " + STATE_EXPIRY_INDEX + " ON " + STATE_TABLE + "(expires_at)");
        ensureIndex(
                connection,
                EVENT_TABLE,
                EVENT_SCOPE_INDEX,
                "CREATE INDEX " + EVENT_SCOPE_INDEX + " ON " + EVENT_TABLE + "(policy_id,scope_hash,occurred_at)");
        ensureIndex(
                connection,
                EVENT_TABLE,
                EVENT_EXPIRY_INDEX,
                "CREATE INDEX " + EVENT_EXPIRY_INDEX + " ON " + EVENT_TABLE + "(expires_at)");
    }

    private static void ensureIndex(Connection connection, String table, String index, String ddl)
            throws java.sql.SQLException {
        if (indexExists(connection, table, index)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute(ddl);
        } catch (java.sql.SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/RateLimitJdbcModule.java:112", e);
            // Another replica may create the portable index between metadata lookup and DDL.
            if (!indexExists(connection, table, index)) throw e;
        }
    }

    private static boolean indexExists(Connection connection, String table, String index) throws java.sql.SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        for (String tableName : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            try (ResultSet rows = metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    if (name != null && name.equalsIgnoreCase(index)) return true;
                }
            }
        }
        return false;
    }
}
