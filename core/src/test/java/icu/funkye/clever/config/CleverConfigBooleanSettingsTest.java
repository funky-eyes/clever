package icu.funkye.clever.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exact security-critical environment setting parsing, not silent false. */
class CleverConfigBooleanSettingsTest {
    @Test
    void retains_defaults_for_unset_and_blank_values() {
        assertThat(CleverConfig.parseBooleanSetting("CLEVER_AUTH_REQUIRED", null, true))
                .isTrue();
        assertThat(CleverConfig.parseBooleanSetting("CLEVER_AUTH_REQUIRED", " ", true))
                .isTrue();
        assertThat(CleverConfig.parseBooleanSetting("CLEVER_DCR_ENABLED", null, false))
                .isFalse();
        assertThat(CleverConfig.parseBooleanSetting("CLEVER_DCR_ENABLED", "\t", false))
                .isFalse();
    }

    @Test
    void parses_only_explicit_true_or_false_case_insensitively() {
        for (String value : new String[] {"true", "TRUE", " True "}) {
            assertThat(CleverConfig.parseBooleanSetting("CLEVER_AUTH_REQUIRED", value, false))
                    .as(value)
                    .isTrue();
        }
        for (String value : new String[] {"false", "FALSE", " False "}) {
            assertThat(CleverConfig.parseBooleanSetting("CLEVER_AUTH_REQUIRED", value, true))
                    .as(value)
                    .isFalse();
        }
    }

    @Test
    void rejects_typos_that_previously_disabled_auth_or_changed_security_scope() {
        for (String key : new String[] {
            "CLEVER_AUTH_REQUIRED",
            "CLEVER_TCP_TLS_ENABLED",
            "CLEVER_OAUTH_DISCOVERY_ENABLED",
            "CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED",
            "CLEVER_DCR_ENABLED",
            "CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS",
            "CLEVER_UPSTREAM_ALLOW_PRIVATE_NETWORKS",
            "CLEVER_OIDC_ALLOW_HTTP",
            "CLEVER_OIDC_JIT_PROVISIONING",
            "CLEVER_ROOT_ALLOW_FILE_SCHEME",
            "ROOT_ALLOW_FILE_SCHEME"
        }) {
            for (String raw : new String[] {"treu", "falsee", "1", "0", "yes", "on", "true:false"}) {
                assertThatThrownBy(() -> CleverConfig.parseBooleanSetting(key, raw, true))
                        .as(key + "=" + raw)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage(key + " must be true or false");
            }
        }
    }

    @Test
    void error_does_not_echo_untrusted_secret_like_configuration_values() {
        String unsafe = "private-token-like-value";
        assertThatThrownBy(() -> CleverConfig.parseBooleanSetting("CLEVER_AUTH_REQUIRED", unsafe, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("CLEVER_AUTH_REQUIRED must be true or false");
    }
}
