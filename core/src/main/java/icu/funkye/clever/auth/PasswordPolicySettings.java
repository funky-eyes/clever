package icu.funkye.clever.auth;

import java.util.Map;
import java.util.Objects;

/** Configurable local-password strength policy. Defaults preserve Clever's existing 12-character contract. */
public record PasswordPolicySettings(
        int minLength,
        int maxLength,
        boolean requireUppercase,
        boolean requireLowercase,
        boolean requireNumbers,
        boolean requireSpecial) {
    private static final int MIN_ALLOWED = 8;
    private static final int MAX_ALLOWED = PasswordHasher.MAX_KDF_PASSWORD_CODE_POINTS;

    public PasswordPolicySettings {
        if (minLength < MIN_ALLOWED || minLength > 256) {
            throw new IllegalArgumentException("Password minimum length must be between 8 and 256");
        }
        if (maxLength < minLength || maxLength > MAX_ALLOWED) {
            throw new IllegalArgumentException("Password maximum length must be between minimum length and 4096");
        }
    }

    public static PasswordPolicySettings defaults() {
        return new PasswordPolicySettings(12, 1024, false, false, false, false);
    }

    public static PasswordPolicySettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static PasswordPolicySettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        PasswordPolicySettings defaults = defaults();
        return new PasswordPolicySettings(
                integer(env, "CLEVER_PASSWORD_MIN_LENGTH", defaults.minLength()),
                integer(env, "CLEVER_PASSWORD_MAX_LENGTH", defaults.maxLength()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_UPPERCASE", defaults.requireUppercase()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_LOWERCASE", defaults.requireLowercase()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_NUMBERS", defaults.requireNumbers()),
                bool(env, "CLEVER_PASSWORD_REQUIRE_SPECIAL", defaults.requireSpecial()));
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordPolicySettings.java:51", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static boolean bool(Map<String, String> env, String name, boolean fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
