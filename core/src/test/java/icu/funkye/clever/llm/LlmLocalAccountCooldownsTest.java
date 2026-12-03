package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class LlmLocalAccountCooldownsTest {
    @Test
    void cooldownIsImmediateIsolatedExpiresAndCannotCrossSnapshotRotation() {
        var now = new AtomicLong();
        var cooldowns = new LlmLocalAccountCooldowns(now::get);
        var snapshot = new Object();
        var route = new LlmRegistry.Route(
                "team", "alias", "model", 1, "provider", 4, "https://example.invalid/v1", 0, "openai");
        var primary = new LlmProviderAccountStore.Selection("primary", 4, true, 0);
        var secondary = new LlmProviderAccountStore.Selection("secondary", 2, false, 0);
        var plan = new LlmProviderAccountStore.Plan(true, List.of(primary, secondary));
        cooldowns.limited(snapshot, route, primary, 2000);
        var selected = cooldowns.apply(snapshot, route, plan);
        assertThat(selected.choices().getFirst().cooldownRemainingMillis()).isGreaterThanOrEqualTo(2000);
        assertThat(selected.choices().getLast().cooldownRemainingMillis()).isZero();
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(2000));
        assertThat(cooldowns.apply(snapshot, route, plan).choices().getFirst().cooldownRemainingMillis())
                .isZero();
        cooldowns.limited(snapshot, route, primary, 2000);
        assertThat(cooldowns
                        .apply(new Object(), route, plan)
                        .choices()
                        .getFirst()
                        .cooldownRemainingMillis())
                .isZero();
    }
}
