package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class AgentAuthJdbcModuleTest {
    @Test
    void additiveAgentSchemaMigratesIdempotentlyOnExistingCoreTables() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:agent-auth-migration;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcSchemaMigrator migrator = new JdbcSchemaMigrator(
                ds, StandardDatabaseDialect.MYSQL, List.of(new AgentAuthJdbcModule()));

        migrator.migrate();
        migrator.migrate();

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT purpose FROM clever_api_token WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT agent_id FROM clever_task_binding WHERE 1=0")) {
                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT version FROM clever_schema_migration WHERE module_id='agent-auth' ORDER BY version")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
                assertThat(rs.next()).isFalse();
            }
        }
    }

    @Test
    void legacyRowsReceiveUserPurposeAndUnboundTasksRemainAgentNeutral() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:agent-auth-backfill;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.POSTGRESQL, List.of()).migrate();
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO clever_gateway
                    (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version)
                    VALUES ('gateway-1','legacy-gateway','https://legacy.example/mcp','streamable_http','open',TRUE,
                            'public','[]',1,1,0)
                    """);
            statement.executeUpdate("""
                    INSERT INTO clever_api_token
                    (jti,subject,name,subject_name_hash,permissions_json,teams_json,is_admin,issued_at,expires_at)
                    VALUES ('legacy-token','user-1','legacy','hash','[]','[]',FALSE,1,9999999999)
                    """);
            statement.executeUpdate("""
                    INSERT INTO clever_task_binding
                    (id,gateway_id,upstream_task_id_enc,creator_subject,source_method,required_permission,
                     visibility,created_at,updated_at)
                    VALUES ('legacy-task','gateway-1','enc','user-1','tools/call','tools.execute','public',1,1)
                    """);
        }

        JdbcSchemaMigrator upgrade = new JdbcSchemaMigrator(
                ds, StandardDatabaseDialect.POSTGRESQL, List.of(new AgentAuthJdbcModule()));
        upgrade.migrate();

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT purpose FROM clever_api_token WHERE jti='legacy-token'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("USER");
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT agent_id FROM clever_task_binding WHERE id='legacy-task'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isNull();
            }
        }
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
