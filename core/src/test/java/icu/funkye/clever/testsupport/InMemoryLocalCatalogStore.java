package icu.funkye.clever.testsupport;

import icu.funkye.clever.localcatalog.LocalCatalogBatchStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Minimal deterministic LocalCatalogStore used by configuration and server unit tests. */
public final class InMemoryLocalCatalogStore implements LocalCatalogStore, LocalCatalogBatchStore {
    private final Map<String, LocalToolRecord> tools = new LinkedHashMap<>();
    private final Map<String, LocalResourceRecord> resources = new LinkedHashMap<>();
    private final Map<String, LocalPromptRecord> prompts = new LinkedHashMap<>();

    @Override
    public List<LocalToolRecord> listTools(boolean includeInactive) {
        return tools.values().stream()
                .filter(v -> includeInactive || v.enabled())
                .toList();
    }

    @Override
    public Optional<LocalToolRecord> getTool(String id) {
        return Optional.ofNullable(tools.get(id));
    }

    @Override
    public Optional<LocalToolRecord> findToolByName(String name) {
        return tools.values().stream().filter(v -> v.name().equals(name)).findFirst();
    }

    @Override
    public LocalToolRecord createTool(LocalToolRecord tool) {
        if (tools.putIfAbsent(tool.id(), tool) != null
                || findToolByName(tool.name())
                        .filter(v -> !v.id().equals(tool.id()))
                        .isPresent()) {
            tools.remove(tool.id(), tool);
            throw new IllegalArgumentException("tool conflict: " + tool.name());
        }
        return tool;
    }

    @Override
    public LocalToolRecord updateTool(LocalToolRecord tool, long expectedVersion) {
        LocalToolRecord current = tools.get(tool.id());
        if (current == null || current.version() != expectedVersion)
            throw new IllegalStateException("tool version conflict");
        LocalToolRecord written = new LocalToolRecord(
                tool.id(),
                tool.name(),
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                tool.headers(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations(),
                tool.jsonPathFilter(),
                tool.tags(),
                tool.authType(),
                tool.authConfig(),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                tool.queryMapping(),
                tool.headerMapping(),
                tool.cookieMapping(),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                tool.allowlist(),
                tool.pluginChainPre(),
                tool.pluginChainPost(),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                tool.updatedAt(),
                expectedVersion + 1);
        tools.put(written.id(), written);
        return written;
    }

    @Override
    public boolean deleteTool(String id) {
        return tools.remove(id) != null;
    }

    @Override
    public synchronized List<LocalToolRecord> writeToolsAtomically(List<LocalCatalogBatchStore.ToolWrite> writes) {
        LinkedHashMap<String, LocalToolRecord> snapshot = new LinkedHashMap<>(tools);
        try {
            java.util.ArrayList<LocalToolRecord> result = new java.util.ArrayList<>(writes.size());
            for (LocalCatalogBatchStore.ToolWrite write : writes) {
                result.add(
                        write.create()
                                ? createTool(write.value())
                                : updateTool(write.value(), write.expectedVersion()));
            }
            return List.copyOf(result);
        } catch (RuntimeException e) {
            tools.clear();
            tools.putAll(snapshot);
            throw e;
        }
    }

    @Override
    public List<LocalResourceRecord> listResources(boolean includeInactive) {
        return resources.values().stream()
                .filter(v -> includeInactive || v.enabled())
                .toList();
    }

    @Override
    public Optional<LocalResourceRecord> getResource(String id) {
        return Optional.ofNullable(resources.get(id));
    }

    @Override
    public Optional<LocalResourceRecord> findResourceByUri(String uri) {
        return resources.values().stream().filter(v -> v.uri().equals(uri)).findFirst();
    }

    @Override
    public LocalResourceRecord createResource(LocalResourceRecord resource) {
        if (resources.putIfAbsent(resource.id(), resource) != null
                || findResourceByUri(resource.uri())
                        .filter(v -> !v.id().equals(resource.id()))
                        .isPresent()) {
            resources.remove(resource.id(), resource);
            throw new IllegalArgumentException("resource conflict: " + resource.uri());
        }
        return resource;
    }

    @Override
    public LocalResourceRecord updateResource(LocalResourceRecord resource, long expectedVersion) {
        LocalResourceRecord current = resources.get(resource.id());
        if (current == null || current.version() != expectedVersion)
            throw new IllegalStateException("resource version conflict");
        LocalResourceRecord written = new LocalResourceRecord(
                resource.id(),
                resource.uri(),
                resource.name(),
                resource.description(),
                resource.mimeType(),
                resource.content(),
                resource.tags(),
                resource.enabled(),
                resource.visibility(),
                resource.teamId(),
                resource.ownerId(),
                resource.createdAt(),
                resource.updatedAt(),
                expectedVersion + 1);
        resources.put(written.id(), written);
        return written;
    }

    @Override
    public boolean deleteResource(String id) {
        return resources.remove(id) != null;
    }

    @Override
    public List<LocalPromptRecord> listPrompts(boolean includeInactive) {
        return prompts.values().stream()
                .filter(v -> includeInactive || v.enabled())
                .toList();
    }

    @Override
    public Optional<LocalPromptRecord> getPrompt(String id) {
        return Optional.ofNullable(prompts.get(id));
    }

    @Override
    public Optional<LocalPromptRecord> findPromptByName(String name) {
        return prompts.values().stream().filter(v -> v.name().equals(name)).findFirst();
    }

    @Override
    public LocalPromptRecord createPrompt(LocalPromptRecord prompt) {
        if (prompts.putIfAbsent(prompt.id(), prompt) != null
                || findPromptByName(prompt.name())
                        .filter(v -> !v.id().equals(prompt.id()))
                        .isPresent()) {
            prompts.remove(prompt.id(), prompt);
            throw new IllegalArgumentException("prompt conflict: " + prompt.name());
        }
        return prompt;
    }

    @Override
    public LocalPromptRecord updatePrompt(LocalPromptRecord prompt, long expectedVersion) {
        LocalPromptRecord current = prompts.get(prompt.id());
        if (current == null || current.version() != expectedVersion)
            throw new IllegalStateException("prompt version conflict");
        LocalPromptRecord written = new LocalPromptRecord(
                prompt.id(),
                prompt.name(),
                prompt.displayName(),
                prompt.description(),
                prompt.template(),
                prompt.arguments(),
                prompt.tags(),
                prompt.enabled(),
                prompt.visibility(),
                prompt.teamId(),
                prompt.ownerId(),
                prompt.createdAt(),
                prompt.updatedAt(),
                expectedVersion + 1);
        prompts.put(written.id(), written);
        return written;
    }

    @Override
    public boolean deletePrompt(String id) {
        return prompts.remove(id) != null;
    }
}
