package icu.funkye.clever.persistence;

import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.configuration.ImportStatusStore;
import icu.funkye.clever.mcp.DirectProxyMrtrStore;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcDirectProxyMrtrStore;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayToolSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcImportStatusStore;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.security.JdbcSecretReencryptionService;
import icu.funkye.clever.security.SecretMaintenance;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.snapshot.ShadowSnapshotSource;
import icu.funkye.clever.subscriptions.NotificationJournal;
import icu.funkye.clever.tasks.TaskStore;

/** Built-in JDBC stores. New durable domains should be separate {@link JdbcStoreModule}s. */
public final class CoreJdbcStoreModule implements JdbcStoreModule {
    @Override
    public String id() {
        return "core";
    }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        // The core module cannot know which optional modules will be registered later.
        // Shadow mode therefore loads only the capabilities guaranteed by core.
        var snapshotLoader = new JdbcGatewayToolSnapshotLoader(
                context.dataSource(),
                context.secretCipher(),
                new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false));
        stores.add(ShadowSnapshotSource.class, snapshotLoader::load);
        stores.add(RegistryStore.class, new JdbcRegistryStore(context.dataSource(), context.secretCipher()))
                .add(ServerStore.class, new JdbcServerStore(context.dataSource(), context.secretCipher()))
                .add(TaskStore.class, new JdbcTaskStore(context.dataSource(), context.secretCipher()))
                .add(
                        DirectProxyMrtrStore.class,
                        new JdbcDirectProxyMrtrStore(context.dataSource(), context.secretCipher()))
                .add(
                        NotificationJournal.class,
                        new JdbcNotificationJournal(context.dataSource(), context.secretCipher()))
                .add(ApiTokenStore.class, new JdbcApiTokenStore(context.dataSource()))
                .add(IdentityStore.class, new JdbcIdentityStore(context.dataSource()))
                .add(AuditTrailStore.class, new JdbcAuditTrailStore(context.dataSource()))
                .add(ImportStatusStore.class, new JdbcImportStatusStore(context.dataSource()));
        if (context.secretCipher().configured()) {
            stores.add(
                    SecretMaintenance.class,
                    new JdbcSecretReencryptionService(context.dataSource(), context.secretCipher()));
        }
    }
}
