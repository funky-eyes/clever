package icu.funkye.clever.auth;

import java.util.Locale;

/** Distinguishes ordinary bearer credentials from second-factor agent credentials. */
public enum ApiTokenPurpose {
    USER,
    AGENT;

    public static ApiTokenPurpose parse(String value) {
        if (value == null || value.isBlank()) return USER;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "user" -> USER;
            case "agent" -> AGENT;
            default -> throw new IllegalArgumentException("purpose must be user or agent");
        };
    }

    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
