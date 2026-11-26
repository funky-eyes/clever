package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StoreRegistry;

import javax.sql.DataSource;
import java.util.Objects;

/** Confirms the exact governance store is in the factory-owned snapshot transaction domain. */
public final class JdbcGovernanceSnapshotStoreDomain {
    private JdbcGovernanceSnapshotStoreDomain() {}

    public static JdbcGovernanceSnapshotLoader.Capabilities verify(StoreRegistry stores, DataSource primary) {
        Objects.requireNonNull(stores, "stores");
        if (!JdbcStorageBackend.isAuthoritativeTransactionDomain(primary)) throw invalid();
        var store = stores.find(GatewayGovernanceStore.class);
        if (store.isEmpty()) return new JdbcGovernanceSnapshotLoader.Capabilities(false);
        if (!(store.orElseThrow() instanceof JdbcGatewayGovernanceStore jdbc) || !jdbc.usesDataSource(primary)) {
            throw invalid();
        }
        return new JdbcGovernanceSnapshotLoader.Capabilities(true);
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Governance store must share the factory-owned JDBC transaction domain");
    }
}
