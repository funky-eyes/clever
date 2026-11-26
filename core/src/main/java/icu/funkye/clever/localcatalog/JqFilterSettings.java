package icu.funkye.clever.localcatalog;

import java.time.Duration;
import java.util.Map;

/** Bounded resource settings for isolated jq response filtering. */
public record JqFilterSettings(Duration timeout, int workers, int maxOutputBytes) {
    public JqFilterSettings {
        if (timeout == null
                || timeout.isZero()
                || timeout.isNegative()
                || timeout.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("jq filter timeout must be > 0 and <= 60 seconds");
        }
        if (workers < 0 || workers > 32)
            throw new IllegalArgumentException("jq filter workers must be between 0 and 32; 0 disables the limit");
        if (maxOutputBytes < 1024 || maxOutputBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("jq filter max output bytes must be between 1 KiB and 64 MiB");
        }
    }

    public static JqFilterSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static JqFilterSettings from(Map<String, String> env) {
        long timeoutMs = number(env, "CLEVER_JQ_FILTER_TIMEOUT_MS", 2000);
        int workers = Math.toIntExact(number(env, "CLEVER_JQ_FILTER_WORKERS", 0));
        int maxOutput = Math.toIntExact(number(env, "CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", 4L * 1024 * 1024));
        return new JqFilterSettings(Duration.ofMillis(timeoutMs), workers, maxOutput);
    }

    private static long number(Map<String, String> env, String key, long fallback) {
        String raw = env.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSettings.java:38", e);
            throw new IllegalArgumentException(key + " must be an integer", e);
        }
    }
}
