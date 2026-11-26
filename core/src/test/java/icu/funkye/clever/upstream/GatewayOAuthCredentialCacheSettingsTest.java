package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthCredentialCacheSettingsTest {
    @Test
    void parsesPositiveBoundsAndRejectsInvalidOrUnboundedValues() {
        assertThat(GatewayOAuthCredentialCacheSettings.positiveInt("TEST", null, 300))
                .isEqualTo(300);
        assertThat(GatewayOAuthCredentialCacheSettings.positiveInt("TEST", " 12 ", 300))
                .isEqualTo(12);
        for (String value : new String[] {"0", "-1", "invalid", "2147483648"}) {
            assertThatThrownBy(() -> GatewayOAuthCredentialCacheSettings.positiveInt("TEST", value, 300))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
