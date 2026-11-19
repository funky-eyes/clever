package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadServerReferenceTest {
    @Test
    void onlyExplicitServerAllowlistsCreateDeletionReferences() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_server_delete_guard;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcServerStore servers = new JdbcServerStore(ds);
        servers.create(server("server-a", "Finance MCP"));
        JdbcWorkloadStore store = new JdbcWorkloadStore(ds);
        store.create(new WorkloadRecord(
                "workload-explicit",
                WorkloadKind.AGENT,
                "Scoped Agent",
                Set.of("servers.use"),
                Set.of("finance"),
                Set.of("server-a"),
                true,
                "admin",
                1L,
                1L,
                0L));
        store.create(new WorkloadRecord(
                "workload-global",
                WorkloadKind.APPLICATION,
                "Global App",
                Set.of("servers.use"),
                null,
                null,
                true,
                "admin",
                1L,
                1L,
                0L));

        assertThat(store.referencesServer("server-a")).isTrue();
        assertThat(store.referencesServer("server-b")).isFalse();
        assertThatThrownBy(() -> servers.delete("server-a"))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("referenced");

        store.delete("workload-explicit");
        assertThat(store.referencesServer("server-a")).isFalse();
        assertThat(servers.delete("server-a")).isTrue();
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
