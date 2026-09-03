package icu.funkye.clever.ratelimit;

import java.util.Locale;

/** Algorithms exposed by the ContextForge-compatible RateLimiterPlugin. */
public enum RateLimitAlgorithm {
    FIXED_WINDOW("fixed_window"),
    SLIDING_WINDOW("sliding_window"),
    TOKEN_BUCKET("token_bucket");

    private final String wireName;

    RateLimitAlgorithm(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static RateLimitAlgorithm parse(String value) {
        if (value == null || value.isBlank()) return FIXED_WINDOW;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (RateLimitAlgorithm algorithm : values()) {
            if (algorithm.wireName.equals(normalized)) return algorithm;
        }
        throw new IllegalArgumentException("algorithm must be fixed_window, sliding_window, or token_bucket");
    }
}
