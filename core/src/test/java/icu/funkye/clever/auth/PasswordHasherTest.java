package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordHasherTest {
    @Test
    void hashingPrimitiveDoesNotOwnPasswordStrengthPolicy() {
        char[] shortInternalSecret = "x".toCharArray();
        String encoded = PasswordHasher.hash(shortInternalSecret);
        assertThat(PasswordHasher.verify(shortInternalSecret, encoded)).isTrue();
    }

    @Test
    void verifiesOnlyTheOriginalPassword() {
        char[] password = "CorrectHorseBatteryStaple".toCharArray();
        String encoded = PasswordHasher.hash(password);
        assertThat(PasswordHasher.verify(password, encoded)).isTrue();
        assertThat(PasswordHasher.verify("not-the-password".toCharArray(), encoded))
                .isFalse();
    }

    @Test
    void absoluteKdfLimitCountsUnicodeCodePointsRatherThanUtf16Units() {
        char[] boundary = "\uD83D\uDE00"
                .repeat(PasswordHasher.MAX_KDF_PASSWORD_CODE_POINTS)
                .toCharArray();
        char[] overLimit = "\uD83D\uDE00"
                .repeat(PasswordHasher.MAX_KDF_PASSWORD_CODE_POINTS + 1)
                .toCharArray();

        assertThat(boundary.length).isGreaterThan(PasswordHasher.MAX_KDF_PASSWORD_CODE_POINTS);
        assertThat(PasswordHasher.withinKdfInputLimit(boundary)).isTrue();
        assertThat(PasswordHasher.withinKdfInputLimit(overLimit)).isFalse();
    }

    @Test
    void oversizedPasswordNeverReachesTheRealPasswordKdfInput() {
        char[] valid = "CorrectHorseBatteryStaple".toCharArray();
        String encoded = PasswordHasher.hash(valid);
        char[] oversized =
                "x".repeat(PasswordHasher.MAX_KDF_PASSWORD_CODE_POINTS + 1).toCharArray();

        assertThatThrownBy(() -> PasswordHasher.hash(oversized))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute hashing limit");
        assertThat(PasswordHasher.verify(oversized, encoded)).isFalse();
        assertThatCode(() -> PasswordHasher.consumeVerificationWork(oversized)).doesNotThrowAnyException();
    }
}
