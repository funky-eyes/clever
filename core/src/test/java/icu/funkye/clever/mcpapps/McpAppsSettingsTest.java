package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class McpAppsSettingsTest {
    @Test
    void rejectsUnboundedOrInvalidOperationalSettings() {
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(31), Duration.ofMinutes(5), 1000, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("30 minutes");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ZERO, 1000, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cleanup interval");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 10001, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("batch size");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 1000, 101))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max batches");
    }
}
