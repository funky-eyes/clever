package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class McpAppsJdbcModuleTest {

    @Test
    void legacyAppBridgeRowsMigrateFailClosedToCreatedAndMigrationIsIdempotent() throws Exception {
        String url = "jdbc:h2:mem:mcp-apps-migration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            try (var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE TABLE clever_appbridge_session (
                          id VARCHAR(128) PRIMARY KEY,
                          principal_subject VARCHAR(512) NOT NULL,
                          mcp_session_id VARCHAR(2048) NOT NULL,
                          server_id VARCHAR(128) NOT NULL,
                          resource_uri VARCHAR(2048) NOT NULL,
                          created_at BIGINT NOT NULL,
                          expires_at BIGINT NOT NULL
                        )
                        """);
                statement.execute("""
                        INSERT INTO clever_appbridge_session
                        (id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at)
                        VALUES ('legacy-1','user-1','host-1','server-1','ui://widgets/main',1000,2000)
                        """);
            }

            McpAppsJdbcModule module = new McpAppsJdbcModule();
            JdbcMigration migration = module.migrations(ignoredDialect()).getFirst();
            assertThat(module.id()).isEqualTo("mcp_apps");
            assertThat(migration.version()).isEqualTo(1);
            assertThat(migration.description()).contains("lifecycle");

            migration.step().apply(connection);
            assertThat(lifecycleState(connection, "legacy-1")).isEqualTo("created");

            // Migration steps are intentionally idempotent because schema recovery may retry after interruption.
            migration.step().apply(connection);
            assertThat(lifecycleState(connection, "legacy-1")).isEqualTo("created");
        }
    }

    private static String lifecycleState(java.sql.Connection connection, String id) throws Exception {
        try (var statement = connection.prepareStatement(
                "SELECT lifecycle_state FROM clever_appbridge_session WHERE id=?")) {
            statement.setString(1, id);
            try (var rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static DatabaseDialect ignoredDialect() {
        return new DatabaseDialect() {
            @Override public String id() { return "test"; }
            @Override public String generatedBigintPrimaryKey() { return "BIGINT AUTO_INCREMENT PRIMARY KEY"; }
        };
    }
}
