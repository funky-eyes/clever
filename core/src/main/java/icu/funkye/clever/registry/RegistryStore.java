package icu.funkye.clever.registry;

import java.util.List;
import java.util.Optional;

public interface RegistryStore {
    List<GatewayRecord> listGateways() throws Exception;

    Optional<GatewayRecord> getGateway(String id) throws Exception;

    /**
     * Read-only authorization projection used by Tool Preview.
     * JDBC stores override this method to avoid querying/decrypting secrets.
     * Other stores retain compatibility via the full Gateway row fallback.
     */
    default Optional<GatewayPreviewMetadata> getGatewayPreviewMetadata(String id) throws Exception {
        return getGateway(id).map(GatewayPreviewMetadata::from);
    }

    GatewayRecord createGateway(GatewayRecord gateway) throws Exception;

    GatewayRecord updateGateway(GatewayRecord gateway) throws Exception;

    /**
     * Update a Gateway and durably enqueue any protocol-visible catalog invalidations in the same transaction.
     * Stores without transactional notification support may delegate to {@link #updateGateway(GatewayRecord)}.
     */
    default GatewayRecord updateGatewayAndEnqueueNotifications(GatewayRecord gateway) throws Exception {
        return updateGateway(gateway);
    }

    boolean deleteGateway(String id) throws Exception;

    /**
     * Delete a Gateway only if it is still the version owned by the caller's mutation.
     * Persistent stores should override this with one atomic conditional DELETE.
     */
    default boolean deleteGatewayIfVersion(String id, long expectedVersion) throws Exception {
        Optional<GatewayRecord> current = getGateway(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deleteGateway(id);
    }

    /**
     * Delete the exact Gateway version and enqueue catalog-removal invalidations atomically.
     * This is deliberately separate from {@link #deleteGatewayIfVersion(String, long)} because the latter is also
     * used for internal rollback of failed creates, where no externally visible removal notification should exist.
     */
    default boolean deleteGatewayIfVersionAndEnqueueNotifications(GatewayRecord gateway) throws Exception {
        return deleteGatewayIfVersion(gateway.id(), gateway.version());
    }

    /** Whether the specialized mutation methods above durably enqueue notifications before commit. */
    default boolean supportsTransactionalNotificationOutbox() {
        return false;
    }

    void replaceSnapshot(
            String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts)
            throws Exception;

    /**
     * Replace one Gateway's catalog only while the Gateway configuration is still the version used to fetch it.
     * Persistent stores should override this with an atomic check + snapshot write in one transaction.
     */
    default void replaceSnapshotIfGatewayVersion(
            String gatewayId,
            long expectedGatewayVersion,
            List<ToolRecord> tools,
            List<ResourceRecord> resources,
            List<PromptRecord> prompts)
            throws Exception {
        GatewayRecord current = getGateway(gatewayId)
                .orElseThrow(
                        () -> new OptimisticLockException("Gateway disappeared during catalog refresh: " + gatewayId));
        if (current.version() != expectedGatewayVersion) {
            throw new OptimisticLockException("Gateway changed during catalog refresh: " + gatewayId);
        }
        replaceSnapshot(gatewayId, tools, resources, prompts);
    }

    /**
     * Replace a federated snapshot and, when supported by the store, durably enqueue its list-changed
     * invalidations in the same transaction. Returning {@code true} means notification delivery no longer needs
     * a post-commit best-effort publish path.
     */
    default boolean replaceSnapshotIfGatewayVersionAndEnqueueNotifications(
            GatewayRecord gateway,
            long expectedGatewayVersion,
            List<ToolRecord> tools,
            List<ResourceRecord> resources,
            List<PromptRecord> prompts,
            boolean toolsChanged,
            boolean resourcesChanged,
            boolean promptsChanged)
            throws Exception {
        replaceSnapshotIfGatewayVersion(gateway.id(), expectedGatewayVersion, tools, resources, prompts);
        return false;
    }

    List<ToolRecord> listTools() throws Exception;

    List<ToolRecord> listTools(boolean includeInactive) throws Exception;

    Optional<ToolRecord> getTool(String id) throws Exception;

    List<ResourceRecord> listResources() throws Exception;

    Optional<ResourceRecord> getResource(String id) throws Exception;

    List<ResourceRecord> listResources(boolean includeInactive) throws Exception;

    List<PromptRecord> listPrompts() throws Exception;

    Optional<PromptRecord> getPrompt(String id) throws Exception;

    List<PromptRecord> listPrompts(boolean includeInactive) throws Exception;

    List<ToolRecord> findToolsByName(String name) throws Exception;

    List<ResourceRecord> findResourcesByUri(String uri) throws Exception;

    default List<ResourceRecord> findResourcesByUri(String uri, boolean includeInactive) throws Exception {
        if (!includeInactive) return findResourcesByUri(uri);
        return listResources(true).stream()
                .filter(value -> value.uri().equals(uri))
                .toList();
    }

    List<PromptRecord> findPromptsByName(String name) throws Exception;
}
