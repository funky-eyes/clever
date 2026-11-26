package icu.funkye.clever.security;

import org.junit.jupiter.api.Test;

import java.net.IDN;

import static org.assertj.core.api.Assertions.assertThat;

class UnicodeDomainSecurityTest {
    @Test
    void allowsAsciiAndHighlyRestrictiveEastAsianScriptCombinations() {
        assertThat(UnicodeDomainSecurity.isSecure("example.com")).isTrue();
        assertThat(UnicodeDomainSecurity.isSecure("xn--r8jz45g.xn--zckzah")).isTrue();
        assertThat(UnicodeDomainSecurity.isSecure("xn--fiqs8s")).isTrue();
        assertThat(UnicodeDomainSecurity.isSecure("xn--3e0b707e")).isTrue();
    }

    @Test
    void rejectsLatinCyrillicHomographMixInsideOneLabel() {
        String mixed = IDN.toASCII("p\u0430ypal.com");
        assertThat(UnicodeDomainSecurity.isSecure(mixed)).isFalse();
    }

    @Test
    void rejectsMalformedAceLabelsEmptyLabelsAndIdentifierIgnorables() {
        assertThat(UnicodeDomainSecurity.isSecure("xn--a.com")).isFalse();
        assertThat(UnicodeDomainSecurity.isSecure("xn--not-valid-.com")).isFalse();
        assertThat(UnicodeDomainSecurity.isSecure("example..com")).isFalse();
        assertThat(UnicodeDomainSecurity.isSecure("ab\u200dcd.com")).isFalse();
    }
}
