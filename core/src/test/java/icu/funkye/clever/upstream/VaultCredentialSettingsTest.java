package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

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

    private static VaultCredentialSettings settings(String address) {
        return new VaultCredentialSettings(true, URI.create(address), "vault-token", "",
                "secret", "contextforge/oauth", Duration.ofSeconds(1), Duration.ofSeconds(1), 65536);
    }
}
