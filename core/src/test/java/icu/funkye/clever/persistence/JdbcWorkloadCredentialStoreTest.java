package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadCredentialStoreTest {
    @Test
    void issuesHashedCredentialAuthenticatesAndRevokes() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_credential;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(ds);
        JdbcWorkloadCredentialStore credentials = new JdbcWorkloadCredentialStore(ds);
        workloads.create(new WorkloadRecord(
                "workload-1",
                WorkloadKind.AGENT,
                "Finance Agent",
                Set.of("tools.read"),
                Set.of("finance"),
                true,
                "admin-1",
                100L,
                100L,
                0L));
        WorkloadCredentialService service = new WorkloadCredentialService(workloads, credentials);

        WorkloadCredentialService.IssuedCredential issued =
                service.issue("workload-1", "primary", Duration.ofHours(1), 100L);

        assertThat(issued.token()).startsWith(WorkloadCredentialService.TOKEN_PREFIX);
        assertThat(issued.credential().workloadId()).isEqualTo("workload-1");
        assertThat(service.authenticate(issued.token(), 101L).id()).isEqualTo("workload-1");
        assertThat(service.list("workload-1")).containsExactly(issued.credential());

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT secret_hash FROM clever_workload_credential WHERE id='"
                        + issued.credential().id() + "'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).hasSize(64).doesNotContain(issued.token());
        }
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='workload' AND version=2")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }

        assertThat(service.revoke("workload-1", issued.credential().id(), 102L)).isTrue();
        assertThatThrownBy(() -> service.authenticate(issued.token(), 103L))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Invalid workload credential");
    }

    @Test
    void tamperingExpiryAndDisabledWorkloadFailClosed() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:workload_credential_fail_closed;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new WorkloadJdbcModule())).migrate();
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(ds);
        JdbcWorkloadCredentialStore credentials = new JdbcWorkloadCredentialStore(ds);
        WorkloadRecord workload = workloads.create(new WorkloadRecord(
                "workload-2",
                WorkloadKind.APPLICATION,
                "Report App",
                Set.of("tools.read"),
                null,
                true,
                "admin-1",
                100L,
                100L,
                0L));
        WorkloadCredentialService service = new WorkloadCredentialService(workloads, credentials);
        var issued = service.issue("workload-2", "primary", Duration.ofSeconds(10), 100L);

        String tampered = issued.token().substring(0, issued.token().length() - 1)
                + (issued.token().endsWith("A") ? "B" : "A");
        assertThatThrownBy(() -> service.authenticate(tampered, 101L)).isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> service.authenticate(issued.token(), 110L))
                .isInstanceOf(AuthenticationException.class);

        workloads.update(
                new WorkloadRecord(
                        workload.id(),
                        workload.kind(),
                        workload.name(),
                        workload.permissions(),
                        workload.teams(),
                        false,
                        workload.createdBy(),
                        workload.createdAt(),
                        105L,
                        workload.version()),
                0L);
        assertThatThrownBy(() -> service.authenticate(issued.token(), 105L))
                .isInstanceOf(AuthenticationException.class);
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
