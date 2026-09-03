package icu.funkye.clever.plugins;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Durable per-team/per-tool plugin policy bindings resolved on every logical tool invocation. */
public interface ToolPluginBindingStore {
    record Binding(
            String id,
            String teamId,
            String toolName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String bindingReferenceId,
            long createdAt,
            String createdBy,
            long updatedAt,
            String updatedBy,
            long version) { }

    record Seed(
            String teamId,
            String toolName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String bindingReferenceId) { }

    record PruneScope(
            String teamId,
            String pluginId,
            String bindingReferenceId,
            Set<String> retainedToolNames) {
        public PruneScope {
            retainedToolNames = Set.copyOf(retainedToolNames == null ? Set.of() : retainedToolNames);
        }
    }

    /** Atomic full-replace/upsert operation used by external policy controllers. */
    List<Binding> upsert(List<Seed> seeds, List<PruneScope> pruneScopes, String actor) throws Exception;

    List<Binding> list(String teamId, String bindingReferenceId) throws Exception;

    /** Resolve exact and wildcard tool bindings for the supplied authorization teams. */
    List<Binding> resolve(Set<String> teamIds, String toolName) throws Exception;

    Optional<Binding> deleteById(String id) throws Exception;

    List<Binding> deleteByReference(String bindingReferenceId) throws Exception;
}
