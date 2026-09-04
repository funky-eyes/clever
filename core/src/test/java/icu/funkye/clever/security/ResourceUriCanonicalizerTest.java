package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ResourceUriCanonicalizerTest {
    @Test
    void canonicalizesLegacyAndMappedLoopbackSpellings() {
        for (String value : new String[] {
                "2130706433", "0177.0.0.1", "0x7f000001", "127.1", "[::ffff:127.0.0.1]"}) {
            assertThat(ResourceUriCanonicalizer.canonicalHost(value)).as(value).isEqualTo("127.0.0.1");
        }
    }

    @Test
    void parsesUserInfoPortTrailingDotAndIdnWithoutChangingPathSemantics() {
        var parsed = ResourceUriCanonicalizer.parse("https://good.example@BLOCKED.example.:8443/a");
        assertThat(parsed.scheme()).isEqualTo("https");
        assertThat(parsed.host()).isEqualTo("blocked.example");
        assertThat(ResourceUriCanonicalizer.canonicalHost("münchen.de")).isEqualTo("xn--mnchen-3ya.de");
    }

    @Test
    void domainMatchingHonorsLabelBoundary() {
        assertThat(ResourceUriCanonicalizer.domainMatches("api.blocked.example", "blocked.example")).isTrue();
        assertThat(ResourceUriCanonicalizer.domainMatches("evilblocked.example", "blocked.example")).isFalse();
    }

    @Test
    void requiresSchemeButAllowsSchemeWithoutHostForCallerSpecificPolicy() {
        assertThatThrownBy(() -> ResourceUriCanonicalizer.parse("example.com/a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ResourceUriCanonicalizer.parse("file:///tmp/a.txt").host()).isEmpty();
    }
}
