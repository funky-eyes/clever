package icu.funkye.clever.plugins;

import java.util.List;
import java.util.Optional;

/** Durable per-team/per-A2A-agent plugin policy bindings resolved on every invocation. */
public interface A2AAgentPluginBindingStore {
    record Binding(
            String id,
            String teamId,
            String agentName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String onError,
            String bindingReferenceId,
            long createdAt,
            String createdBy,
            long updatedAt,
            String updatedBy,
            long version) {}

    record Seed(
            String teamId,
            String agentName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String onError,
            String bindingReferenceId) {}

    Binding upsert(Seed seed, String actor) throws Exception;

    List<Binding> list(String teamId, String bindingReferenceId) throws Exception;
    /** Exact agent rows override wildcard rows for the same plugin, including explicit DISABLED rows. */
    List<Binding> resolve(String teamId, String agentName) throws Exception;

    Optional<Binding> findById(String id) throws Exception;

    Optional<Binding> deleteById(String id) throws Exception;

    List<Binding> deleteByReference(String bindingReferenceId) throws Exception;

    Optional<Binding> disableById(String id, String actor) throws Exception;
}
