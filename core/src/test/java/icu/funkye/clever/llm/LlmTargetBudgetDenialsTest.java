package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import static icu.funkye.clever.llm.LlmSpendStore.Period.DAY;
import static icu.funkye.clever.llm.LlmSpendStore.Period.MONTH;
import static icu.funkye.clever.llm.LlmSpendStore.Period.WEEK;
import static org.assertj.core.api.Assertions.assertThat;

class LlmTargetBudgetDenialsTest {
    private static LlmSpendStore.Exceeded denial(LlmSpendStore.Period period) {
        return LlmSpendStore.Exceeded.conditional(1, period, 1000, true);
    }

    @Test
    void reorderedRefusalsReportTheFirstConfiguredCandidate() {
        var denials = new LlmTargetBudgetDenials();
        // Weighted round robin may start at any candidate: backup, primary, then last.
        assertThat(denials.report(1, denial(WEEK), false, false, 1, 3).period()).isEqualTo(WEEK);
        var primary = denial(DAY);
        assertThat(denials.report(0, primary, false, false, 1, 3)).isSameAs(primary);
        // The last candidate's refusal must not replace or be merged with the primary's.
        assertThat(denials.report(2, denial(MONTH), true, false, 1, 3))
                .isSameAs(primary)
                .extracting(LlmSpendStore.Exceeded::period, LlmSpendStore.Exceeded::resetsAtMs)
                .containsExactly(DAY, 1000L);
    }

    @Test
    void partialRefusalKeepsTheLastRealError() {
        var denials = new LlmTargetBudgetDenials();
        // One candidate was skipped for health, so two refusals out of three examined candidates.
        assertThat(denials.report(1, denial(WEEK), false, false, 1, 3).period()).isEqualTo(WEEK);
        assertThat(denials.report(2, denial(MONTH), true, false, 1, 3).period()).isEqualTo(MONTH);
    }

    @Test
    void anUpstreamAttemptOrABoundRequestKeepsTheLastRealError() {
        var denials = new LlmTargetBudgetDenials();
        assertThat(denials.report(1, denial(WEEK), false, false, 1, 2).period()).isEqualTo(WEEK);
        // The primary already reached its upstream, and the remaining candidates are budget refused.
        assertThat(denials.report(2, denial(MONTH), true, false, 2, 2).period()).isEqualTo(MONTH);
        var bound = new LlmTargetBudgetDenials();
        assertThat(bound.report(0, denial(WEEK), false, true, 1, 2).period()).isEqualTo(WEEK);
        assertThat(bound.report(1, denial(MONTH), true, true, 1, 2).period()).isEqualTo(MONTH);
    }

    @Test
    void aSingleCandidateReportsItsOwnRefusal() {
        assertThat(new LlmTargetBudgetDenials()
                        .report(0, denial(DAY), true, false, 1, 1)
                        .period())
                .isEqualTo(DAY);
    }
}
