package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.auth.WorkloadCredentialStore;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.servers.ServerStore;

import javax.sql.DataSource;
import java.util.Objects;

/** Verifies only the storage domain needed by the composite JDBC snapshot.
 * This does not establish that any request path, authentication mode, plugin, or other feature is snapshot-safe.
 */
public final class JdbcCompositeSnapshotStoreDomain {
    private JdbcCompositeSnapshotStoreDomain() {}

    public static final class Verified {
        private final DataSource primary;
        private final JdbcToolDiscoverySnapshotData.Capabilities capabilities;
        private final boolean workload;

        private Verified(
                DataSource primary, JdbcToolDiscoverySnapshotData.Capabilities capabilities, boolean workload) {
            this.primary = primary;
            this.capabilities = capabilities;
            this.workload = workload;
        }

        public DataSource primary() {
            return primary;
        }

        public JdbcToolDiscoverySnapshotData.Capabilities capabilities() {
            return capabilities;
        }

        public boolean workload() {
            return workload;
        }
    }

    /** Exact built-in final store types and the factory-owned DataSource identity are required. */
    public static Verified verify(StoreRegistry stores) {
        Objects.requireNonNull(stores);
        if (!(stores.require(RegistryStore.class) instanceof JdbcRegistryStore registry)) throw invalid();
        DataSource primary = registry.snapshotDataSource();
        if (!JdbcStorageBackend.isAuthoritativeTransactionDomain(primary)) throw invalid();
        if (!(stores.require(ServerStore.class) instanceof JdbcServerStore server)
                || !server.usesDataSource(primary)
                || !(stores.require(IdentityStore.class) instanceof JdbcIdentityStore identity)
                || !identity.usesDataSource(primary)
                || !(stores.require(SessionTokenStore.class) instanceof JdbcSessionTokenStore sessions)
                || !sessions.usesDataSource(primary)
                || !(stores.require(ApiTokenStore.class) instanceof JdbcApiTokenStore tokens)
                || !tokens.usesDataSource(primary)) throw invalid();

        var local = stores.find(LocalCatalogStore.class);
        if (local.isPresent()
                && (!(local.get() instanceof JdbcLocalCatalogStore store) || !store.usesDataSource(primary)))
            throw invalid();
        var agents = stores.find(A2AAgentStore.class);
        if (agents.isPresent()
                && (!(agents.get() instanceof JdbcA2AAgentStore store) || !store.usesDataSource(primary)))
            throw invalid();
        var grpc = stores.find(GrpcServiceStore.class);
        if (grpc.isPresent() && (!(grpc.get() instanceof JdbcGrpcServiceStore store) || !store.usesDataSource(primary)))
            throw invalid();
        var workloads = stores.find(WorkloadStore.class);
        var credentials = stores.find(WorkloadCredentialStore.class);
        if (workloads.isPresent() != credentials.isPresent()) throw invalid();
        if (workloads.isPresent()
                && (!(workloads.get() instanceof JdbcWorkloadStore store)
                        || !store.usesDataSource(primary)
                        || !(credentials.get() instanceof JdbcWorkloadCredentialStore credential)
                        || !credential.usesDataSource(primary))) throw invalid();
        return new Verified(
                primary,
                new JdbcToolDiscoverySnapshotData.Capabilities(local.isPresent(), agents.isPresent(), grpc.isPresent()),
                workloads.isPresent());
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException(
                "Composite snapshot stores must share a factory-owned JDBC transaction domain");
    }
}
