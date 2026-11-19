package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExternalMcpPluginSettingsTest {
    @Test
    void rejectsCredentialFieldsBeforeAnyNetworkClientIsNeeded() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                        "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"tool_pre_invoke\"],\"token\":\"secret\"}]",
                        null))
                .hasMessageContaining("must not embed credentials");
    }

    @Test
    void rejectsNonIntegerPriorityInsteadOfSilentlyPromotingIt() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                        "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"tool_pre_invoke\"],\"priority\":\"1\"}]",
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("priority must be an integer");
    }

    @Test
    void rejectsStillUnsupportedHookFamiliesBeforeConstructingRuntimePlugin() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                        "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"http_auth_resolve_user\"]}]",
                        null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currently support");
    }
}
