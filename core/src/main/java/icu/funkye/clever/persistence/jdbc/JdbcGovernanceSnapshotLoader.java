package icu.funkye.clever.persistence.jdbc;

import java.sql.Connection;
import java.util.Objects;

/** Read both policy presence flags from one statement in the caller's READ COMMITTED transaction. */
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
        JdbcSnapshotRead.requireTransaction(connection);
        if (!capabilities.store()) return new Snapshot(false, false, false);
        // A concurrent move between policy tables must not make both appear empty.
        try (var statement = connection.prepareStatement(
                        """
                        SELECT EXISTS (SELECT 1 FROM clever_gateway_header_policy),
                               EXISTS (SELECT 1 FROM clever_gateway_circuit_breaker)
                        """);
                var rows = statement.executeQuery()) {
            if (!rows.next()) throw new IllegalStateException("Missing governance policy presence");
            return new Snapshot(true, rows.getBoolean(1), rows.getBoolean(2));
        }
    }
}
