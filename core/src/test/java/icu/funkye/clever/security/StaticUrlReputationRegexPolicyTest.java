package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StaticUrlReputationRegexPolicyTest {
    @Test
    void acceptsUsefulAnchoredVariablePattern() {
        StaticUrlReputationPolicy policy = new StaticUrlReputationPolicy(
                new StaticUrlReputationPolicy.Config(
                        Set.of(), List.of("^https?://.*trusted\\.example/"),
                        Set.of(), List.of(), false, 3.65d, true));

        assertThat(policy.evaluate("http://trusted.example/a").category())
                .isEqualTo(StaticUrlReputationPolicy.Category.ALLOWLIST_PATTERN);
    }

    @Test
    void rejectsCatastrophicAndUnanchoredPatternsAtConfigurationBoundary() {
        for (String pattern : List.of(
                "a*b",
                "^a*a*b$",
                "^a*a*a*a*a*b$",
                "^.*foo.*$",
                "^(a+)+$",
                "^(a|aa)(a|aa)b$")) {
            assertThatThrownBy(() -> new StaticUrlReputationPolicy(
                    new StaticUrlReputationPolicy.Config(
                            Set.of(), List.of(pattern), Set.of(), List.of(), false, 3.65d, true)))
                    .as(pattern)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("unsafe");
        }
    }

    @Test
    void appliesSameRegexPolicyToBlockedPatterns() {
        assertThatThrownBy(() -> new StaticUrlReputationPolicy(
                new StaticUrlReputationPolicy.Config(
                        Set.of(), List.of(), Set.of(), List.of("a*a*a*a*a*b"), false, 3.65d, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsafe");
    }
}
