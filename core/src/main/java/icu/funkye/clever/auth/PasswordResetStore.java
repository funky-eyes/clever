package icu.funkye.clever.auth;

/** Durable authority for password-reset throttling, one-time tokens, and atomic credential recovery. */
public interface PasswordResetStore {
    /**
     * Atomically consumes one rate-limit slot and, for a currently valid local user snapshot, creates a one-time
     * reset token. identifierHash and tokenHash are SHA-256 hex fingerprints; raw email/token material is never stored.
     */
    IssueResult issue(
            String identifierHash,
            String userId,
            long userVersion,
            String tokenHash,
            long nowEpochMillis,
            long expiresAtEpochMillis,
            int rateLimit,
            long rateWindowMillis)
            throws Exception;

    Inspection inspect(String tokenHash, long nowEpochMillis) throws Exception;

    /**
     * Atomically consumes the token, rotates the credential, bumps user version, optionally revokes all active
     * sessions, clears login failures, and invalidates every other outstanding reset token for the user.
     */
    Completion complete(
            String tokenHash,
            String newPasswordHash,
            long nowEpochMillis,
            long revokedAtEpochSeconds,
            boolean invalidateSessions)
            throws Exception;

    record IssueResult(boolean allowed, boolean tokenIssued, long retryAfterMillis) {
        public IssueResult {
            if (retryAfterMillis < 0) throw new IllegalArgumentException("retryAfterMillis must be non-negative");
            if (!allowed && tokenIssued)
                throw new IllegalArgumentException("rate-limited request cannot issue a token");
        }
    }

    enum TokenState {
        VALID,
        INVALID,
        EXPIRED,
        USED,
        STALE
    }

    record Inspection(TokenState state, long expiresAtEpochMillis) {
        public Inspection {
            if (state == null) throw new IllegalArgumentException("state is required");
            if (expiresAtEpochMillis < 0)
                throw new IllegalArgumentException("expiresAtEpochMillis must be non-negative");
        }

        public boolean valid() {
            return state == TokenState.VALID;
        }
    }

    enum Completion {
        COMPLETED,
        INVALID,
        EXPIRED,
        USED,
        STALE
    }
}
