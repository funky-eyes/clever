package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PluginRegistryConfigTest {
    @Test
    void discoveredRegistryUsesConfiguredDefaultWhenSnapshotHasNoOverride() {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_PLUGINS_ENABLED");
        boolean configured = PluginRegistry.parseBooleanSetting("CLEVER_PLUGINS_ENABLED", raw, true);
        var registry = PluginRegistry.discoverFromSystem();
        assertThat(registry.globallyEnabled(new PluginRuntimeStore.Snapshot(null, java.util.Map.of(), 0)))
                .isEqualTo(configured);
    }

    @Test
    void parsesOnlyExplicitBooleanValues() {
        assertThat(PluginRegistry.parseBooleanSetting("TEST", null, true)).isTrue();
        assertThat(PluginRegistry.parseBooleanSetting("TEST", " ", false)).isFalse();
        assertThat(PluginRegistry.parseBooleanSetting("TEST", " true ", false)).isTrue();
        assertThat(PluginRegistry.parseBooleanSetting("TEST", "FALSE", true)).isFalse();
    }

    @Test
    void rejectsInvalidBooleanInsteadOfSilentlyDisablingAllPlugins() {
        assertThatThrownBy(() -> PluginRegistry.parseBooleanSetting("CLEVER_PLUGINS_ENABLED", "treu", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be true or false");
    }
}
