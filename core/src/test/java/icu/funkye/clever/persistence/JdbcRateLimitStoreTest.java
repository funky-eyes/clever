package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.persistence.jdbc.JdbcRateLimitStore;
import icu.funkye.clever.ratelimit.RateLimitResult;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcRateLimitStoreTest {

    @Test
    void fixedWindowAllowsExactlyLimitAndResetsByWindow() throws Exception {
        DataSource ds = dataSource("rate_limit_exact");
        migrate(ds);
        JdbcRateLimitStore store = new JdbcRateLimitStore(ds);
        String hash = StableKeyHash.sha256("user-1|workload-1");

        assertThat(store.acquire("policy-1", hash, 120, 180, 3))
                .isEqualTo(new RateLimitResult(true, 2, 180));
        assertThat(store.acquire("policy-1", hash, 120, 180, 3))
                .isEqualTo(new RateLimitResult(true, 1, 180));
        assertThat(store.acquire("policy-1", hash, 120, 180, 3))
                .isEqualTo(new RateLimitResult(true, 0, 180));
        assertThat(store.acquire("policy-1", hash, 120, 180, 3))
                .isEqualTo(new RateLimitResult(false, 0, 180));

        assertThat(store.acquire("policy-1", hash, 180, 240, 3))
                .isEqualTo(new RateLimitResult(true, 2, 240));
        assertThat(store.acquire("policy-1", StableKeyHash.sha256("other"), 120, 180, 3).allowed()).isTrue();

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT request_count FROM clever_rate_limit_window WHERE policy_id='policy-1' "
                             + "AND scope_hash='" + hash + "' AND window_start=120")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1)).isEqualTo(3L);
        }

        assertThat(store.deleteExpired(180)).isEqualTo(2);
        assertThat(store.deleteExpired(180)).isZero();
    }

    @Test
    void concurrentReplicasShareOneExactCounterIncludingFirstWriterRace() throws Exception {
        DataSource ds = dataSource("rate_limit_concurrent");
        migrate(ds);
        JdbcRateLimitStore store = new JdbcRateLimitStore(ds);
        String hash = StableKeyHash.sha256("same-scope");
        int callers = 32;
        int limit = 7;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(callers);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(executor.submit((Callable<Boolean>) () -> {
                    ready.countDown();
                    start.await();
                    return store.acquire("policy-race", hash, 600, 660, limit).allowed();
                }));
            }
            ready.await();
            start.countDown();
            long allowed = 0;
            for (Future<Boolean> future : futures) if (future.get()) allowed++;
            assertThat(allowed).isEqualTo(limit);
        } finally {
            executor.shutdownNow();
        }

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT request_count FROM clever_rate_limit_window WHERE policy_id='policy-race'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1)).isEqualTo(limit);
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void migrationIsIdempotentAndStoresNoRawScopeIdentity() throws Exception {
        DataSource ds = dataSource("rate_limit_migration");
        migrate(ds);
        migrate(ds);
        JdbcRateLimitStore store = new JdbcRateLimitStore(ds);
        String raw = "user-secret-id|finance-agent|server-finance";
        String hash = StableKeyHash.sha256(raw);
        store.acquire("mcp-policy", hash, 1_000, 1_060, 10);

        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT policy_id,scope_hash FROM clever_rate_limit_window")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("policy_id")).isEqualTo("mcp-policy");
            assertThat(rows.getString("scope_hash")).isEqualTo(hash).doesNotContain("finance", "user-secret", "server");
        }
        try (Connection connection = ds.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='rate-limit' AND version=1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }
    }

    private static void migrate(DataSource dataSource) throws Exception {
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.MYSQL, List.of(new RateLimitJdbcModule())).migrate();
    }

    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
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
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
