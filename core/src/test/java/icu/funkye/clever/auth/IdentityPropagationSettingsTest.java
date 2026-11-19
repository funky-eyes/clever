package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdentityPropagationSettingsTest {
    @Test
    void defaultsToSecurelyDisabled() {
        IdentityPropagationSettings settings = IdentityPropagationSettings.fromEnvironment(Map.of());

        assertThat(settings.enabled()).isFalse();
        assertThat(settings.mcpMetaEnabled()).isFalse();
        assertThat(settings.headerMode()).isEqualTo(IdentityPropagationCodec.HeaderMode.NONE);
    }

    @Test
    void enablesMcpMetaAndCompatibilityHeadersIndependently() {
        IdentityPropagationSettings settings = IdentityPropagationSettings.fromEnvironment(Map.of(
                IdentityPropagationSettings.MCP_META_ENV, "true",
                IdentityPropagationSettings.HEADERS_ENV, "both"));

        assertThat(settings.enabled()).isTrue();
        assertThat(settings.mcpMetaEnabled()).isTrue();
        assertThat(settings.headerMode()).isEqualTo(IdentityPropagationCodec.HeaderMode.BOTH);
    }

    @Test
    void rejectsUnknownOrAmbiguousValues() {
        assertThatThrownBy(() -> IdentityPropagationSettings.fromEnvironment(
                        Map.of(IdentityPropagationSettings.MCP_META_ENV, "yes")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(IdentityPropagationSettings.MCP_META_ENV);
        assertThatThrownBy(() -> IdentityPropagationSettings.fromEnvironment(
                        Map.of(IdentityPropagationSettings.HEADERS_ENV, "magic")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(IdentityPropagationSettings.HEADERS_ENV);
    }
}
