package icu.funkye.clever.auth;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Bounded interactive-login brute-force and timing protections. */
public record LoginProtectionSettings(int maxFailedAttempts, Duration lockout, Duration minimumFailureDuration) {

    public LoginProtectionSettings {
        Objects.requireNonNull(lockout, "lockout");
        Objects.requireNonNull(minimumFailureDuration, "minimumFailureDuration");
        if (maxFailedAttempts < 1 || maxFailedAttempts > 100) {
            throw new IllegalArgumentException("Login max failed attempts must be between 1 and 100");
        }
        if (lockout.compareTo(Duration.ofSeconds(1)) < 0 || lockout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Login lockout must be between 1 second and 1 day");
        }
        if (minimumFailureDuration.isNegative() || minimumFailureDuration.compareTo(Duration.ofSeconds(5)) > 0) {
            throw new IllegalArgumentException("Login minimum failure duration must be between 0 and 5 seconds");
        }
    }

    public static LoginProtectionSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static LoginProtectionSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        int attempts = integer(env, "CLEVER_LOGIN_MAX_FAILED_ATTEMPTS", 10);
        long lockoutSeconds = longValue(env, "CLEVER_LOGIN_LOCKOUT_SECONDS", 60);
        long minimumMillis = longValue(env, "CLEVER_LOGIN_FAILURE_MIN_RESPONSE_MS", 250);
        return new LoginProtectionSettings(
                attempts, Duration.ofSeconds(lockoutSeconds), Duration.ofMillis(minimumMillis));
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String raw = nonBlank(env.get(name));
        if (raw == null) return fallback;
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/LoginProtectionSettings.java:42", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static long longValue(Map<String, String> env, String name, long fallback) {
        String raw = nonBlank(env.get(name));
        if (raw == null) return fallback;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/LoginProtectionSettings.java:54", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
