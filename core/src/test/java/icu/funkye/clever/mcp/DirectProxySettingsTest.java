package icu.funkye.clever.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class DirectProxySettingsTest {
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
