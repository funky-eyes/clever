package icu.funkye.clever.configuration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigurationExportCryptoTest {
    @Test
    void roundTripsPortableAesGcmEnvelope() {
        ConfigurationExportCrypto crypto = new ConfigurationExportCrypto("source-environment-secret");
        String encoded = crypto.encrypt("{\"Authorization\":\"Bearer secret\"}");
        assertThat(encoded).doesNotContain("Bearer");
        assertThat(crypto.decrypt(encoded)).isEqualTo("{\"Authorization\":\"Bearer secret\"}");
    }

    @Test
    void wrongSecretFailsClosed() {
        String encoded = new ConfigurationExportCrypto("one").encrypt("secret");
        assertThatThrownBy(() -> new ConfigurationExportCrypto("two").decrypt(encoded))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
