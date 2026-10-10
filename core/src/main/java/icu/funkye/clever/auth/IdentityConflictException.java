package icu.funkye.clever.auth;

/** Management mutation conflicts with a persisted identity or authorization invariant. */
public final class IdentityConflictException extends RuntimeException {
    public IdentityConflictException(String message) {
        super(message);
    }
}
