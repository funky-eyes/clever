package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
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
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcWorkloadStoreTest {
    @Test
    void workloadModulePersistsAuthorizationScopeAndUsesOptimisticLocking() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);
        WorkloadRecord agent = new WorkloadRecord(
                "workload-1", WorkloadKind.AGENT, "Finance Agent",
                Set.of("tools.read", "tools.call"), Set.of("finance"), true,
                "admin-1", 10L, 10L, 0L);

        WorkloadRecord created = store.create(agent);

        assertThat(created.identity().id()).isEqualTo("workload-1");
        assertThat(created.authorization().permissions()).containsExactlyInAnyOrder("tools.read", "tools.call");
        assertThat(created.authorization().teams()).containsExactly("finance");
        assertThat(store.get("workload-1")).contains(created);
        assertThat(store.list(false)).containsExactly(created);

        WorkloadRecord disabled = new WorkloadRecord(
                created.id(), created.kind(), created.name(), Set.of("tools.read"), Set.of("finance"), false,
                created.createdBy(), created.createdAt(), 11L, created.version());
        WorkloadRecord updated = store.update(disabled, 0L);
        assertThat(updated.version()).isEqualTo(1L);
        assertThat(updated.enabled()).isFalse();
        assertThat(store.list(false)).isEmpty();
        assertThat(store.list(true)).containsExactly(updated);
        assertThatThrownBy(() -> store.update(disabled, 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");

        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='workload' AND version=1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        assertThat(store.delete("workload-1")).isTrue();
        assertThat(store.get("workload-1")).isEmpty();
    }

    @Test
    void unrestrictedTeamScopeRoundTripsAsNull() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_global_scope;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);

        WorkloadRecord service = new WorkloadRecord(
                "workload-2", WorkloadKind.SERVICE_ACCOUNT, "Global Reader",
                Set.of("tools.read"), null, true, "admin-1", 10L, 10L, 0L);

        assertThat(store.create(service).teams()).isNull();
        assertThat(store.get("workload-2")).get().extracting(WorkloadRecord::teams).isNull();
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
