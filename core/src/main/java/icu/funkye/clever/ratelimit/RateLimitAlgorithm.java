package icu.funkye.clever.ratelimit;

import java.util.Locale;

/** Algorithms exposed by the ContextForge-compatible RateLimiterPlugin. */
public enum RateLimitAlgorithm {
    TOKEN_BUCKET("token_bucket");

    private final String wireName;

    RateLimitAlgorithm(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static RateLimitAlgorithm parse(String value) {
        if (value == null || value.isBlank()) return TOKEN_BUCKET;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (RateLimitAlgorithm algorithm : values()) {
            if (algorithm.wireName.equals(normalized)) return algorithm;
        }
        throw new IllegalArgumentException("algorithm must be token_bucket");
    }
}
