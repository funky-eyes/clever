package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginProtectionSettingsTest {
    @Test
    void defaultsAreBoundedAndSecure() {
        LoginProtectionSettings settings = LoginProtectionSettings.from(Map.of());
        assertThat(settings.maxFailedAttempts()).isEqualTo(10);
        assertThat(settings.lockout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(settings.minimumFailureDuration()).isEqualTo(Duration.ofMillis(250));
    }

    @Test
    void rejectsUnsafeOrMalformedValues() {
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_LOCKOUT_SECONDS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_FAILURE_MIN_RESPONSE_MS", "5001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LoginProtectionSettings.from(Map.of("CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", "nope")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
