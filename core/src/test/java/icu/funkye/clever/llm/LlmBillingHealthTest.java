package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;

class LlmBillingHealthTest {
    @Test
    void sustainedFailureBlocksOnlyAffectedTrafficAndRecovers() {
        var now = new AtomicLong(5000);
        var health = new LlmBillingHealth(1000, now::get);
        health.requireVerified();
        health.failed();
        now.addAndGet(999);
        health.failed();
        health.requireVerified();
        now.incrementAndGet();
        assertThatThrownBy(() -> health.requireVerified()).isInstanceOf(LlmBillingHealth.Unverified.class);
        health.delivered();
        health.requireVerified();
    }

    @Test
    void settingsFailFastAndDefaultToSticky() {
        var sticky = LlmBillingHealth.configured(Map.of());
        sticky.failed();
        sticky.requireVerified();
        LlmBillingHealth.configured(Map.of("CLEVER_LLM_BUDGET_FAIL_MODE", "closed"))
                .requireVerified();
        for (String value : List.of("0", "86401", "nonsense"))
            assertThatIllegalArgumentException()
                    .isThrownBy(
                            () -> LlmBillingHealth.configured(Map.of("CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS", value)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> LlmBillingHealth.configured(Map.of("CLEVER_LLM_BUDGET_FAIL_MODE", "other")));
    }
}
