package icu.funkye.clever.localcatalog;

import java.util.List;
import java.util.Optional;

/** Durable boundary for locally authored tools/resources/prompts, independent from federated Gateway snapshots. */
public interface LocalCatalogStore {
    List<LocalToolRecord> listTools(boolean includeInactive) throws Exception;

    Optional<LocalToolRecord> getTool(String id) throws Exception;

    Optional<LocalToolRecord> findToolByName(String name) throws Exception;

    LocalToolRecord createTool(LocalToolRecord tool) throws Exception;

    /** Create one Tool and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalToolRecord createToolAndEnqueueNotification(LocalToolRecord tool) throws Exception {
        return createTool(tool);
    }

    LocalToolRecord updateTool(LocalToolRecord tool, long expectedVersion) throws Exception;

    /** Update one Tool and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalToolRecord updateToolAndEnqueueNotification(LocalToolRecord tool, long expectedVersion)
            throws Exception {
        return updateTool(tool, expectedVersion);
    }

    boolean deleteTool(String id) throws Exception;

    /** Delete only the exact local Tool version authorized by the caller. */
    default boolean deleteToolIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalToolRecord> current = getTool(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deleteTool(id);
    }

    /**
     * Delete the exact Tool version and durably enqueue its removal invalidation in the same transaction.
     * The full record is supplied because the row no longer exists after a successful delete.
     */
    default boolean deleteToolIfVersionAndEnqueueNotification(LocalToolRecord tool) throws Exception {
        return deleteToolIfVersion(tool.id(), tool.version());
    }

    /** Whether the specialized single-Tool methods above provide transactional notification durability. */
    default boolean supportsTransactionalToolNotifications() {
        return false;
    }

    List<LocalResourceRecord> listResources(boolean includeInactive) throws Exception;

    Optional<LocalResourceRecord> getResource(String id) throws Exception;

    Optional<LocalResourceRecord> findResourceByUri(String uri) throws Exception;

    LocalResourceRecord createResource(LocalResourceRecord resource) throws Exception;

    /** Create one Resource and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalResourceRecord createResourceAndEnqueueNotification(LocalResourceRecord resource) throws Exception {
        return createResource(resource);
    }

    LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) throws Exception;

    /** Update one Resource and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalResourceRecord updateResourceAndEnqueueNotification(LocalResourceRecord resource, long expectedVersion)
            throws Exception {
        return updateResource(resource, expectedVersion);
    }

    boolean deleteResource(String id) throws Exception;

    /** Delete only the exact local Resource version authorized by the caller. */
    default boolean deleteResourceIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalResourceRecord> current = getResource(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deleteResource(id);
    }

    default boolean deleteResourceIfVersionAndEnqueueNotification(LocalResourceRecord resource) throws Exception {
        return deleteResourceIfVersion(resource.id(), resource.version());
    }

    default boolean supportsTransactionalResourceNotifications() {
        return false;
    }

    List<LocalPromptRecord> listPrompts(boolean includeInactive) throws Exception;

    Optional<LocalPromptRecord> getPrompt(String id) throws Exception;

    Optional<LocalPromptRecord> findPromptByName(String name) throws Exception;

    LocalPromptRecord createPrompt(LocalPromptRecord prompt) throws Exception;

    /** Create one Prompt and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalPromptRecord createPromptAndEnqueueNotification(LocalPromptRecord prompt) throws Exception {
        return createPrompt(prompt);
    }

    LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) throws Exception;

    /** Update one Prompt and durably enqueue its catalog invalidation in the same transaction when supported. */
    default LocalPromptRecord updatePromptAndEnqueueNotification(LocalPromptRecord prompt, long expectedVersion)
            throws Exception {
        return updatePrompt(prompt, expectedVersion);
    }

    boolean deletePrompt(String id) throws Exception;

    /** Delete only the exact local Prompt version authorized by the caller. */
    default boolean deletePromptIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalPromptRecord> current = getPrompt(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deletePrompt(id);
    }

    default boolean deletePromptIfVersionAndEnqueueNotification(LocalPromptRecord prompt) throws Exception {
        return deletePromptIfVersion(prompt.id(), prompt.version());
    }

    default boolean supportsTransactionalPromptNotifications() {
        return false;
    }
}
