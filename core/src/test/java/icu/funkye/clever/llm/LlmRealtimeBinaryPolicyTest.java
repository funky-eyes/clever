package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmRealtimeBinaryPolicyTest {
    private static final String TARGET = "team/model@3/provider@0";

    @Test
    void permissionIsBoundToBothRegistrationsAndTheirVersionsWithinOneTeam() {
        var original = route("team", "model", 3, "provider", 0);
        assertThat(LlmRealtimeBinaryPolicy.parse(null).allows(original)).isFalse();
        assertThat(LlmRealtimeBinaryPolicy.parse("  ").allows(original)).isFalse();
        var policy = LlmRealtimeBinaryPolicy.parse(TARGET + ",@platform/m-1@0/p_2@17");
        assertThat(policy.allows(original)).isTrue();
        assertThat(policy.allows(route("@platform", "m-1", 0, "p_2", 17))).isTrue();
        assertThat(policy.allows(route("other", "model", 3, "provider", 0))).isFalse();
        assertThat(policy.allows(route("team", "alias", 3, "provider", 0))).isFalse();
        assertThat(policy.allows(route("team", "model", 4, "provider", 0))).isFalse();
        assertThat(policy.allows(route("team", "model", 3, "backup", 0))).isFalse();
        assertThat(policy.allows(route("team", "model", 3, "provider", 1))).isFalse();
    }

    @Test
    void acceptsAtMost128ExplicitTargetsAndRejectsTheWholeMalformedListWithoutEchoingIt() {
        var entries =
                IntStream.range(0, 128).mapToObj(i -> "team/m" + i + "@0/p@0").toList();
        String full = String.join(",", entries);
        assertThat(LlmRealtimeBinaryPolicy.parse(full).allows(route("team", "m127", 0, "p", 0)))
                .isTrue();
        for (String value : List.of(
                "*",
                "true",
                "team/*@3/provider@0",
                "team/model/provider",
                "team/model@03/provider@0",
                "team/model@-1/provider@0",
                "team/model@3/provider@9223372036854775808",
                TARGET + ",",
                "," + TARGET,
                TARGET + "," + TARGET,
                full + "," + TARGET,
                TARGET + ",private-secret",
                "x".repeat(32769))) {
            assertThatThrownBy(() -> LlmRealtimeBinaryPolicy.parse(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid CLEVER_LLM_REALTIME_UNINSPECTED_BINARY_TARGETS")
                    .hasNoCause();
        }
    }

    private static LlmRegistry.Route route(
            String team, String model, long version, String provider, long providerVersion) {
        return new LlmRegistry.Route(
                team, "alias", model, version, provider, providerVersion, "https://example.test", 0, "openai");
    }
}
