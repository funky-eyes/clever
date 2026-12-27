package icu.funkye.clever.llm;

import java.sql.SQLException;

/** Shared runtime state for an effective model target, without credentials or caller data. */
public interface LlmHealthStore {
    record Target(String modelId, long modelVersion, String providerId, long providerVersion, LlmHealthPolicy policy) {}

    enum Phase {
        HEALTHY,
        COOLDOWN,
        RECOVERY_DUE,
        RECOVERING,
        UNHEALTHY;

        public boolean blocked() {
            return this == COOLDOWN || this == RECOVERING || this == UNHEALTHY;
        }

        public static Phase from(long now, long cooldownUntil, long recoveryUntil) {
            if (cooldownUntil == 0) return HEALTHY;
            if (cooldownUntil > now) return COOLDOWN;
            return recoveryUntil > now ? RECOVERING : RECOVERY_DUE;
        }
    }

    record BackgroundStatus(Integer statusCode, long checkedAt) {}

    record Status(String providerId, Phase phase, BackgroundStatus background) {
        public Status(String providerId, Phase phase) {
            this(providerId, phase, null);
        }
    }

    /** Remaining time at observation. Zero means there is no reliable retry hint. */
    record Candidate(Target target, Phase phase, BackgroundStatus background, long retryAfterMillis) {
        public Candidate(Target target, Phase phase) {
            this(target, phase, null);
        }

        public Candidate(Target target, Phase phase, BackgroundStatus background) {
            this(target, phase, background, 0);
        }

        public static long retryAfter(
                long now,
                long cooldownUntil,
                long recoveryUntil,
                long unhealthyUntil,
                long probeDue,
                long probeLeaseUntil) {
            long until = Math.max(cooldownUntil, recoveryUntil);
            if (unhealthyUntil > now) {
                // An overdue or in-flight probe can change the result at any moment.
                if (probeDue <= now || probeLeaseUntil > now) return 0;
                until = Math.max(until, Math.min(unhealthyUntil, probeDue));
            }
            return Math.max(0, until - now);
        }
    }

    record BackgroundPermit(Target target, String leaseId) {}

    enum BackgroundOutcome {
        SUCCESS,
        FAILURE,
        IGNORED,
        SKIPPED
    }

    record Permit(Target target, long generation, String recoveryId) {}

    enum Outcome {
        SUCCESS,
        FAILURE,
        NEUTRAL
    }

    /** Returns null when this target is unavailable. Only one attempt can acquire an expired cooldown. */
    Permit acquire(Target target, long leaseMillis) throws SQLException;

    void observe(Permit permit, Outcome outcome) throws SQLException;

    /** Older implementations retain fixed cooldowns when a provider supplies a hint. */
    default void observe(Permit permit, Outcome outcome, long retryAfterMs) throws SQLException {
        observe(permit, outcome);
    }

    default BackgroundPermit claimBackground(Target target) throws SQLException {
        return null;
    }

    default boolean backgroundLeaseCurrent(BackgroundPermit permit) throws SQLException {
        return false;
    }

    default void observeBackground(BackgroundPermit permit, BackgroundOutcome outcome, Integer status)
            throws SQLException {}
}
