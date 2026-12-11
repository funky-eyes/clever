package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.LoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcLoginProtectionStoreTest {
    @Test
    void lockoutDoesNotExtendAndExpiredLockStartsANewFailureSequence() throws Exception {
        Fixture fixture = fixture();
        LoginProtectionStore store = fixture.store;
        long now = 10_000L;
        assertThat(store.recordFailure(fixture.userId, now, 3, 1_000).failedCount())
                .isEqualTo(1);
        assertThat(store.recordFailure(fixture.userId, now + 1, 3, 1_000).failedCount())
                .isEqualTo(2);
        LoginProtectionStore.LoginFailure locked = store.recordFailure(fixture.userId, now + 2, 3, 1_000);
        assertThat(locked.failedCount()).isEqualTo(3);
        assertThat(locked.lockedUntilEpochMillis()).isEqualTo(now + 1_002);
        assertThat(store.isLocked(fixture.userId, now + 500)).isTrue();

        LoginProtectionStore.LoginFailure stillLocked = store.recordFailure(fixture.userId, now + 500, 3, 1_000);
        assertThat(stillLocked).isEqualTo(locked);
        assertThat(store.acceptSuccess(fixture.userId, now + 500)).isFalse();
        assertThat(store.acceptSuccessDecision(fixture.userId, now + 500))
                .isEqualTo(LoginProtectionStore.SuccessDecision.LOCKED);
        assertThat(store.acceptSuccessDecision("missing-user", now + 500))
                .isEqualTo(LoginProtectionStore.SuccessDecision.REJECTED);

        LoginProtectionStore.LoginFailure restarted = store.recordFailure(fixture.userId, now + 1_002, 3, 1_000);
        assertThat(restarted.failedCount()).isEqualTo(1);
        assertThat(restarted.lockedUntilEpochMillis()).isZero();
        assertThat(store.acceptSuccess(fixture.userId, now + 1_003)).isTrue();
        assertThat(store.acceptSuccessDecision(fixture.userId, now + 1_003))
                .isEqualTo(LoginProtectionStore.SuccessDecision.ACCEPTED);
        assertThat(store.isLocked(fixture.userId, now + 1_003)).isFalse();
        assertThat(failureRowCount(fixture.dataSource, fixture.userId)).isZero();
    }

    @Test
    void concurrentFailuresUseTheUserRowAsADurableCrossReplicaMutex() throws Exception {
        Fixture fixture = fixture();
        int attempts = 20;
        int threshold = 10;
        long now = 20_000L;
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.ArrayList<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    fixture.store.recordFailure(fixture.userId, now, threshold, 60_000);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get();
        }
        assertThat(fixture.store.isLocked(fixture.userId, now + 1)).isTrue();
        try (Connection connection = fixture.dataSource.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT failed_count,locked_until FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, fixture.userId);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(threshold);
                assertThat(rs.getLong(2)).isEqualTo(now + 60_000);
            }
        }
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:login_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String userId = UUID.randomUUID().toString();
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + userId + "','login-user',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        return new Fixture(dataSource, new JdbcLoginProtectionStore(dataSource), userId);
    }

    private static int failureRowCount(DataSource dataSource, String userId) throws Exception {
        try (Connection connection = dataSource.getConnection();
                var statement =
                        connection.prepareStatement("SELECT COUNT(*) FROM clever_login_failure WHERE user_id=?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private record Fixture(DataSource dataSource, JdbcLoginProtectionStore store, String userId) {}

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String user, String pass) throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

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
