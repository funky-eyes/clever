package icu.funkye.clever.servers;

import icu.funkye.clever.auth.ManagementSessionFence;

import java.util.List;
import java.util.Optional;

public interface ServerStore {
    List<ServerRecord> list() throws Exception;

    Optional<ServerRecord> get(String id) throws Exception;

    ServerRecord create(ServerRecord server) throws Exception;

    ServerRecord update(ServerRecord server) throws Exception;

    /**
     * Persist a Server only if the child entities still match the authorization snapshots captured by
     * ServerRegistryService. Stores without a transactional persistence fence may retain the legacy behavior.
     */
    default ServerRecord create(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        return create(server);
    }

    /**
     * Update a Server only if the child entities still match the authorization snapshots captured by
     * ServerRegistryService. Stores without a transactional persistence fence may retain the legacy behavior.
     */
    default ServerRecord update(ServerRecord server, List<ServerAssociationSnapshot> associationSnapshots)
            throws Exception {
        return update(server);
    }

    /**
     * Whether Server updates enqueue protocol-visible invalidations transactionally before commit.
     * Management uses this only to suppress the legacy post-commit best-effort publisher.
     */
    default boolean supportsTransactionalNotificationOutbox() {
        return false;
    }

    /** The default fails closed: this operation requires atomic identity and association fences. */
    default long changeAssociation(
            ServerRecord expected, ServerAssociationSnapshot target, boolean add, ManagementSessionFence session)
            throws Exception {
        throw new UnsupportedOperationException("Transactional association changes unavailable");
    }

    boolean delete(String id) throws Exception;

    /** Delete only the exact Server version authorized by the caller. */
    default boolean deleteIfVersion(String id, long expectedVersion) throws Exception {
        Optional<ServerRecord> current = get(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return delete(id);
    }
}
