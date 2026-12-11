package icu.funkye.clever.auth;

/** Durable, multi-replica login failure and lockout state. Unknown logins must never be persisted here. */
public interface LoginProtectionStore {
    boolean isLocked(String userId, long nowEpochMillis) throws Exception;

    LoginFailure recordFailure(String userId, long nowEpochMillis, int maxFailedAttempts, long lockoutMillis)
            throws Exception;

    /**
     * Atomically accepts a successful password verification only when the account is not currently locked,
     * then clears prior failures. This fences a correct login racing with a threshold-crossing failure.
     */
    boolean acceptSuccess(String userId, long nowEpochMillis) throws Exception;

    enum SuccessDecision {
        ACCEPTED,
        LOCKED,
        REJECTED
    }

    /** Only report LOCKED when the atomic success fence establishes an active lock. */
    default SuccessDecision acceptSuccessDecision(String userId, long nowEpochMillis) throws Exception {
        return acceptSuccess(userId, nowEpochMillis) ? SuccessDecision.ACCEPTED : SuccessDecision.REJECTED;
    }

    record LoginFailure(int failedCount, long lockedUntilEpochMillis) {
        public LoginFailure {
            if (failedCount < 0 || lockedUntilEpochMillis < 0) {
                throw new IllegalArgumentException("login failure state must be non-negative");
            }
        }

        public boolean locked(long nowEpochMillis) {
            return lockedUntilEpochMillis > nowEpochMillis;
        }
    }
}
