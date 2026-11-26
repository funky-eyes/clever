package icu.funkye.clever.security;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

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

    @Test
    void frozenContextForgeSnapshotIsNotTruncated() throws Exception {
        assertThat(IanaTldRegistry.VERSION).isEqualTo("2026021400");
        Field valid = IanaTldRegistry.class.getDeclaredField("VALID");
        valid.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> values = (Set<String>) valid.get(null);
        assertThat(values.size()).isBetween(1_000, 2_000);
        assertThat(values).contains("com", "org", "net", "sg", "xn--p1ai", "xn--fiqs8s");
    }
}
