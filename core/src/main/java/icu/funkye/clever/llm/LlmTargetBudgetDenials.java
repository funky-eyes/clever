package icu.funkye.clever.llm;

/**
 * Chooses the budget denial to report when every candidate was refused by its own target budget before any
 * upstream attempt. Weighted strategies reorder the candidates, so the last refusal examined depends on where
 * the order started. This keeps the refusal of the first candidate in configured order instead.
 */
final class LlmTargetBudgetDenials {
    private int refused;
    private int leading = Integer.MAX_VALUE;
    private LlmSpendStore.Exceeded first;

    /**
     * Returns the exception to throw for a target-only {@code denial} of the candidate at configured
     * {@code priority}. That is the denial itself, unless {@code last} is the final candidate and all
     * {@code examined} candidates were refused before any upstream attempt of an unbound request; then it is
     * the refusal of the first candidate in configured order.
     */
    LlmSpendStore.Exceeded report(
            int priority, LlmSpendStore.Exceeded denial, boolean last, boolean bound, int attempt, int examined) {
        refused++;
        if (priority < leading) {
            leading = priority;
            first = denial;
        }
        // A skipped candidate (health, quota, account) or an upstream attempt keeps the real last error.
        return last && !bound && attempt == 1 && refused == examined ? first : denial;
    }
}
