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

    List<LocalResourceRecord> listResources(boolean includeInactive) throws Exception;
    Optional<LocalResourceRecord> getResource(String id) throws Exception;
    Optional<LocalResourceRecord> findResourceByUri(String uri) throws Exception;
    LocalResourceRecord createResource(LocalResourceRecord resource) throws Exception;
    LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) throws Exception;
    boolean deleteResource(String id) throws Exception;

    List<LocalPromptRecord> listPrompts(boolean includeInactive) throws Exception;
    Optional<LocalPromptRecord> getPrompt(String id) throws Exception;
    Optional<LocalPromptRecord> findPromptByName(String name) throws Exception;
    LocalPromptRecord createPrompt(LocalPromptRecord prompt) throws Exception;
    LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) throws Exception;
    boolean deletePrompt(String id) throws Exception;
}
