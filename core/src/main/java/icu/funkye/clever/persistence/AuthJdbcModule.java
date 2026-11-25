package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.LocalCredentialStore;
import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;

import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Independent JDBC module for durable interactive-login protection and authoritative session state. */
public final class AuthJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override
    public String id() {
        return "auth";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));
        stores.add(SessionTokenStore.class, new JdbcSessionTokenStore(context.dataSource()));
        stores.add(LocalCredentialStore.class, new JdbcLocalCredentialStore(context.dataSource()));
        stores.add(PasswordResetStore.class, new JdbcPasswordResetStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(
                new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables),
                new JdbcMigration(
                        2, "Authoritative interactive session JTI catalog", AuthJdbcModule::createSessionTables),
                new JdbcMigration(
                        3,
                        "One-time password reset token and rate-limit authority",
                        AuthJdbcModule::createPasswordResetTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_login_failure (
                      user_id VARCHAR(36) PRIMARY KEY,
                      failed_count INTEGER NOT NULL,
                      locked_until BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
    }

    private static void createSessionTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_session_token (
                      jti VARCHAR(64) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      issued_at BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      revoked_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureIndex(connection, "idx_clever_session_token_user", "clever_session_token", "user_id");
        ensureIndex(connection, "idx_clever_session_token_expiry", "clever_session_token", "expires_at");
    }

    private static void createPasswordResetTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_password_reset_rate (
                      identifier_hash CHAR(64) PRIMARY KEY,
                      window_started_at BIGINT NOT NULL,
                      request_count INTEGER NOT NULL,
                      updated_at BIGINT NOT NULL
                    )
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS clever_password_reset_token (
                      token_hash CHAR(64) PRIMARY KEY,
                      user_id VARCHAR(36) NOT NULL,
                      user_version BIGINT NOT NULL,
                      expires_at BIGINT NOT NULL,
                      consumed_at BIGINT NOT NULL,
                      created_at BIGINT NOT NULL,
                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                    )
                    """);
        }
        ensureIndex(connection, "idx_clever_password_reset_user", "clever_password_reset_token", "user_id");
        ensureIndex(connection, "idx_clever_password_reset_expiry", "clever_password_reset_token", "expires_at");
    }

    private static void ensureIndex(Connection connection, String index, String table, String... columns)
            throws java.sql.SQLException {
        if (indexExists(connection, table, index)) return;
        String sql = "CREATE INDEX " + index + " ON " + table + "(" + String.join(",", columns) + ")";
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (java.sql.SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java:111", e);
            // Concurrent startup or MySQL crash-replay may observe an index created by an earlier attempt.
            if (!indexExists(connection, table, index)) throw e;
        }
    }

    private static boolean indexExists(Connection connection, String table, String index) throws java.sql.SQLException {
        java.sql.DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadata.supportsSchemasInTableDefinitions() ? connection.getSchema() : null;
        if (schema != null && schema.isBlank()) schema = null;
        for (String tableName :
                List.of(table, table.toUpperCase(java.util.Locale.ROOT), table.toLowerCase(java.util.Locale.ROOT))) {
            try (java.sql.ResultSet rs =
                    metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String found = rs.getString("INDEX_NAME");
                    if (found != null && index.equalsIgnoreCase(found)) return true;
                }
            }
        }
        return false;
    }
}
