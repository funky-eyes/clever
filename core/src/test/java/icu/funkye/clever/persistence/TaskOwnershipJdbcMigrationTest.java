package icu.funkye.clever.persistence;

import icu.funkye.clever.tasks.TaskBinding;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.List;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class TaskOwnershipJdbcMigrationTest {
    @Test
    void legacyTasksBecomeUnclaimableWhileNewNullOwnershipRemainsRepresentable() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:task_ownership_migration;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        // Simulate a database that reached the current core schema before workload-aware task ownership existed.
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of()).migrate();
        insertGateway(ds, "gateway-1");
        insertLegacyProviderTask(ds, "provider-old");
        insertLegacyGatewayTask(ds, "gateway-old");

        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new TaskOwnershipJdbcModule())).migrate();

        assertThat(workloadOwner(ds, "clever_provider_task_binding", "provider-old"))
                .isEqualTo(TaskBinding.LEGACY_UNKNOWN_WORKLOAD);
        assertThat(workloadOwner(ds, "clever_task_binding", "gateway-old"))
                .isEqualTo(TaskBinding.LEGACY_UNKNOWN_WORKLOAD);
        assertThat(migrationCount(ds)).isEqualTo(1);

        // The column stays nullable: human-only tasks created after this migration must persist SQL NULL.
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_provider_task_binding
                (id,provider_type,provider_id,provider_task_id_enc,creator_subject,creator_workload_id,
                 source_method,required_permission,visibility,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, "provider-new-human");
            ps.setString(2, TaskBinding.PROVIDER_MCP_GATEWAY);
            ps.setString(3, "gateway-1");
            ps.setString(4, "encrypted");
            ps.setString(5, "user-1");
            ps.setNull(6, Types.VARCHAR);
            ps.setString(7, "tools/call");
            ps.setString(8, "tools.execute");
            ps.setString(9, "public");
            ps.setLong(10, 1L);
            ps.setLong(11, 1L);
            ps.executeUpdate();
        }
        assertThat(workloadOwner(ds, "clever_provider_task_binding", "provider-new-human"))
                .isNull();
    }

    private static void insertGateway(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_gateway
                (id,name,url,transport,auth_type,enabled,visibility,remove_headers_json,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, "Task migration gateway");
            ps.setString(3, "https://mcp.example.com/mcp");
            ps.setString(4, "streamable-http");
            ps.setString(5, "open");
            ps.setBoolean(6, true);
            ps.setString(7, "public");
            ps.setString(8, "[]");
            ps.setLong(9, 1L);
            ps.setLong(10, 1L);
            ps.setLong(11, 0L);
            ps.executeUpdate();
        }
    }

    private static void insertLegacyProviderTask(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_provider_task_binding
                (id,provider_type,provider_id,provider_task_id_enc,creator_subject,source_method,
                 required_permission,visibility,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, TaskBinding.PROVIDER_MCP_GATEWAY);
            ps.setString(3, "gateway-1");
            ps.setString(4, "encrypted");
            ps.setString(5, "user-1");
            ps.setString(6, "tools/call");
            ps.setString(7, "tools.execute");
            ps.setString(8, "public");
            ps.setLong(9, 1L);
            ps.setLong(10, 1L);
            ps.executeUpdate();
        }
    }

    private static void insertLegacyGatewayTask(DataSource ds, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_task_binding
                (id,provider_type,gateway_id,upstream_task_id_enc,creator_subject,source_method,
                 required_permission,visibility,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, TaskBinding.PROVIDER_MCP_GATEWAY);
            ps.setString(3, "gateway-1");
            ps.setString(4, "encrypted");
            ps.setString(5, "user-1");
            ps.setString(6, "tools/call");
            ps.setString(7, "tools.execute");
            ps.setString(8, "public");
            ps.setLong(9, 1L);
            ps.setLong(10, 1L);
            ps.executeUpdate();
        }
    }

    private static String workloadOwner(DataSource ds, String table, String id) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT creator_workload_id FROM " + table + " WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static int migrationCount(DataSource ds) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='task-ownership' AND version=1");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
