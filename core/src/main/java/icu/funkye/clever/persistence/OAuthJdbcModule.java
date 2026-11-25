package icu.funkye.clever.persistence;

import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/** Independent JDBC module for user-scoped OAuth state, encrypted credentials, DCR and RFC 8693 exchange cache. */
public final class OAuthJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "oauth";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(GatewayOAuthStore.class, new JdbcGatewayOAuthStore(context.dataSource(), context.secretCipher()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "Gateway Authorization Code OAuth vault and state", OAuthJdbcModule::createTables),
                new JdbcMigration(
                        2,
                        "OAuth discovery/DCR registered clients and client-bound state",
                        OAuthJdbcModule::upgradeDcr),
                new JdbcMigration(
                        3, "RFC 9207 issuer-bound OAuth authorization state", OAuthJdbcModule::upgradeIssuerBoundState),
                new JdbcMigration(4, "RFC 9728 issuer-bound OAuth tokens", OAuthJdbcModule::upgradeIssuerBoundTokens),
                new JdbcMigration(
                        5,
                        "RFC 8693 distributed token-exchange cache and lease",
                        OAuthJdbcModule::upgradeTokenExchangeCache),
                new JdbcMigration(
                        6,
                        "enforce OAuth state binding invariants",
                        connection -> enforceStateBindingInvariants(connection, dialect)),
                new JdbcMigration(7, "bind OAuth tokens to upstream endpoints", OAuthJdbcModule::addEndpointBinding));
    }

    private static void addEndpointBinding(Connection connection) throws java.sql.SQLException {
        if (columnExists(connection, "clever_oauth_token", "endpoint_binding")) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE clever_oauth_token ADD COLUMN endpoint_binding VARCHAR(64)");
        }
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_token (
                      gateway_id VARCHAR(36) NOT NULL,
                      user_id VARCHAR(36) NOT NULL,
                      issuer TEXT,
                      access_token_enc TEXT NOT NULL,
                      refresh_token_enc TEXT,
                      token_type VARCHAR(64) NOT NULL,
                      expires_at BIGINT,
                      scopes_json TEXT NOT NULL,
                      refresh_lease_id VARCHAR(64),
                      refresh_lease_until BIGINT,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      PRIMARY KEY(gateway_id,user_id),
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_state (
                      state_hash CHAR(64) PRIMARY KEY,
                      gateway_id VARCHAR(36) NOT NULL,
                      gateway_version BIGINT NOT NULL,
                      user_id VARCHAR(36) NOT NULL,
                      client_id VARCHAR(4096) NOT NULL,
                      code_verifier_enc TEXT NOT NULL,
                      redirect_uri VARCHAR(2048) NOT NULL,
                      expected_issuer TEXT,
                      authorization_response_iss_required BOOLEAN NOT NULL,
                      expires_at BIGINT NOT NULL,
                      used BOOLEAN NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureStateExpiryIndex(connection);
    }

    private static void upgradeDcr(Connection connection) throws java.sql.SQLException {
        // 0.3.12 states are short-lived (default 300 s) and did not bind the OAuth client id. They cannot be
        // safely completed after DCR support is introduced, so invalidate them before adding the binding column.
        if (!columnExists(connection, "clever_oauth_state", "client_id")) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM clever_oauth_state");
                statement.execute("ALTER TABLE clever_oauth_state ADD COLUMN client_id VARCHAR(4096)");
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_registered_client (
                      gateway_id VARCHAR(36) NOT NULL,
                      issuer_hash CHAR(64) NOT NULL,
                      issuer TEXT NOT NULL,
                      client_id VARCHAR(4096) NOT NULL,
                      client_secret_enc TEXT,
                      redirect_uris_json TEXT NOT NULL,
                      grant_types_json TEXT NOT NULL,
                      response_types_json TEXT NOT NULL,
                      scopes_json TEXT NOT NULL,
                      token_endpoint_auth_method VARCHAR(64) NOT NULL,
                      registration_client_uri VARCHAR(2048),
                      registration_access_token_enc TEXT,
                      client_secret_expires_at BIGINT,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      PRIMARY KEY(gateway_id,issuer_hash),
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_registration_lease (
                      gateway_id VARCHAR(36) NOT NULL,
                      issuer_hash CHAR(64) NOT NULL,
                      lease_id VARCHAR(64) NOT NULL,
                      lease_until BIGINT NOT NULL,
                      PRIMARY KEY(gateway_id,issuer_hash),
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureStateExpiryIndex(connection);
    }

    private static void upgradeIssuerBoundState(Connection connection) throws java.sql.SQLException {
        boolean missingIssuer = !columnExists(connection, "clever_oauth_state", "expected_issuer");
        boolean missingRequired =
                !columnExists(connection, "clever_oauth_state", "authorization_response_iss_required");
        if (!missingIssuer && !missingRequired) return;
        // Existing states cannot be upgraded safely because their validated discovery issuer/capability was not
        // recorded.
        // They are short-lived and single-use, so invalidate them rather than weakening RFC 9207 validation.
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM clever_oauth_state");
            if (missingIssuer) statement.execute("ALTER TABLE clever_oauth_state ADD COLUMN expected_issuer TEXT");
            if (missingRequired) {
                statement.execute(
                        "ALTER TABLE clever_oauth_state ADD COLUMN authorization_response_iss_required BOOLEAN");
                statement.executeUpdate("UPDATE clever_oauth_state SET authorization_response_iss_required=FALSE "
                        + "WHERE authorization_response_iss_required IS NULL");
            }
        }
    }

    private static void upgradeIssuerBoundTokens(Connection connection) throws java.sql.SQLException {
        if (columnExists(connection, "clever_oauth_token", "issuer")) return;
        try (Statement statement = connection.createStatement()) {
            // Nullable by design: legacy manually configured authorization-code Gateways may not expose an issuer.
            // Once an issuer is resolved/configured, runtime refuses to reuse a null/different issuer token.
            statement.execute("ALTER TABLE clever_oauth_token ADD COLUMN issuer TEXT");
        }
    }

    private static void upgradeTokenExchangeCache(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_exchange_token (
                      gateway_id VARCHAR(36) NOT NULL,
                      user_id VARCHAR(36) NOT NULL,
                      audience_hash CHAR(64) NOT NULL,
                      exchange_key_hash CHAR(64) NOT NULL,
                      access_token_enc TEXT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      PRIMARY KEY(gateway_id,user_id,audience_hash,exchange_key_hash),
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_oauth_exchange_lease (
                      gateway_id VARCHAR(36) NOT NULL,
                      user_id VARCHAR(36) NOT NULL,
                      audience_hash CHAR(64) NOT NULL,
                      exchange_key_hash CHAR(64) NOT NULL,
                      lease_id VARCHAR(64) NOT NULL,
                      lease_until BIGINT NOT NULL,
                      PRIMARY KEY(gateway_id,user_id,audience_hash,exchange_key_hash),
                      FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureExchangeExpiryIndex(connection);
    }

    private static void enforceStateBindingInvariants(Connection connection, DatabaseDialect dialect)
            throws java.sql.SQLException {
        String table = "clever_oauth_state";
        String clientColumn = "client_id";
        String issuerRequiredColumn = "authorization_response_iss_required";
        if (!columnExists(connection, table, clientColumn) || !columnExists(connection, table, issuerRequiredColumn)) {
            throw new java.sql.SQLException("OAuth state binding columns are missing");
        }

        // A state without either binding predates the security invariant or is corrupt. It is short-lived and
        // single-use, so invalidate it instead of inventing a client or weakening RFC 9207 issuer validation.
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM clever_oauth_state WHERE client_id IS NULL "
                    + "OR authorization_response_iss_required IS NULL");
        }

        ensureNotNull(connection, dialect, table, clientColumn, "VARCHAR(4096)");
        ensureNotNull(connection, dialect, table, issuerRequiredColumn, "BOOLEAN");
    }

    private static void ensureNotNull(
            Connection connection, DatabaseDialect dialect, String table, String column, String mysqlDefinition)
            throws java.sql.SQLException {
        if (!columnNullable(connection, table, column)) return;
        String sql = "mysql".equalsIgnoreCase(dialect.id())
                ? "ALTER TABLE " + table + " MODIFY COLUMN " + column + " " + mysqlDefinition + " NOT NULL"
                : "ALTER TABLE " + table + " ALTER COLUMN " + column + " SET NOT NULL";
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (java.sql.SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/OAuthJdbcModule.java:238", e);
            if (columnNullable(connection, table, column)) throw e;
        }
    }

    private static void ensureExchangeExpiryIndex(Connection connection) throws java.sql.SQLException {
        if (!indexExists(connection, "clever_oauth_exchange_token", "clever_oauth_exchange_expiry_idx")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                        "CREATE INDEX clever_oauth_exchange_expiry_idx ON clever_oauth_exchange_token(expires_at)");
            } catch (java.sql.SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/OAuthJdbcModule.java:250", e);
                if (!indexExists(connection, "clever_oauth_exchange_token", "clever_oauth_exchange_expiry_idx"))
                    throw e;
            }
        }
    }

    private static void ensureStateExpiryIndex(Connection connection) throws java.sql.SQLException {
        // CREATE INDEX has no portable IF NOT EXISTS form across all supported dialects. Keep index
        // idempotency separate so a genuine CREATE TABLE failure can never be mistaken for an existing index.
        if (!indexExists(connection, "clever_oauth_state", "clever_oauth_state_expiry_idx")) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE INDEX clever_oauth_state_expiry_idx ON clever_oauth_state(expires_at)");
            } catch (java.sql.SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/OAuthJdbcModule.java:265", e);
                // Another replica may have created the index after our metadata check.
                if (!indexExists(connection, "clever_oauth_state", "clever_oauth_state_expiry_idx")) throw e;
            }
        }
    }

    private static boolean columnExists(Connection connection, String table, String column)
            throws java.sql.SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        for (String tableName : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            for (String columnName :
                    List.of(column, column.toUpperCase(Locale.ROOT), column.toLowerCase(Locale.ROOT))) {
                try (java.sql.ResultSet rs =
                        metadata.getColumns(connection.getCatalog(), schema, tableName, columnName)) {
                    if (rs.next()) return true;
                }
            }
        }
        return false;
    }

    private static boolean columnNullable(Connection connection, String table, String column)
            throws java.sql.SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            for (String columnName :
                    List.of(column, column.toUpperCase(Locale.ROOT), column.toLowerCase(Locale.ROOT))) {
                try (java.sql.ResultSet rs =
                        metadata.getColumns(connection.getCatalog(), schema, tableName, columnName)) {
                    if (rs.next()) {
                        return rs.getInt("NULLABLE") != java.sql.DatabaseMetaData.columnNoNulls;
                    }
                }
            }
        }
        throw new java.sql.SQLException("Column metadata is missing for " + table + "." + column);
    }

    private static boolean indexExists(Connection connection, String table, String index) throws java.sql.SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        for (String tableName : List.of(table, table.toUpperCase(Locale.ROOT), table.toLowerCase(Locale.ROOT))) {
            try (java.sql.ResultSet rs =
                    metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String name = rs.getString("INDEX_NAME");
                    if (name != null && name.equalsIgnoreCase(index)) return true;
                }
            }
        }
        return false;
    }
}
