package icu.funkye.clever.plugins;

import java.util.Map;

/** Durable cross-replica overrides for global plugin enablement and per-plugin mode. */
public interface PluginRuntimeStore {
    record Snapshot(Boolean globallyEnabled, Map<String, PluginMode> modes, long version) {
        public Snapshot {
            modes = Map.copyOf(modes == null ? Map.of() : modes);
        }
    }

    Snapshot snapshot() throws Exception;

    Snapshot setGloballyEnabled(boolean enabled, String actor) throws Exception;

    Snapshot setPluginMode(String pluginName, PluginMode mode, String actor) throws Exception;

    Snapshot clearPluginMode(String pluginName, String actor) throws Exception;
}
