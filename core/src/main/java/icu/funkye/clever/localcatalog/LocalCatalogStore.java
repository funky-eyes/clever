package icu.funkye.clever.localcatalog;

import java.util.List;
import java.util.Optional;

/** Durable boundary for locally authored tools/resources/prompts, independent from federated Gateway snapshots. */
public interface LocalCatalogStore {
    List<LocalToolRecord> listTools(boolean includeInactive) throws Exception;
    Optional<LocalToolRecord> getTool(String id) throws Exception;
    Optional<LocalToolRecord> findToolByName(String name) throws Exception;
    LocalToolRecord createTool(LocalToolRecord tool) throws Exception;
    LocalToolRecord updateTool(LocalToolRecord tool, long expectedVersion) throws Exception;
    boolean deleteTool(String id) throws Exception;

    /** Delete only the exact local Tool version authorized by the caller. */
    default boolean deleteToolIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalToolRecord> current = getTool(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deleteTool(id);
    }

    List<LocalResourceRecord> listResources(boolean includeInactive) throws Exception;
    Optional<LocalResourceRecord> getResource(String id) throws Exception;
    Optional<LocalResourceRecord> findResourceByUri(String uri) throws Exception;
    LocalResourceRecord createResource(LocalResourceRecord resource) throws Exception;
    LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) throws Exception;
    boolean deleteResource(String id) throws Exception;

    /** Delete only the exact local Resource version authorized by the caller. */
    default boolean deleteResourceIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalResourceRecord> current = getResource(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deleteResource(id);
    }

    List<LocalPromptRecord> listPrompts(boolean includeInactive) throws Exception;
    Optional<LocalPromptRecord> getPrompt(String id) throws Exception;
    Optional<LocalPromptRecord> findPromptByName(String name) throws Exception;
    LocalPromptRecord createPrompt(LocalPromptRecord prompt) throws Exception;
    LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) throws Exception;
    boolean deletePrompt(String id) throws Exception;

    /** Delete only the exact local Prompt version authorized by the caller. */
    default boolean deletePromptIfVersion(String id, long expectedVersion) throws Exception {
        Optional<LocalPromptRecord> current = getPrompt(id);
        if (current.isEmpty() || current.get().version() != expectedVersion) return false;
        return deletePrompt(id);
    }
}
