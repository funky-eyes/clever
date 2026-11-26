package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Optional;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcLocalToolNotificationCapabilityTest {
    @Test
    void listChangedTransactionalNotificationsDoNotRequireEncryptionKey() {
        JdbcLocalCatalogStore store = new JdbcLocalCatalogStore(
                new DriverManagerDataSource("jdbc:h2:mem:unused"), SecretCipher.fromBase64(Optional.empty()));

        assertThat(store.supportsTransactionalToolNotifications()).isTrue();
        assertThat(store.supportsTransactionalBatchNotifications()).isTrue();
        assertThat(store.supportsTransactionalResourceNotifications()).isTrue();
        assertThat(store.supportsTransactionalPromptNotifications()).isTrue();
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
