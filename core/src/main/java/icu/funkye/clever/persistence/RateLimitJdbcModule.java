package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcRateLimitStore;
import icu.funkye.clever.ratelimit.RateLimitStore;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Durable multi-replica MCP policy counters. */
public final class RateLimitJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    private static final String TABLE = "clever_rate_limit_window";
    private static final String EXPIRY_INDEX = "clever_rate_limit_expiry_idx";

    @Override public String id() { return "rate-limit"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(RateLimitStore.class, new JdbcRateLimitStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "distributed MCP fixed-window rate limits",
                RateLimitJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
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
        ensureExpiryIndex(connection);
    }

    private static void ensureExpiryIndex(Connection connection) throws java.sql.SQLException {
        if (indexExists(connection, TABLE, EXPIRY_INDEX)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + EXPIRY_INDEX + " ON " + TABLE + "(expires_at)");
        } catch (java.sql.SQLException e) {
            // Another replica may create the portable index between metadata lookup and DDL.
            if (!indexExists(connection, TABLE, EXPIRY_INDEX)) throw e;
        }
    }

    private static boolean indexExists(Connection connection, String table, String index)
            throws java.sql.SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        for (String tableName : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            try (ResultSet rows = metadata.getIndexInfo(
                    connection.getCatalog(), schema, tableName, false, false)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    if (name != null && name.equalsIgnoreCase(index)) return true;
                }
            }
        }
        return false;
    }
}
