package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordPolicyTest {
    @Test
    void defaultPolicyKeepsTheExistingTwelveCharacterCompatibilityContract() {
        PasswordPolicy policy = PasswordPolicy.defaults();
        assertThatCode(() -> policy.validate("lowercase-12".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy.validate("short-11abc".toCharArray()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 12");
    }

    @Test
    void configuredComplexityRequiresEveryEnabledCategory() {
        PasswordPolicy policy = new PasswordPolicy(new PasswordPolicySettings(12, 128, true, true, true, true));
        assertThatCode(() -> policy.validate("Strong-Password9".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> policy.validate("lower-password9".toCharArray()))
                .hasMessageContaining("uppercase");
        assertThatThrownBy(() -> policy.validate("UPPER-PASSWORD9".toCharArray()))
                .hasMessageContaining("lowercase");
        assertThatThrownBy(() -> policy.validate("Strong-Password".toCharArray()))
                .hasMessageContaining("number");
        assertThatThrownBy(() -> policy.validate("StrongPassword9".toCharArray()))
                .hasMessageContaining("special");
    }

    @Test
    void countsUnicodeCodePointsAndEnforcesMaximumLength() {
        PasswordPolicy exact = new PasswordPolicy(new PasswordPolicySettings(8, 8, false, false, false, false));
        assertThatCode(() -> exact.validate("abcdefg😀".toCharArray())).doesNotThrowAnyException();
        assertThatThrownBy(() -> exact.validate("abcdefgh😀".toCharArray())).hasMessageContaining("at most 8");
    }
}
