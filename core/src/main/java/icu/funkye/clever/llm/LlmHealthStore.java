package icu.funkye.clever.llm;

import java.sql.SQLException;

/** Shared runtime state for an effective model target, without credentials or caller data. */
public interface LlmHealthStore {
    record Target(String modelId, long modelVersion, String providerId, long providerVersion, LlmHealthPolicy policy) {}

    enum Phase {
        HEALTHY,
        COOLDOWN,
        RECOVERY_DUE,
        RECOVERING;

        public boolean blocked() {
            return this == COOLDOWN || this == RECOVERING;
        }

        public static Phase from(long now, long cooldownUntil, long recoveryUntil) {
            if (cooldownUntil == 0) return HEALTHY;
            if (cooldownUntil > now) return COOLDOWN;
            return recoveryUntil > now ? RECOVERING : RECOVERY_DUE;
        }
    }

    record Status(String providerId, Phase phase) {}

    record Candidate(Target target, Phase phase) {}

    record Permit(Target target, long generation, String recoveryId) {}

    enum Outcome {
        SUCCESS,
        FAILURE,
        NEUTRAL
    }

    /** Returns null when this target is unavailable. Only one attempt can acquire an expired cooldown. */
    Permit acquire(Target target, long leaseMillis) throws SQLException;

    void observe(Permit permit, Outcome outcome) throws SQLException;
}
