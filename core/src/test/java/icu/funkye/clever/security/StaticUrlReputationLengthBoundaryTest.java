package icu.funkye.clever.security;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class StaticUrlReputationLengthBoundaryTest {
    private static final int MAX_URL_CODEPOINTS = 16_384;

    @Test
    void urlAtLimitStillRunsBlockedPatterns() {
        StaticUrlReputationPolicy policy = blockedPatternPolicy();
        String prefix = "https://safe.example/";
        String suffix = "/crypto";
        String url = prefix + "a".repeat(MAX_URL_CODEPOINTS - prefix.length() - suffix.length()) + suffix;

        assertThat(url.codePointCount(0, url.length())).isEqualTo(MAX_URL_CODEPOINTS);
        assertThat(policy.evaluate(url).category()).isEqualTo(StaticUrlReputationPolicy.Category.BLOCKED_PATTERN);
    }

    @Test
    void oversizedUrlCannotBypassBlockedPatterns() {
        StaticUrlReputationPolicy policy = blockedPatternPolicy();
        String prefix = "https://safe.example/";
        String suffix = "/crypto";
        String url = prefix + "a".repeat(MAX_URL_CODEPOINTS - prefix.length() - suffix.length() + 1) + suffix;

        assertThat(url.codePointCount(0, url.length())).isEqualTo(MAX_URL_CODEPOINTS + 1);
        assertThat(policy.evaluate(url).category()).isEqualTo(StaticUrlReputationPolicy.Category.MALFORMED_URL);
    }

    private static StaticUrlReputationPolicy blockedPatternPolicy() {
        return new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                Set.of(), List.of(), Set.of(), List.of("crypto"), false, 3.65d, false));
    }
}
