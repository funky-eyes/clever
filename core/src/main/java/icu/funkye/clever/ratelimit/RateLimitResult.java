package icu.funkye.clever.ratelimit;

/** Exact distributed fixed-window acquisition result. */
public record RateLimitResult(boolean allowed, long remaining, long resetAtEpochSecond) {
    public RateLimitResult {
        if (remaining < 0) throw new IllegalArgumentException("rate-limit remaining must be >= 0");
        if (resetAtEpochSecond <= 0) throw new IllegalArgumentException("rate-limit reset time must be positive");
    }
}
