package icu.funkye.clever.llm;

import java.util.Map;

/** Token-window settlement only. Never change recorded usage, request limits or financial holds. */
public enum LlmEstimatedQuota {
    CHARGE,
    EXCLUDE;

    static LlmEstimatedQuota from(Map<String, String> settings) {
        return "true".equals(settings.get("CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE")) ? EXCLUDE : CHARGE;
    }

    public boolean excludes(LlmUsageStore.Counts counts) {
        return this == EXCLUDE && counts != null && counts.estimated() && counts.total() >= 0;
    }

    /** Negative means unknown. Such a receipt cannot refund an admission reservation. */
    long tokens(LlmUsageStore.Counts counts) {
        if (counts == null) return -1;
        return excludes(counts) ? 0 : counts.total();
    }

    /** A metered attempt reserves one token. Unknown usage keeps that provisional unit. */
    public long delta(LlmUsageStore.Counts counts) {
        long total = tokens(counts);
        return total < 0 ? 0 : total - 1;
    }
}
