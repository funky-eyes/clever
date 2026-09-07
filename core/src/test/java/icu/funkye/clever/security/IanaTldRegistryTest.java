package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IanaTldRegistryTest {
    @Test
    void acceptsDelegatedAsciiAndIdnTlds() {
        assertThat(IanaTldRegistry.isValidTld("example.com")).isTrue();
        assertThat(IanaTldRegistry.isValidTld("example.sg")).isTrue();
        assertThat(IanaTldRegistry.isValidTld("example.xn--p1ai")).isTrue();
    }

    @Test
    void rejectsUnknownOrMissingTld() {
        assertThat(IanaTldRegistry.isValidTld("example.daks")).isFalse();
        assertThat(IanaTldRegistry.isValidTld("internal")).isFalse();
        assertThat(IanaTldRegistry.isValidTld("")).isFalse();
    }
}
