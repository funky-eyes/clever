package icu.funkye.clever.plugins.builtin;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileTypeAllowlistPluginConfigTest {
    @Test
    void parsesOnlyExplicitBooleanValues() {
        assertThat(FileTypeAllowlistPlugin.parseBooleanSetting("TEST", null, true))
                .isTrue();
        assertThat(FileTypeAllowlistPlugin.parseBooleanSetting("TEST", " ", false))
                .isFalse();
        assertThat(FileTypeAllowlistPlugin.parseBooleanSetting("TEST", " true ", false))
                .isTrue();
        assertThat(FileTypeAllowlistPlugin.parseBooleanSetting("TEST", "FALSE", true))
                .isFalse();
    }

    @Test
    void rejectsInvalidBooleanInsteadOfSilentlyDisablingPlugin() {
        assertThatThrownBy(() ->
                        FileTypeAllowlistPlugin.parseBooleanSetting("CLEVER_RESOURCE_FILETYPE_ENABLED", "treu", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be true or false");
    }
}
