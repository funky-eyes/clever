package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LlmUsageAttributionTest {
    private static final String USER = "a".repeat(64);
    private static final String ISSUER = "b".repeat(64);
    private static final String RULE = "c".repeat(64);

    @Test
    void acceptsOnlyPseudonymousKeysAndRejectsRulesWithoutAnIssuer() {
        assertThat(new LlmUsageAttribution(USER, null, null).issuerKey()).isNull();
        assertThat(new LlmUsageAttribution(USER, ISSUER, null).mappingKey()).isNull();
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmUsageAttribution(null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmUsageAttribution("person", null, null));
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmUsageAttribution(USER, "A".repeat(64), null));
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmUsageAttribution(USER, null, RULE));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmUsageAttribution(USER, ISSUER, "sensitive-rule"))
                .withMessageNotContaining("sensitive-rule");
    }

    @Test
    void removingAdmissionSnapshotsKeepsOnlyPseudonymousAttributionOnTheRoute() {
        var observation = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 1000, null, true);
        assertThat(observation.attribution()).isNull();
        assertThat(observation.withAttribution(null)).isSameAs(observation);
        var keys = new LlmUsageAttribution(USER, ISSUER, RULE);
        var route = observation.withAttribution(keys).withQuotas(null).withBudgets(null);
        assertThat(route.attribution()).isEqualTo(keys);
        assertThat(route.withAttribution(null)).isEqualTo(observation);
        assertThat(route.toString()).doesNotContain(USER, ISSUER, RULE);
    }
}
