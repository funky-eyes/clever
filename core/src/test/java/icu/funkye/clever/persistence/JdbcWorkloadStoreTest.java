package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadStoreTest {
    @Test
    void workloadModulePersistsAuthorizationScopeAndUsesOptimisticLocking() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcServerStore servers = new JdbcServerStore(ds);
        servers.create(server("server-a", "Finance MCP A"));
        servers.create(server("server-b", "Finance MCP B"));
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);
        WorkloadRecord agent = new WorkloadRecord(
                "workload-1",
                WorkloadKind.AGENT,
                "Finance Agent",
                Set.of("tools.read", "tools.call"),
                Set.of("finance"),
                Set.of("server-a", "server-b"),
                true,
                "admin-1",
                10L,
                10L,
                0L);

        WorkloadRecord created = store.create(agent);

        assertThat(created.identity().id()).isEqualTo("workload-1");
        assertThat(created.identity().serverIds()).containsExactlyInAnyOrder("server-a", "server-b");
        assertThat(created.authorization().permissions()).containsExactlyInAnyOrder("tools.read", "tools.call");
        assertThat(created.authorization().teams()).containsExactly("finance");
        assertThat(store.get("workload-1")).contains(created);
        assertThat(store.list(false)).containsExactly(created);
        assertThat(store.referencesServer("server-a")).isTrue();
        assertThat(store.referencesServer("server-b")).isTrue();

        WorkloadRecord disabled = new WorkloadRecord(
                created.id(),
                created.kind(),
                created.name(),
                Set.of("tools.read"),
                Set.of("finance"),
                Set.of("server-b"),
                false,
                created.createdBy(),
                created.createdAt(),
                11L,
                created.version());
        WorkloadRecord updated = store.update(disabled, 0L);
        assertThat(updated.version()).isEqualTo(1L);
        assertThat(updated.enabled()).isFalse();
        assertThat(updated.serverIds()).containsExactly("server-b");
        assertThat(store.referencesServer("server-a")).isFalse();
        assertThat(store.referencesServer("server-b")).isTrue();
        assertThat(store.list(false)).isEmpty();
        assertThat(store.list(true)).containsExactly(updated);
        assertThatThrownBy(() -> store.update(disabled, 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='workload' AND version=4")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        assertThat(store.delete("workload-1")).isTrue();
        assertThat(store.get("workload-1")).isEmpty();
        assertThat(store.referencesServer("server-b")).isFalse();
    }

    @Test
    void validatesExplicitServerReferencesAgainstAuthoritativeCatalog() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_server_refs;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        new JdbcServerStore(ds).create(server("server-a", "Finance MCP"));
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);

        store.validateServerScope(Set.of("server-a"));
        store.validateServerScope(Set.of());
        store.validateServerScope(null);

        assertThatThrownBy(() -> store.validateServerScope(Set.of("server-a", "server-missing")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("server-missing");
    }

    @Test
    void unrestrictedTeamAndServerScopesRoundTripAsNull() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_global_scope;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);

        WorkloadRecord service = new WorkloadRecord(
                "workload-2",
                WorkloadKind.SERVICE_ACCOUNT,
                "Global Reader",
                Set.of("tools.read"),
                null,
                null,
                true,
                "admin-1",
                10L,
                10L,
                0L);

        assertThat(store.create(service).teams()).isNull();
        WorkloadRecord restored = store.get("workload-2").orElseThrow();
        assertThat(restored.teams()).isNull();
        assertThat(restored.serverIds()).isNull();
        assertThat(restored.identity().unrestrictedServers()).isTrue();
    }

    @Test
    void serverScopeMigrationFailsClosedForLegacyRows() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_server_migration;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.execute(
                    """
                    CREATE TABLE clever_workload (
                      id VARCHAR(36) PRIMARY KEY,
                      kind VARCHAR(32) NOT NULL,
                      name VARCHAR(512) NOT NULL,
                      name_hash CHAR(64) NOT NULL UNIQUE,
                      permissions_json TEXT NOT NULL,
                      teams_json TEXT,
                      enabled BOOLEAN NOT NULL,
                      created_by VARCHAR(64) NOT NULL,
                      created_at BIGINT NOT NULL,
                      updated_at BIGINT NOT NULL,
                      version BIGINT NOT NULL
                    )
                    """);
            s.execute(
                    "INSERT INTO clever_workload VALUES ('legacy-1','AGENT','Legacy Agent','hash','[]','[]',TRUE,'admin',1,1,0)");
            s.execute(
                    "CREATE TABLE clever_schema_migration (module_id VARCHAR(128) NOT NULL, version INTEGER NOT NULL, description VARCHAR(512) NOT NULL, applied_at BIGINT NOT NULL, PRIMARY KEY(module_id,version))");
            s.execute("INSERT INTO clever_schema_migration VALUES ('workload',1,'legacy',1)");
            s.execute("INSERT INTO clever_schema_migration VALUES ('workload',2,'legacy',1)");
        }

        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT servers_json FROM clever_workload WHERE id='legacy-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("[]");
        }
        assertThat(new JdbcWorkloadStore(ds).get("legacy-1").orElseThrow().serverIds())
                .isEmpty();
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
