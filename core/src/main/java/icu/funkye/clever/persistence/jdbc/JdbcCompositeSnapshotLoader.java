package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Objects;

/** Builds authentication and catalog state from one primary repeatable-read transaction.
 * This prototype is not used to serve requests.
 */
public final class JdbcCompositeSnapshotLoader {
    public record Snapshot(
            JdbcAuthenticationSnapshotLoader.Snapshot authentication, JdbcGatewayToolSnapshotLoader.Snapshot catalog) {
        public Snapshot {
            Objects.requireNonNull(authentication);
            Objects.requireNonNull(catalog);
        }
    }

    private final DataSource primary;
    private final JdbcAuthenticationSnapshotLoader authentication;
    private final JdbcGatewayToolSnapshotLoader catalog;
    private final boolean workloadEnabled;

    public JdbcCompositeSnapshotLoader(
            DataSource primary, SecretCipher cipher, JdbcToolDiscoverySnapshotData.Capabilities capabilities) {
        this(primary, cipher, capabilities, true);
    }

    public JdbcCompositeSnapshotLoader(
            DataSource primary,
            SecretCipher cipher,
            JdbcToolDiscoverySnapshotData.Capabilities capabilities,
            boolean workloadEnabled) {
        this.primary = Objects.requireNonNull(primary);
        this.authentication = new JdbcAuthenticationSnapshotLoader(primary);
        this.catalog = new JdbcGatewayToolSnapshotLoader(primary, cipher, capabilities);
        this.workloadEnabled = workloadEnabled;
    }

    public Snapshot load() throws Exception {
        try (Connection connection = primary.getConnection()) {
            connection.setReadOnly(true);
            // H2 repeatable read does not establish one snapshot across tables that are first
            // accessed at different times. Its serializable mode supplies that stronger view.
            int isolation = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    ? Connection.TRANSACTION_SERIALIZABLE
                    : Connection.TRANSACTION_REPEATABLE_READ;
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation) {
                throw new IllegalStateException("Consistent snapshot isolation required");
            }
            connection.setAutoCommit(false);
            try {
                var catalogSnapshot = catalog.load(connection);
                var authenticationSnapshot = authentication.load(connection);
                if (workloadEnabled) {
                    authenticationSnapshot =
                            authenticationSnapshot.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(
                                    connection, java.time.Instant.now().getEpochSecond()));
                }
                Snapshot result = new Snapshot(authenticationSnapshot, catalogSnapshot);
                connection.commit();
                return result;
            } catch (Exception | Error failure) {
                try {
                    connection.rollback();
                } catch (Exception rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }
}
