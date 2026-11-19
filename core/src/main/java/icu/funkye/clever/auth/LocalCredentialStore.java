package icu.funkye.clever.auth;

/**
 * Atomic authority for local-password mutation and the session fence coupled to that credential.
 * Implementations must serialize against session publication for the same user across Clever replicas.
 */
public interface LocalCredentialStore {
    /**
     * Changes the password only if the user still has the exact version/hash that was verified by the caller,
     * increments the user version, revokes all current local sessions, and clears login failures atomically.
     * Returns false when the verified credential snapshot became stale before commit.
     */
    boolean changePasswordAndRevokeSessions(
            String userId,
            long expectedUserVersion,
            String expectedPasswordHash,
            String newPasswordHash,
            long updatedAtEpochMillis,
            long revokedAtEpochSeconds)
            throws Exception;
}
