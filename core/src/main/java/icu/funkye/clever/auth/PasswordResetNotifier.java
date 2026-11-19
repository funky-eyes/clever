package icu.funkye.clever.auth;

import java.time.Instant;

/** Delivery boundary for raw password-reset tokens. Implementations must never log token material. */
@FunctionalInterface
public interface PasswordResetNotifier {
    void send(String email, String displayName, String rawToken, Instant expiresAt) throws Exception;

    static PasswordResetNotifier disabled() {
        return (email, displayName, token, expiresAt) -> {};
    }
}
