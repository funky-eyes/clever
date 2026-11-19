package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcPasswordResetStoreTest {
    @Test
    void completionIsOneTimeAndAtomicallyRevokesSessionsAndClearsLockout() throws Exception {
        Fixture f = fixture("atomic");
        f.sessions.createForUserVersion(new SessionTokenRecord("jti-atomic", "u1", 1, 1000, 0), 0);
        f.failures.recordFailure("u1", 1_000, 1, 60_000);
        assertThat(f.reset
                        .issue(hash("user@example.com"), "u1", 0, hash("token-one"), 2_000, 60_000, 5, 60_000)
                        .tokenIssued())
                .isTrue();
        assertThat(f.reset.complete(hash("token-one"), "new-hash", 3_000, 3, true))
                .isEqualTo(PasswordResetStore.Completion.COMPLETED);
        assertThat(f.reset.complete(hash("token-one"), "other-hash", 4_000, 4, true))
                .isEqualTo(PasswordResetStore.Completion.USED);
        assertThat(f.sessions.find("jti-atomic"))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(3L);
        assertThat(f.failures.isLocked("u1", 3_000)).isFalse();
        try (Connection c = f.ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='u1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("new-hash");
            assertThat(rs.getLong(2)).isEqualTo(1L);
        }
    }

    @Test
    void staleUserVersionMakesOutstandingTokenUnusable() throws Exception {
        Fixture f = fixture("stale");
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("token-two"), 2_000, 60_000, 5, 60_000);
        try (Connection c = f.ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_user SET version=1 WHERE id='u1'");
        }
        assertThat(f.reset.inspect(hash("token-two"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.STALE);
        assertThat(f.reset.complete(hash("token-two"), "new-hash", 3_000, 3, true))
                .isEqualTo(PasswordResetStore.Completion.STALE);
        assertThat(f.reset.inspect(hash("token-two"), 3_001).state()).isEqualTo(PasswordResetStore.TokenState.USED);
    }

    @Test
    void issuingANewerTokenSupersedesOlderToken() throws Exception {
        Fixture f = fixture("supersede");
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("old-token"), 2_000, 60_000, 5, 60_000);
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("new-token"), 2_100, 60_000, 5, 60_000);
        assertThat(f.reset.inspect(hash("old-token"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.USED);
        assertThat(f.reset.inspect(hash("new-token"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.VALID);
    }

    @Test
    void rateLimitIsReplicaSafeUnderConcurrentRequests() throws Exception {
        Fixture f = fixture("rate");
        JdbcPasswordResetStore other = new JdbcPasswordResetStore(f.ds);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> {
                start.await();
                return f.reset.issue(hash("rate@example.com"), null, -1, null, 2_000, 60_000, 1, 60_000);
            });
            var b = executor.submit(() -> {
                start.await();
                return other.issue(hash("rate@example.com"), null, -1, null, 2_000, 60_000, 1, 60_000);
            });
            start.countDown();
            int allowed = (a.get().allowed() ? 1 : 0) + (b.get().allowed() ? 1 : 0);
            assertThat(allowed).isEqualTo(1);
        }
    }

    private static Fixture fixture(String name) throws Exception {
        DataSource ds =
                new D("jdbc:h2:mem:reset-" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('u1','user','user@example.com','User','old-hash',TRUE,FALSE,1,1,0)");
        }
        return new Fixture(
                ds, new JdbcPasswordResetStore(ds), new JdbcSessionTokenStore(ds), new JdbcLoginProtectionStore(ds));
    }

    private static String hash(String value) {
        return icu.funkye.clever.auth.PasswordResetService.fingerprint(value);
    }

    private record Fixture(
            DataSource ds,
            JdbcPasswordResetStore reset,
            JdbcSessionTokenStore sessions,
            JdbcLoginProtectionStore failures) {}

    private record D(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, u, p);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int s) {}

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> i) throws SQLException {
            throw new SQLException();
        }

        @Override
        public boolean isWrapperFor(Class<?> i) {
            return false;
        }
    }
}
