package icu.funkye.clever.ratelimit;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.McpPreRequestContext;

import java.time.Duration;

/** Environment-backed built-in MCP rate-limit policy. */
public record RateLimitSettings(boolean enabled, int requests, Duration window, RateLimitScope scope) {
    private static final int MAX_REQUESTS = 10_000_000;
    private static final Duration MAX_WINDOW = Duration.ofDays(1);

    public RateLimitSettings {
        if (requests < 1 || requests > MAX_REQUESTS) {
            throw new IllegalArgumentException("MCP rate-limit requests must be between 1 and " + MAX_REQUESTS);
        }
        if (window == null
                || window.isZero()
                || window.isNegative()
                || window.compareTo(MAX_WINDOW) > 0
                || window.toSeconds() < 1) {
            throw new IllegalArgumentException("MCP rate-limit window must be between 1 second and 1 day");
        }
        if (scope == null) throw new IllegalArgumentException("MCP rate-limit scope is required");
    }

    public static RateLimitSettings fromSystem() {
        boolean enabled = bool("CLEVER_MCP_RATE_LIMIT_ENABLED", false);
        int requests = integer("CLEVER_MCP_RATE_LIMIT_REQUESTS", 600);
        long windowSeconds = longValue("CLEVER_MCP_RATE_LIMIT_WINDOW_SECONDS", 60L);
        RateLimitScope scope =
                RateLimitScope.parse(icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_MCP_RATE_LIMIT_SCOPE"));
        return new RateLimitSettings(enabled, requests, Duration.ofSeconds(windowSeconds), scope);
    }

    public String policyId() {
        String material = "mcp-rate-limit-v1|" + requests + '|' + window.toSeconds() + '|' + scope.wireName();
        return "mcp-" + StableKeyHash.sha256(material).substring(0, 32);
    }

    public String scopeHash(McpPreRequestContext context) {
        return StableKeyHash.sha256(scope.key(context));
    }

    private static boolean bool(String name, boolean fallback) {
        return parseBooleanSetting(name, icu.funkye.clever.config.RuntimeSettings.getenv(name), fallback);
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static int integer(String name, int fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/ratelimit/RateLimitSettings.java:61", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static long longValue(String name, long fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/ratelimit/RateLimitSettings.java:73", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }
}
