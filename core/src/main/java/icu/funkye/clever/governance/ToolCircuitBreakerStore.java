package icu.funkye.clever.governance;

/** Per-tool circuit breaker state; sharing depends on the selected implementation. */
public interface ToolCircuitBreakerStore {
    record Policy(
            double errorRateThreshold,
            int windowSeconds,
            int minCalls,
            int consecutiveFailureThreshold,
            int cooldownSeconds) {
        public Policy {
            if (!Double.isFinite(errorRateThreshold) || errorRateThreshold < 0.0 || errorRateThreshold > 1.0)
                throw new IllegalArgumentException("error_rate_threshold must be between 0 and 1");
            if (windowSeconds < 1 || windowSeconds > 86_400)
                throw new IllegalArgumentException("window_seconds must be between 1 and 86400");
            if (minCalls < 1 || minCalls > 1_000_000)
                throw new IllegalArgumentException("min_calls must be between 1 and 1000000");
            if (consecutiveFailureThreshold < 1 || consecutiveFailureThreshold > 1_000_000)
                throw new IllegalArgumentException("consecutive_failure_threshold must be between 1 and 1000000");
            if (cooldownSeconds < 1 || cooldownSeconds > 86_400)
                throw new IllegalArgumentException("cooldown_seconds must be between 1 and 86400");
        }
    }

    enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    record Permit(boolean allowed, State state, long retryAtEpochMillis) {}

    record Snapshot(
            State state,
            int callsInWindow,
            int failuresInWindow,
            int consecutiveFailures,
            long openUntilEpochMillis,
            long probeStartedAtEpochMillis) {}

    Permit acquire(String scopeKey, Policy policy, long nowEpochMillis) throws Exception;

    Snapshot record(String scopeKey, Policy policy, long nowEpochMillis, boolean success) throws Exception;

    Snapshot snapshot(String scopeKey, Policy policy, long nowEpochMillis) throws Exception;
}
