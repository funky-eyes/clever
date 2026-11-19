package icu.funkye.clever.persistence;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolCircuitBreakerStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.*;
import java.util.List;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcToolCircuitBreakerStoreTest {
    @Test
    void consecutiveFailuresOpenAndSuccessfulHalfOpenProbeCloses() throws Exception {
        DataSource ds = ds("cb_consecutive");
        migrate(ds);
        ToolCircuitBreakerStore store = new JdbcToolCircuitBreakerStore(ds);
        var policy = new ToolCircuitBreakerStore.Policy(1.0, 60, 100, 2, 1);
        long now = 10000;
        assertThat(store.acquire("scope", policy, now).allowed()).isTrue();
        store.record("scope", policy, now, false);
        store.record("scope", policy, now + 1, false);
        var blocked = store.acquire("scope", policy, now + 2);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
        long probeAt = blocked.retryAtEpochMillis() + 1;
        assertThat(store.acquire("scope", policy, probeAt).state()).isEqualTo(ToolCircuitBreakerStore.State.HALF_OPEN);
        assertThat(store.acquire("scope", policy, probeAt + 1).allowed()).isFalse();
        store.record("scope", policy, probeAt + 2, true);
        assertThat(store.acquire("scope", policy, probeAt + 3).allowed()).isTrue();
    }

    @Test
    void rollingErrorRateOpensAfterMinimumCalls() throws Exception {
        DataSource ds = ds("cb_rate");
        migrate(ds);
        ToolCircuitBreakerStore store = new JdbcToolCircuitBreakerStore(ds);
        var policy = new ToolCircuitBreakerStore.Policy(0.5, 60, 4, 99, 10);
        long now = 20000;
        store.record("scope", policy, now, true);
        store.record("scope", policy, now + 1, false);
        store.record("scope", policy, now + 2, true);
        store.record("scope", policy, now + 3, false);
        var snap = store.snapshot("scope", policy, now + 4);
        assertThat(snap.callsInWindow()).isEqualTo(4);
        assertThat(snap.failuresInWindow()).isEqualTo(2);
        assertThat(snap.state()).isEqualTo(ToolCircuitBreakerStore.State.OPEN);
    }

    private static void migrate(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new ToolCircuitBreakerJdbcModule()))
                .migrate();
    }

    private static DataSource ds(String n) {
        return new D("jdbc:h2:mem:" + n + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    }

    private record D(String url) implements DataSource {
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }

        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        public void setLogWriter(PrintWriter o) {
            DriverManager.setLogWriter(o);
        }

        public void setLoginTimeout(int s) {
            DriverManager.setLoginTimeout(s);
        }

        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        public <T> T unwrap(Class<T> c) throws SQLException {
            throw new SQLException("not wrapper");
        }

        public boolean isWrapperFor(Class<?> c) {
            return false;
        }
    }
}
