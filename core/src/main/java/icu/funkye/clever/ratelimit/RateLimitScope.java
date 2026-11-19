package icu.funkye.clever.ratelimit;

import icu.funkye.clever.plugins.McpPreRequestContext;

import java.util.Locale;

/** Stable dimensions available to the built-in distributed MCP rate limiter. */
public enum RateLimitScope {
    GLOBAL("global"),
    USER("user"),
    WORKLOAD("workload"),
    USER_WORKLOAD("user_workload"),
    SERVER("server"),
    WORKLOAD_SERVER("workload_server");

    private final String wireName;

    RateLimitScope(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public String key(McpPreRequestContext context) {
        String user = value(context.subject(), "anonymous");
        String workload = value(context.workloadId(), "none");
        String server = value(context.serverId(), "global");
        return switch (this) {
            case GLOBAL -> "global";
            case USER -> tuple("user", user);
            case WORKLOAD -> tuple("workload", workload);
            case USER_WORKLOAD -> tuple("user", user, "workload", workload);
            case SERVER -> tuple("server", server);
            case WORKLOAD_SERVER -> tuple("workload", workload, "server", server);
        };
    }

    public static RateLimitScope parse(String value) {
        if (value == null || value.isBlank()) return USER_WORKLOAD;
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (RateLimitScope scope : values()) if (scope.wireName.equals(normalized)) return scope;
        throw new IllegalArgumentException("Unknown MCP rate-limit scope: " + value);
    }

    private static String value(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String tuple(String... values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) out.append(value.length()).append(':').append(value);
        return out.toString();
    }
}
