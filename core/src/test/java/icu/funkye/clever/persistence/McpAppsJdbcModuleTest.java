package icu.funkye.clever.persistence;

import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class McpAppsJdbcModuleTest {

    @Test
    void legacyAppBridgeRowsAreInvalidatedWhenWorkloadBindingIsIntroduced() throws Exception {
        String url = "jdbc:h2:mem:mcp-apps-migration-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", "")) {
            try (var statement = connection.createStatement()) {
                statement.execute(
                        """
                        CREATE TABLE clever_appbridge_session (
                          id VARCHAR(64) PRIMARY KEY,
                          principal_subject VARCHAR(512) NOT NULL,
                          mcp_session_id VARCHAR(512) NOT NULL,
                          server_id VARCHAR(36) NOT NULL,
                          resource_uri VARCHAR(2048) NOT NULL,
                          created_at BIGINT NOT NULL,
                          expires_at BIGINT NOT NULL
                        )
                        """);
                statement.execute(
                        """
                        INSERT INTO clever_appbridge_session
                        (id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at)
                        VALUES ('legacy-1','user-1','host-1','server-1','ui://widgets/main',1000,2000)
                        """);
            }

            McpAppsJdbcModule module = new McpAppsJdbcModule();
            List<JdbcMigration> migrations = module.migrations(ignoredDialect());
            assertThat(module.id()).isEqualTo("mcp_apps");
            assertThat(migrations).hasSize(2);
            assertThat(migrations.get(0).version()).isEqualTo(1);
            assertThat(migrations.get(0).description()).contains("lifecycle");
            assertThat(migrations.get(1).version()).isEqualTo(2);
            assertThat(migrations.get(1).description()).contains("workload identity");

            migrations.get(0).step().apply(connection);
            assertThat(lifecycleState(connection, "legacy-1")).isEqualTo("created");

            migrations.get(1).step().apply(connection);
            assertThat(hasWorkloadColumn(connection)).isTrue();
            assertThat(rowCount(connection)).isZero();

            // Recovery can retry the step after interrupted migration bookkeeping. With no application traffic during
            // startup migration, repeating it remains safe and keeps all ambiguous pre-v2 sessions invalidated.
            migrations.get(1).step().apply(connection);
            assertThat(rowCount(connection)).isZero();
        }
    }

    private static String lifecycleState(java.sql.Connection connection, String id) throws Exception {
        try (var statement =
                connection.prepareStatement("SELECT lifecycle_state FROM clever_appbridge_session WHERE id=?")) {
            statement.setString(1, id);
            try (var rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static boolean hasWorkloadColumn(java.sql.Connection connection) {
        try (var statement =
                connection.prepareStatement("SELECT workload_id FROM clever_appbridge_session WHERE 1=0")) {
            statement.executeQuery().close();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static int rowCount(java.sql.Connection connection) throws Exception {
        try (var statement = connection.createStatement();
                var rs = statement.executeQuery("SELECT COUNT(*) FROM clever_appbridge_session")) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static DatabaseDialect ignoredDialect() {
        return new DatabaseDialect() {
            @Override
            public String id() {
                return "test";
            }

            @Override
            public String generatedBigintPrimaryKey() {
                return "BIGINT AUTO_INCREMENT PRIMARY KEY";
            }
        };
    }
}
