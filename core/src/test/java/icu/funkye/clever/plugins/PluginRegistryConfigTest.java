package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PluginRegistryConfigTest {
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
