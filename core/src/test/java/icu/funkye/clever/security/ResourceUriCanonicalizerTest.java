package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ResourceUriCanonicalizerTest {
    @Test
    void canonicalizesStandardAndMappedIpLiterals() {
        assertThat(ResourceUriCanonicalizer.canonicalHost("127.0.0.1")).isEqualTo("127.0.0.1");
        assertThat(ResourceUriCanonicalizer.canonicalHost("[::ffff:127.0.0.1]")).isEqualTo("127.0.0.1");
    }

    @Test
    void canonicalHostAcceptsOnlyHostSyntax() {
        assertThat(ResourceUriCanonicalizer.canonicalHost("[::1]")).isEqualTo("0:0:0:0:0:0:0:1");
        assertThat(ResourceUriCanonicalizer.canonicalHost("2001:db8::1")).isEqualTo("2001:db8:0:0:0:0:0:1");
        for (String value : new String[] {
                "trusted.example:443",
                "trusted.example:evil",
                "[::1]:443",
                "[::1].evil",
                "[trusted.example]"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.canonicalHost(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsAmbiguousNumericIpv4Spellings() {
        for (String value : new String[] {
                "2130706433",
                "0177.0.0.1",
                "0x7f000001",
                "127.1",
                "010.0.0.1",
                "09.0.0.1",
                "00127.0.0.1",
                "127.0.0.01"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.canonicalHost(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous IPv4 syntax");
        }
    }

    @Test
    void rejectsAmbiguousIpv4EmbeddedInIpv6() {
        assertThat(ResourceUriCanonicalizer.canonicalHost("[::ffff:127.0.0.1]"))
                .isEqualTo("127.0.0.1");
        for (String value : new String[] {
                "[::ffff:010.0.0.1]",
                "[::ffff:00127.0.0.1]",
                "[::ffff:127.0.0.01]",
                "[::ffff:09.0.0.1]"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.canonicalHost(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous embedded IPv4 syntax");
        }
    }

    @Test
    void parsesUserInfoPortTrailingDotAndIdnWithoutChangingPathSemantics() {
        var parsed = ResourceUriCanonicalizer.parse("https://good.example@BLOCKED.example.:8443/a");
        assertThat(parsed.scheme()).isEqualTo("https");
        assertThat(parsed.host()).isEqualTo("blocked.example");
        assertThat(ResourceUriCanonicalizer.canonicalHost("münchen.de")).isEqualTo("xn--mnchen-3ya.de");
        assertThat(ResourceUriCanonicalizer.parse("https://münchen.de/a").host()).isEqualTo("xn--mnchen-3ya.de");
        assertThat(ResourceUriCanonicalizer.parse("https://münchen.de:8443/a").host()).isEqualTo("xn--mnchen-3ya.de");
    }

    @Test
    void preservesCanonicalEquivalentUnicodeIdn() {
        assertThat(ResourceUriCanonicalizer.canonicalHost("mu\u0308nchen.de"))
                .isEqualTo("xn--mnchen-3ya.de");
        assertThat(ResourceUriCanonicalizer.canonicalHost("pay\u03c3pal.com"))
                .isEqualTo("xn--paypal-d1e.com");
    }

    @Test
    void rejectsLossyIdnMappings() {
        for (String value : new String[] {
                "fa\u00df.de",
                "soft\u00adhyphen.de",
                "join\u200der.de",
                "pay\u03c2pal.com"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.canonicalHost(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous IDN mapping");
        }
    }

    @Test
    void permitsSingleDnsRootDotButRejectsRepeatedTrailingDots() {
        assertThat(ResourceUriCanonicalizer.parse("https://trusted.example./a").host())
                .isEqualTo("trusted.example");
        for (String value : new String[] {
                "https://trusted.example../a",
                "https://127.0.0.1../a"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("host is invalid");
        }
    }

    @Test
    void preservesEncodedUserInfoWithoutReinterpretingHost() {
        var parsed = ResourceUriCanonicalizer.parse("https://user%40tenant@example.com/a");
        assertThat(parsed.host()).isEqualTo("example.com");
    }

    @Test
    void rejectsAmbiguousHostEncodings() {
        for (String value : new String[] {
                "https://exa%6Dple.com/a",
                "https://foo+bar.example/a",
                "https://foo%40bar.example/a",
                "https://foo%3A443.example/a"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous host encoding");
        }
    }

    @Test
    void rejectsInvalidHostSyntaxInsteadOfReturningRawAuthority() {
        for (String value : new String[] {
                "https://exa!mple.com/a",
                "https://my..com/a",
                "https://foo_bar.com/a",
                "https://-bad.example/a",
                "https://bad-.example/a"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("host is invalid");
        }
    }

    @Test
    void rejectsMalformedHttpAuthoritiesBeforeHostCanonicalization() {
        for (String value : new String[] {
                "https://trusted.example:evil/a",
                "https://trusted.example:443.evil/a",
                "https://trusted.example:65536/a",
                "https://user@evil@trusted.example/a",
                "https:///missing-host"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsAmbiguousNumericHttpHostsBeforePolicyEvaluation() {
        for (String value : new String[] {
                "https://010.0.0.1/a",
                "https://0177.0.0.1/a",
                "https://127.1/a",
                "https://2130706433/a",
                "https://0x7f000001/a"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous IPv4 syntax");
        }
    }

    @Test
    void rejectsAmbiguousEmbeddedIpv4InHttpIpv6Literal() {
        for (String value : new String[] {
                "https://[::ffff:010.0.0.1]/a",
                "https://[::ffff:00127.0.0.1]/a",
                "https://[::ffff:127.0.0.01]/a",
                "https://[::ffff:09.0.0.1]/a"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.parse(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous embedded IPv4 syntax");
        }
    }

    @Test
    void boundsHttpDnsHostLengthWithoutConstrainingCustomSchemes() {
        String valid = String.join(".", "a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(61));
        String tooLong = String.join(".", "a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(63));
        assertThat(valid).hasSize(253);
        assertThat(tooLong).hasSize(255);
        assertThat(ResourceUriCanonicalizer.parse("https://" + valid + "/a").host()).isEqualTo(valid);
        assertThatThrownBy(() -> ResourceUriCanonicalizer.parse("https://" + tooLong + "/a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("host is too long");
        assertThat(ResourceUriCanonicalizer.parse("demo://" + tooLong + "/a").host()).isEqualTo(tooLong);
    }

    @Test
    void keepsCustomSchemeAuthorityCompatibility() {
        var parsed = ResourceUriCanonicalizer.parse("demo://safe:opaque/path");
        assertThat(parsed.scheme()).isEqualTo("demo");
        assertThat(parsed.host()).isEqualTo("safe");
    }

    @Test
    void policyDomainsRejectEndpointSyntaxButKeepIpLiterals() {
        assertThat(ResourceUriCanonicalizer.canonicalDomain("münchen.de."))
                .isEqualTo("xn--mnchen-3ya.de");
        assertThat(ResourceUriCanonicalizer.isIpLiteral(ResourceUriCanonicalizer.canonicalDomain("[::1]"))).isTrue();
        for (String value : new String[] {
                "trusted.example:443",
                "trusted.example:evil",
                "[::1]:443",
                "user@trusted.example",
                "[trusted.example]",
                "[127.0.0.1]",
                "[v1.fe80]"}) {
            assertThatThrownBy(() -> ResourceUriCanonicalizer.canonicalDomain(value))
                    .as(value)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void preservesIpv6LiteralSemantics() {
        var parsed = ResourceUriCanonicalizer.parse("https://[2001:db8::1]:8443/a");
        assertThat(ResourceUriCanonicalizer.isIpLiteral(parsed.host())).isTrue();
    }

    @Test
    void domainMatchingHonorsDnsAndIpBoundaries() {
        assertThat(ResourceUriCanonicalizer.domainMatches("api.blocked.example", "blocked.example")).isTrue();
        assertThat(ResourceUriCanonicalizer.domainMatches("evilblocked.example", "blocked.example")).isFalse();
        assertThat(ResourceUriCanonicalizer.domainMatches("127.0.0.1", "127.0.0.1")).isTrue();
        assertThat(ResourceUriCanonicalizer.domainMatches("evil.127.0.0.1", "127.0.0.1")).isFalse();
        assertThat(ResourceUriCanonicalizer.domainMatches("::1", "[::1]")).isTrue();
    }

    @Test
    void requiresSchemeButAllowsSchemeWithoutHostForCallerSpecificPolicy() {
        assertThatThrownBy(() -> ResourceUriCanonicalizer.parse("example.com/a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ResourceUriCanonicalizer.parse("file:///tmp/a.txt").host()).isEmpty();
    }
}
