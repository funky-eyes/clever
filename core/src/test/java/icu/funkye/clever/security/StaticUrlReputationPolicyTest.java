package icu.funkye.clever.security;

import org.junit.jupiter.api.Test;

import java.net.IDN;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StaticUrlReputationPolicyTest {
    private final StaticUrlReputationPolicy policy = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
            Set.of("trusted.internal"),
            List.of("^http://legacy\\.internal/allowed"),
            Set.of("bad.example", "127.0.0.1"),
            List.of("crypto"),
            true,
            3.65d,
            true));

    @Test
    void allowRulesRunBeforeHttpsGate() {
        assertThat(policy.evaluate("http://trusted.internal/a").allowed()).isTrue();
        assertThat(policy.evaluate("http://legacy.internal/allowed/x").allowed())
                .isTrue();
    }

    @Test
    void ipAllowlistRequiresExactHostMatch() {
        StaticUrlReputationPolicy ipAllowlist = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("127.0.0.1"), List.of(), Set.of(), List.of(), false, 3.65d, true));
        assertThat(ipAllowlist.evaluate("http://127.0.0.1/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.ALLOWLIST_DOMAIN);
        assertThat(ipAllowlist.evaluate("http://evil.127.0.0.1/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.INSECURE_SCHEME);
    }

    @Test
    void secureGateRunsBeforeDenyListsLikeContextForge() {
        assertThat(policy.evaluate("http://bad.example/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.INSECURE_SCHEME);
    }

    @Test
    void blocksDomainStandardIpAndPatterns() {
        assertThat(policy.evaluate("https://api.bad.example/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.BLOCKED_DOMAIN);
        assertThat(policy.evaluate("https://127.0.0.1/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.BLOCKED_DOMAIN);
        assertThat(policy.evaluate("https://safe.example/crypto-invest").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.BLOCKED_PATTERN);
    }

    @Test
    void mapsAmbiguousAuthoritiesToMalformedUrl() {
        for (String uri : List.of(
                "https://exa%6Dple.com/a",
                "https://foo+bar.example/a", "https://foo%40bar.example/a", "https://foo%3A443.example/a")) {
            assertThat(policy.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
    }

    @Test
    void ambiguousNumericIpv4IsMalformedBeforeAllowlistOrDenylist() {
        StaticUrlReputationPolicy numericPolicy = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("8.0.0.1", "127.0.0.1"), List.of(), Set.of("10.0.0.1"), List.of(), false, 3.65d, true));
        for (String uri : List.of(
                "https://010.0.0.1/a",
                "https://0177.0.0.1/a",
                "https://09.0.0.1/a",
                "https://127.1/a",
                "https://2130706433/a",
                "https://0x7f000001/a")) {
            assertThat(numericPolicy.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
    }

    @Test
    void ambiguousEmbeddedIpv4IsMalformedBeforeAllowlistOrDenylist() {
        StaticUrlReputationPolicy numericPolicy = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("10.0.0.1", "127.0.0.1"), List.of(), Set.of("9.0.0.1"), List.of(), false, 3.65d, true));
        for (String uri : List.of(
                "https://[::ffff:010.0.0.1]/a",
                "https://[::ffff:00127.0.0.1]/a",
                "https://[::ffff:127.0.0.01]/a",
                "https://[::ffff:09.0.0.1]/a")) {
            assertThat(numericPolicy.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
    }

    @Test
    void lossyIdnMappingCannotCollapseIntoAllowlistedDomain() {
        StaticUrlReputationPolicy allowlisted = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("fass.de", "softhyphen.de", "joiner.de", "xn--paypal-d1e.com"),
                List.of(),
                Set.of(),
                List.of(),
                false,
                3.65d,
                true));
        for (String uri : List.of(
                "https://fa\u00df.de/a",
                "https://soft\u00adhyphen.de/a",
                "https://join\u200der.de/a",
                "https://pay\u03c2pal.com/a")) {
            assertThat(allowlisted.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
        assertThat(allowlisted.evaluate("https://pay\u03c3pal.com/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.ALLOWLIST_DOMAIN);
    }

    @Test
    void overlongHttpHostIsMalformedBeforePolicyRules() {
        String tooLong = String.join(".", "a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(63));
        StaticUrlReputationPolicy permissive = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of(), List.of("^.*$"), Set.of(), List.of(), false, 3.65d, false));
        assertThat(permissive.evaluate("https://" + tooLong + "/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
    }

    @Test
    void repeatedTrailingDotCannotCollapseIntoAllowlistedDomain() {
        StaticUrlReputationPolicy allowlisted = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("trusted.example"), List.of(), Set.of(), List.of(), false, 3.65d, true));
        assertThat(allowlisted.evaluate("https://trusted.example./a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.ALLOWLIST_DOMAIN);
        assertThat(allowlisted.evaluate("https://trusted.example../a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
    }

    @Test
    void malformedHttpAuthorityCannotUseDomainAllowlist() {
        StaticUrlReputationPolicy allowlisted = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of("trusted.example"), List.of(), Set.of(), List.of(), false, 3.65d, true));
        for (String uri : List.of(
                "https://trusted.example:evil/a",
                "https://trusted.example:443.evil/a",
                "https://trusted.example:65536/a",
                "https://user@evil@trusted.example/a",
                "https:///missing-host")) {
            assertThat(allowlisted.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
    }

    @Test
    void malformedHostSyntaxIsBlockedWithoutHeuristics() {
        StaticUrlReputationPolicy strictSyntax = new StaticUrlReputationPolicy(
                new StaticUrlReputationPolicy.Config(Set.of(), List.of(), Set.of(), List.of(), false, 3.65d, true));
        for (String uri : List.of(
                "https://exa!mple.com/a",
                "https://my..com/a",
                "https://foo_bar.com/a",
                "https://-bad.example/a",
                "https://bad-.example/a")) {
            assertThat(strictSyntax.evaluate(uri).category())
                    .as(uri)
                    .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
        }
    }

    @Test
    void rejectsMissingHostAndHighEntropyDomain() {
        assertThat(policy.evaluate("mailto:user@example.com").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_DOMAIN);
        assertThat(policy.evaluate("https://axb12c34d56ef.com/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.HIGH_ENTROPY_DOMAIN);
    }

    @Test
    void rejectsIllegalTldBeforeUnicodeCheckLikeContextForge() {
        StaticUrlReputationPolicy tldPolicy = heuristicPolicy();
        assertThat(tldPolicy.evaluate("https://test.daks/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.ILLEGAL_TLD);
        assertThat(tldPolicy.evaluate("https://example.com/a").allowed()).isTrue();
    }

    @Test
    void rejectsMalformedHostsLikeContextForge() {
        StaticUrlReputationPolicy heuristic = heuristicPolicy();
        assertThat(heuristic.evaluate("https://my..com/a").allowed()).isFalse();
        assertThat(heuristic.evaluate("https://exa!mple.com/a").allowed()).isFalse();
        assertThat(heuristic.evaluate("https://332.168.0.1:442/a").allowed()).isFalse();
    }

    @Test
    void validIpLiteralsSkipDomainHeuristics() {
        StaticUrlReputationPolicy heuristic = heuristicPolicy();
        assertThat(heuristic.evaluate("https://192.168.0.1:442/a").allowed()).isTrue();
        assertThat(heuristic.evaluate("https://[2001:db8:20c:1::bbb]:442/a").allowed())
                .isTrue();
    }

    @Test
    void rejectsMixedScriptUnicodeDomainWhenHeuristicsAreEnabled() {
        StaticUrlReputationPolicy unicodePolicy = heuristicPolicy();
        String mixed = IDN.toASCII("p\u0430ypal.com");
        assertThat(unicodePolicy.evaluate("https://" + mixed + "/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.UNICODE_SPOOFING);
    }

    @Test
    void rejectsUnsafeBacktrackingRegexAtConfigurationBoundary() {
        assertThatThrownBy(() -> new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                        Set.of(), List.of("(a+)+$"), Set.of(), List.of(), false, 3.65d, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsafe");
    }

    @Test
    void rejectsMalformedDomainConfiguration() {
        assertThatThrownBy(() -> new StaticUrlReputationPolicy.Config(
                        Set.of("foo_bar.example"), List.of(), Set.of(), List.of(), false, 3.65d, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("host is invalid");
    }

    @Test
    void rejectsLossyIdnDomainConfiguration() {
        for (String domain : List.of("fa\u00df.de", "soft\u00adhyphen.de", "join\u200der.de", "pay\u03c2pal.com")) {
            assertThatThrownBy(() -> new StaticUrlReputationPolicy.Config(
                            Set.of(domain), List.of(), Set.of(), List.of(), false, 3.65d, true))
                    .as(domain)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ambiguous IDN mapping");
        }
    }

    @Test
    void rejectsEndpointSyntaxInDomainConfiguration() {
        for (String domain : List.of(
                "trusted.example:443",
                "trusted.example:evil",
                "[::1]:443",
                "user@trusted.example",
                "[trusted.example]",
                "[127.0.0.1]",
                "[v1.fe80]")) {
            assertThatThrownBy(() -> new StaticUrlReputationPolicy.Config(
                            Set.of(domain), List.of(), Set.of(), List.of(), false, 3.65d, true))
                    .as(domain)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static StaticUrlReputationPolicy heuristicPolicy() {
        return new StaticUrlReputationPolicy(
                new StaticUrlReputationPolicy.Config(Set.of(), List.of(), Set.of(), List.of(), true, 8.0d, true));
    }
}
