package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class PasswordPolicySettingsTest {
    @Test
    void defaultsPreserveExistingCleverMinimumWithoutNewComplexityRequirements() {
        assertThat(PasswordPolicySettings.from(Map.of())).isEqualTo(
                new PasswordPolicySettings(12, 1024, false, false, false, false));
    }

    @Test
    void parsesAllSupportedPolicySettingsStrictly() {
        PasswordPolicySettings settings = PasswordPolicySettings.from(Map.of(
                "CLEVER_PASSWORD_MIN_LENGTH", "14",
                "CLEVER_PASSWORD_MAX_LENGTH", "128",
                "CLEVER_PASSWORD_REQUIRE_UPPERCASE", "true",
                "CLEVER_PASSWORD_REQUIRE_LOWERCASE", "true",
                "CLEVER_PASSWORD_REQUIRE_NUMBERS", "true",
                "CLEVER_PASSWORD_REQUIRE_SPECIAL", "true"));
        assertThat(settings).isEqualTo(new PasswordPolicySettings(14, 128, true, true, true, true));
    }

    @Test
    void rejectsInvalidBooleanAndLengthRanges() {
        assertThatThrownBy(() -> PasswordPolicySettings.from(Map.of(
                "CLEVER_PASSWORD_REQUIRE_UPPERCASE", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PasswordPolicySettings(7, 128, false, false, false, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PasswordPolicySettings(64, 32, false, false, false, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
