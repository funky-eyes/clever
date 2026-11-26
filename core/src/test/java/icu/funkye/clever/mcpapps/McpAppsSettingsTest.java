package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsSettingsTest {
    @Test
    void rejectsUnboundedOrInvalidOperationalSettings() {
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(31), Duration.ofMinutes(5), 1000, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("30 minutes");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ZERO, 1000, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cleanup interval");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 10001, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batch size");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 1000, 101))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max batches");
    }

    @Test
    void parsesOnlyExplicitBooleanValues() {
        assertThat(McpAppsSettings.parseBooleanSetting("TEST", null, true)).isTrue();
        assertThat(McpAppsSettings.parseBooleanSetting("TEST", " ", false)).isFalse();
        assertThat(McpAppsSettings.parseBooleanSetting("TEST", " true ", false)).isTrue();
        assertThat(McpAppsSettings.parseBooleanSetting("TEST", "FALSE", true)).isFalse();
    }

    @Test
    void rejectsInvalidBooleanInsteadOfSilentlyDisablingMcpApps() {
        assertThatThrownBy(() -> McpAppsSettings.parseBooleanSetting("CLEVER_MCP_APPS_ENABLED", "treu", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be true or false");
    }
}
