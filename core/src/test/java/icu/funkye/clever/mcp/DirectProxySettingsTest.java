package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DirectProxySettingsTest {
    @Test
    void directProxyTasksRequireAnIndependentExplicitOptIn() {
        assertThat(new DirectProxySettings(true).tasksEnabled()).isFalse();
        assertThat(new DirectProxySettings(true, true).tasksEnabled()).isTrue();
        assertThat(DirectProxySettings.parseTasksEnabled(null)).isFalse();
        assertThat(DirectProxySettings.parseTasksEnabled(" false ")).isFalse();
        assertThat(DirectProxySettings.parseTasksEnabled("TRUE")).isTrue();
        assertThatThrownBy(() -> new DirectProxySettings(false, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires CLEVER_DIRECT_PROXY_ENABLED");
        assertThatThrownBy(() -> DirectProxySettings.parseTasksEnabled("yes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_DIRECT_PROXY_TASKS_ENABLED");
    }

    @Test
    void interactiveContinuationsRequireIndependentExplicitOptIn() {
        assertThat(new DirectProxySettings(true).mrtrEnabled()).isFalse();
        assertThat(new DirectProxySettings(true, true).mrtrEnabled()).isFalse();
        assertThat(new DirectProxySettings(true, false, true).mrtrEnabled()).isTrue();
        assertThat(DirectProxySettings.parseMrtrEnabled(null)).isFalse();
        assertThat(DirectProxySettings.parseMrtrEnabled("")).isFalse();
        assertThat(DirectProxySettings.parseMrtrEnabled(" FALSE ")).isFalse();
        assertThat(DirectProxySettings.parseMrtrEnabled("True")).isTrue();
        assertThatThrownBy(() -> new DirectProxySettings(false, false, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_DIRECT_PROXY_MRTR_ENABLED requires");
        assertThatThrownBy(() -> DirectProxySettings.parseMrtrEnabled("yes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_DIRECT_PROXY_MRTR_ENABLED");
    }

    @Test
    void defaultIsDisabledAndInvalidEnvironmentIsRejected() {
        assertThat(DirectProxySettings.parseEnabled(null)).isFalse();
        assertThat(DirectProxySettings.parseEnabled("")).isFalse();
        assertThat(DirectProxySettings.parseEnabled(" TRUE ")).isTrue();
        assertThat(DirectProxySettings.parseEnabled("False")).isFalse();
        assertThatThrownBy(() -> DirectProxySettings.parseEnabled("yes"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CLEVER_DIRECT_PROXY_ENABLED");
    }
}
