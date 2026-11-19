package icu.funkye.clever.plugins.builtin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceFilterPluginConfigTest {
    @Test
    void parsesOnlyExplicitBooleanValues() {
        assertThat(ResourceFilterPlugin.parseBooleanSetting("TEST", null, true)).isTrue();
        assertThat(ResourceFilterPlugin.parseBooleanSetting("TEST", " ", false)).isFalse();
        assertThat(ResourceFilterPlugin.parseBooleanSetting("TEST", " true ", false))
                .isTrue();
        assertThat(ResourceFilterPlugin.parseBooleanSetting("TEST", "FALSE", true))
                .isFalse();
    }

    @Test
    void rejectsInvalidBooleanInsteadOfSilentlyDisablingPlugin() {
        assertThatThrownBy(
                        () -> ResourceFilterPlugin.parseBooleanSetting("CLEVER_RESOURCE_FILTER_ENABLED", "treu", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be true or false");
    }
}
