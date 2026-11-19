package icu.funkye.clever.persistence;

import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcSessionTokenStoreTest {
    @Test
    void createFindRevokeAndUserVersionFenceAreExact() throws Exception {
        Fixture f = fixture();
        SessionTokenRecord record = new SessionTokenRecord("jti-one", f.userId, 1_000, 2_000, 0);
        assertThat(f.store.createForUserVersion(record, 0)).isTrue();
        assertThat(f.store.find("jti-one")).contains(record);
        assertThat(f.store.revoke("jti-one", "other-user", 1_500)).isFalse();
        assertThat(f.store.revoke("jti-one", f.userId, 1_500)).isTrue();
        assertThat(f.store.revoke("jti-one", f.userId, 1_501)).isFalse();
        assertThat(f.store.find("jti-one"))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(1_500L);

        try (Connection c = f.dataSource.getConnection();
                Statement s = c.createStatement()) {
            assertThat(s.executeUpdate("UPDATE clever_user SET version=1 WHERE id='" + f.userId + "' AND version=0"))
                    .isEqualTo(1);
        }
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("stale", f.userId, 1_600, 2_100, 0), 0))
                .isFalse();
        assertThat(f.store.find("stale")).isEmpty();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("fresh", f.userId, 1_600, 2_100, 0), 1))
                .isTrue();
    }

    @Test
    void revokeAllAndBoundedExpiryCleanupDoNotTouchOtherUsersOrLiveSessions() throws Exception {
        Fixture f = fixture();
        String otherUser = insertUser(f.dataSource, "other");
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("old-a", f.userId, 100, 200, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("old-b", f.userId, 100, 200, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("live-a", f.userId, 100, 5_000, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("live-b", otherUser, 100, 5_000, 0), 0))
                .isTrue();
        assertThat(f.store.deleteExpiredBefore(300, 1)).isEqualTo(1);
        assertThat(f.store.find("old-a").isPresent() ^ f.store.find("old-b").isPresent())
                .isTrue();
        assertThat(f.store.revokeAllForUser(f.userId, 400)).isEqualTo(2);
        assertThat(f.store.find("live-a"))
                .get()
                .extracting(SessionTokenRecord::revokedAt)
                .isEqualTo(400L);
        assertThat(f.store.find("live-b"))
                .get()
                .extracting(SessionTokenRecord::revoked)
                .isEqualTo(false);
        assertThat(f.store.deleteExpiredBefore(300, 10)).isEqualTo(1);
    }

    @Test
    void activeSessionListingIsUserScopedFilteredOrderedAndBounded() throws Exception {
        Fixture f = fixture();
        String otherUser = insertUser(f.dataSource, "other-list");
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("active-old", f.userId, 100, 1_000, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("active-new", f.userId, 200, 1_000, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("expired", f.userId, 250, 300, 0), 0))
                .isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("revoked", f.userId, 260, 1_000, 0), 0))
                .isTrue();
        assertThat(f.store.revoke("revoked", f.userId, 290)).isTrue();
        assertThat(f.store.createForUserVersion(new SessionTokenRecord("other", otherUser, 300, 1_000, 0), 0))
                .isTrue();

        assertThat(f.store.listActiveForUser(f.userId, 300, 10))
                .extracting(SessionTokenRecord::jti)
                .containsExactly("active-new", "active-old");
        assertThat(f.store.listActiveForUser(f.userId, 300, 1))
                .extracting(SessionTokenRecord::jti)
                .containsExactly("active-new");
    }

    private static Fixture fixture() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:session_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        String userId = insertUser(ds, "main");
        return new Fixture(ds, new JdbcSessionTokenStore(ds), userId);
    }

    private static String insertUser(DataSource ds, String prefix) throws Exception {
        String id = UUID.randomUUID().toString();
        try (Connection c = ds.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) "
                            + "VALUES ('" + id + "','" + prefix + "-" + id.substring(0, 8)
                            + "',NULL,NULL,NULL,TRUE,FALSE,1,1,0)");
        }
        return id;
    }

    private record Fixture(DataSource dataSource, JdbcSessionTokenStore store, String userId) {}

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
