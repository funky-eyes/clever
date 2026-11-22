package icu.funkye.clever.persistence.jdbc;

import java.sql.Connection;
import java.util.Objects;

/** Conservative global policy presence, loaded in the caller's consistent transaction. */
public final class JdbcGovernanceSnapshotLoader {
    private JdbcGovernanceSnapshotLoader() {}

    public record Capabilities(boolean store) {}

    /** An unavailable snapshot is never evidence that no policies exist. */
    public record Snapshot(boolean available, boolean headerPoliciesPresent, boolean circuitPoliciesPresent) {
        public boolean globallyEmpty() {
            return available && !headerPoliciesPresent && !circuitPoliciesPresent;
        }
    }

    public static Snapshot load(Connection connection, Capabilities capabilities) throws Exception {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(capabilities, "capabilities");
        if (connection.getAutoCommit()) throw new IllegalArgumentException("A caller-owned transaction is required");
        int isolation = connection.getTransactionIsolation();
        boolean h2 = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName());
        if (isolation != Connection.TRANSACTION_SERIALIZABLE
                && (h2 || isolation != Connection.TRANSACTION_REPEATABLE_READ)) {
            throw new IllegalArgumentException("A consistent snapshot transaction is required");
        }
        if (!capabilities.store()) return new Snapshot(false, false, false);
        return new Snapshot(
                true,
                any(connection, "SELECT 1 FROM clever_gateway_header_policy LIMIT 1"),
                any(connection, "SELECT 1 FROM clever_gateway_circuit_breaker LIMIT 1"));
    }

    private static boolean any(Connection connection, String sql) throws Exception {
        try (var statement = connection.prepareStatement(sql);
                var rows = statement.executeQuery()) {
            return rows.next();
        }
    }
}
