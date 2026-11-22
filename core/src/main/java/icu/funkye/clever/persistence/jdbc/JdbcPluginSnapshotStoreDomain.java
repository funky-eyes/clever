package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StoreRegistry;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingStore;

import javax.sql.DataSource;
import java.util.Objects;

/** Determines plugin-table capabilities only when every store uses the same authoritative pool. */
public final class JdbcPluginSnapshotStoreDomain {
    private JdbcPluginSnapshotStoreDomain() {}

    public static JdbcPluginPolicySnapshotLoader.Capabilities verify(StoreRegistry stores, DataSource primary) {
        Objects.requireNonNull(stores);
        if (!JdbcStorageBackend.isAuthoritativeTransactionDomain(primary)) throw invalid();
        var runtime = stores.find(PluginRuntimeStore.class);
        var tools = stores.find(ToolPluginBindingStore.class);
        var agents = stores.find(A2AAgentPluginBindingStore.class);
        if (runtime.isPresent()
                && (!(runtime.get() instanceof JdbcPluginRuntimeStore store) || !store.usesDataSource(primary)))
            throw invalid();
        if (tools.isPresent()
                && (!(tools.get() instanceof JdbcToolPluginBindingStore store) || !store.usesDataSource(primary)))
            throw invalid();
        if (agents.isPresent()
                && (!(agents.get() instanceof JdbcA2AAgentPluginBindingStore store) || !store.usesDataSource(primary)))
            throw invalid();
        return new JdbcPluginPolicySnapshotLoader.Capabilities(
                runtime.isPresent(), tools.isPresent(), agents.isPresent());
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Plugin stores must share the authoritative snapshot transaction domain");
    }
}
