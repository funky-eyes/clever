package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Independent JDBC module for durable interactive-login brute-force protection. */
public final class AuthJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "auth"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(LoginProtectionStore.class, new JdbcLoginProtectionStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables));
    }

    private static void createTables(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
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
}
