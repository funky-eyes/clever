package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VaultCredentialSettingsTest {

    @Test
    void acceptsRootOriginWithOrWithoutTrailingSlash() {
        assertThatCode(() -> settings("https://vault.example:8200")).doesNotThrowAnyException();
        assertThatCode(() -> settings("https://vault.example:8200/")).doesNotThrowAnyException();
    }

    @Test
    void rejectsBasePathBecauseVaultAddressIsAnOrigin() {
        assertThatThrownBy(() -> settings("https://vault.example:8200/proxy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("origin URL")
                .hasMessageContaining("without path");
        assertThatThrownBy(() -> settings("https://vault.example:8200/%2e%2e/proxy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("origin URL");
    }

    @Test
    void rejectsInvalidVaultEnableFlagInsteadOfSilentlySkippingCredentials() {
        org.assertj.core.api.Assertions.assertThat(
                        VaultCredentialSettings.parseBooleanSetting("CLEVER_VAULT_CREDENTIALS_ENABLED", null, false))
                .isFalse();
        org.assertj.core.api.Assertions.assertThat(
                        VaultCredentialSettings.parseBooleanSetting("CLEVER_VAULT_CREDENTIALS_ENABLED", "TRUE", false))
                .isTrue();
        org.assertj.core.api.Assertions.assertThat(
                        VaultCredentialSettings.parseBooleanSetting("CLEVER_VAULT_CREDENTIALS_ENABLED", "false", true))
                .isFalse();
        for (String typo : new String[] {"treu", "1", "yes", "falsee"}) {
            assertThatThrownBy(() -> VaultCredentialSettings.parseBooleanSetting(
                            "CLEVER_VAULT_CREDENTIALS_ENABLED", typo, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("CLEVER_VAULT_CREDENTIALS_ENABLED must be true or false");
        }
    }

    private static VaultCredentialSettings settings(String address) {
        return new VaultCredentialSettings(
                true,
                URI.create(address),
                "vault-token",
                "",
                "secret",
                "contextforge/oauth",
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                65536);
    }
}
