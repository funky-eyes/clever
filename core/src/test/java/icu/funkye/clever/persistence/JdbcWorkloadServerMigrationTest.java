package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadServerMigrationTest {
    @Test
    void migrationBackfillsExplicitServerReferencesFromLegacyJson() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_server_backfill;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        prepareVersionThreeState(ds);
        new JdbcServerStore(ds).create(server("server-a", "Finance MCP"));
        insertLegacyWorkload(ds, "legacy-agent", "[\"server-a\"]");

        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();

        JdbcWorkloadStore workloads = new JdbcWorkloadStore(ds);
        assertThat(workloads.referencesServer("server-a")).isTrue();
        assertThat(referenceCount(ds, "legacy-agent", "server-a")).isEqualTo(1);
        assertThat(migrationCount(ds, 4)).isEqualTo(1);
    }

    @Test
    void migrationFailsClosedOnMissingServerAndCanBeRetried() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_server_backfill_missing;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        prepareVersionThreeState(ds);
        insertLegacyWorkload(ds, "legacy-agent", "[\"server-missing\"]");

        assertThatThrownBy(() -> new JdbcSchemaMigrator(
                                ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule()))
                        .migrate())
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("references missing Virtual Server server-missing");
        assertThat(migrationCount(ds, 4)).isZero();

        new JdbcServerStore(ds).create(server("server-missing", "Recovered MCP"));
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();

        assertThat(new JdbcWorkloadStore(ds).referencesServer("server-missing")).isTrue();
        assertThat(migrationCount(ds, 4)).isEqualTo(1);
    }

    private static void prepareVersionThreeState(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_schema_migration WHERE module_id='workload' AND version=4");
            s.execute("DROP TABLE clever_workload_server");
        }
    }

    private static void insertLegacyWorkload(DataSource ds, String id, String serversJson) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        """
                INSERT INTO clever_workload
                (id,kind,name,name_hash,permissions_json,teams_json,servers_json,enabled,created_by,created_at,updated_at,version)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, "AGENT");
            ps.setString(3, id);
            ps.setString(4, id + "-hash");
            ps.setString(5, "[]");
            ps.setString(6, "[]");
            ps.setString(7, serversJson);
            ps.setBoolean(8, true);
            ps.setString(9, "admin");
            ps.setLong(10, 1L);
            ps.setLong(11, 1L);
            ps.setLong(12, 0L);
            ps.executeUpdate();
        }
    }

    private static int referenceCount(DataSource ds, String workloadId, String serverId) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM clever_workload_server WHERE workload_id=? AND server_id=?")) {
            ps.setString(1, workloadId);
            ps.setString(2, serverId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static int migrationCount(DataSource ds, int version) throws Exception {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='workload' AND version=?")) {
            ps.setInt(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static ServerRecord server(String id, String name) {
        return new ServerRecord(
                id,
                name,
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);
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
