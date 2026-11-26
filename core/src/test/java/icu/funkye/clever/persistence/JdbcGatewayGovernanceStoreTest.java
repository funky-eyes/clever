package icu.funkye.clever.persistence;

import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcGatewayGovernanceStoreTest {

    @Test
    void circuitBreakerTransitionsClosedOpenHalfOpenAndBackToClosed() throws Exception {
        DataSource ds = dataSource("gateway_governance_circuit");
        migrate(ds);
        GatewayGovernanceStore store = new JdbcGatewayGovernanceStore(ds);
        var saved = store.saveCircuitBreakerPolicy(
                new GatewayGovernanceStore.CircuitBreakerPolicy("gw-1", true, 2, 2, 10, 2, 0, 0), null);
        assertThat(saved.version()).isEqualTo(1);

        long now = 1_000_000L;
        assertThat(store.acquireCircuitPermit("gw-1", now).allowed()).isTrue();
        store.recordCircuitResult("gw-1", now + 1, false);
        assertThat(store.circuitSnapshot("gw-1").state()).isEqualTo(GatewayGovernanceStore.CircuitState.CLOSED);

        assertThat(store.acquireCircuitPermit("gw-1", now + 2).allowed()).isTrue();
        store.recordCircuitResult("gw-1", now + 3, false);
        var opened = store.circuitSnapshot("gw-1");
        assertThat(opened.state()).isEqualTo(GatewayGovernanceStore.CircuitState.OPEN);
        assertThat(store.acquireCircuitPermit("gw-1", now + 4).allowed()).isFalse();

        long afterCooldown = opened.openUntilEpochMillis() + 1;
        assertThat(store.acquireCircuitPermit("gw-1", afterCooldown))
                .extracting(GatewayGovernanceStore.CircuitPermit::state, GatewayGovernanceStore.CircuitPermit::allowed)
                .containsExactly(GatewayGovernanceStore.CircuitState.HALF_OPEN, true);
        store.recordCircuitResult("gw-1", afterCooldown + 1, true);
        assertThat(store.acquireCircuitPermit("gw-1", afterCooldown + 2).allowed())
                .isTrue();
        store.recordCircuitResult("gw-1", afterCooldown + 3, true);
        assertThat(store.circuitSnapshot("gw-1").state()).isEqualTo(GatewayGovernanceStore.CircuitState.CLOSED);
    }

    @Test
    void halfOpenProbeBudgetIsSharedByReplicas() throws Exception {
        DataSource ds = dataSource("gateway_governance_probes");
        migrate(ds);
        GatewayGovernanceStore first = new JdbcGatewayGovernanceStore(ds);
        GatewayGovernanceStore second = new JdbcGatewayGovernanceStore(ds);
        first.saveCircuitBreakerPolicy(
                new GatewayGovernanceStore.CircuitBreakerPolicy("gw-2", true, 1, 2, 1, 1, 0, 0), null);
        first.acquireCircuitPermit("gw-2", 10_000);
        first.recordCircuitResult("gw-2", 10_001, false);
        long afterCooldown = first.circuitSnapshot("gw-2").openUntilEpochMillis() + 1;

        assertThat(first.acquireCircuitPermit("gw-2", afterCooldown).allowed()).isTrue();
        assertThat(second.acquireCircuitPermit("gw-2", afterCooldown + 1).allowed())
                .isFalse();
    }

    @Test
    void policiesUseOptimisticVersioningAndNormalizeHeaders() throws Exception {
        DataSource ds = dataSource("gateway_governance_policy");
        migrate(ds);
        GatewayGovernanceStore store = new JdbcGatewayGovernanceStore(ds);

        var headers = store.saveHeaderPolicy(
                new GatewayGovernanceStore.HeaderPolicy(
                        "gw-3", Set.of("X-Tenant-ID", "X-Request-Class"), Set.of("X-Debug"), 0, 0),
                null);
        assertThat(headers.version()).isEqualTo(1);
        assertThat(headers.passthroughHeaders()).containsExactlyInAnyOrder("x-tenant-id", "x-request-class");
        assertThat(headers.removeHeaders()).containsExactly("x-debug");

        assertThatThrownBy(() -> store.saveHeaderPolicy(
                        new GatewayGovernanceStore.HeaderPolicy("gw-3", Set.of("x-new"), Set.of(), 0, 0), 99L))
                .isInstanceOf(ConcurrentModificationException.class);

        var updated = store.saveHeaderPolicy(
                new GatewayGovernanceStore.HeaderPolicy("gw-3", Set.of("x-new"), Set.of(), 0, 0), headers.version());
        assertThat(updated.version()).isEqualTo(2);
    }

    private static void migrate(DataSource dataSource) throws Exception {
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.MYSQL, List.of(new GatewayGovernanceJdbcModule()))
                .migrate();
    }

    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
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
