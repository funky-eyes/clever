package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PasswordHasherTest {
    @Test
    void verifiesOnlyTheOriginalPassword() {
        char[] password = "CorrectHorseBatteryStaple".toCharArray();
        String encoded = PasswordHasher.hash(password);
        assertThat(PasswordHasher.verify(password, encoded)).isTrue();
        assertThat(PasswordHasher.verify("not-the-password".toCharArray(), encoded)).isFalse();
    }
}
