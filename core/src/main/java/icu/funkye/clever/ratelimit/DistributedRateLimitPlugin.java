package icu.funkye.clever.ratelimit;

import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;

import java.time.Instant;
import java.util.Set;
import java.util.function.LongSupplier;

/** Built-in per-replica MCP token-bucket limiter. */
public final class DistributedRateLimitPlugin implements CleverPlugin {
    private final RateLimitSettings settings;
    private final RateLimitStore store;
    private final LongSupplier epochSeconds;

    public DistributedRateLimitPlugin(RateLimitSettings settings, RateLimitStore store) {
        this(settings, store, () -> Instant.now().getEpochSecond());
    }

    DistributedRateLimitPlugin(RateLimitSettings settings, RateLimitStore store, LongSupplier epochSeconds) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.epochSeconds = java.util.Objects.requireNonNull(epochSeconds, "epochSeconds");
    }

    @Override
    public String name() {
        return "builtin-mcp-rate-limit";
    }

    @Override
    public String kind() {
        return "builtin.rate_limit";
    }

    @Override
    public String description() {
        return "Per-replica MCP token-bucket rate limit";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.MCP_PRE_REQUEST);
    }

    @Override
    public Set<String> tags() {
        return Set.of("rate-limit", "policy", "replica-local");
    }

    @Override
    public PluginMode mode() {
        return settings.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 10;
    }

    @Override
    public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
        if (!settings.enabled()) return PluginDecision.allow(null);
        long now = epochSeconds.getAsLong();
        if (now <= 0) throw new IllegalStateException("MCP rate-limit clock is invalid");
        long windowSeconds = settings.window().toSeconds();
        RateLimitResult result;
        try {
            result = store.acquire(
                    settings.policyId(),
                    settings.scopeHash(context),
                    Math.multiplyExact(now, 1_000L),
                    settings.requests(),
                    Math.multiplyExact(windowSeconds, 1_000L),
                    settings.requests(),
                    RateLimitAlgorithm.TOKEN_BUCKET);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/ratelimit/DistributedRateLimitPlugin.java:85", e);
            throw new IllegalStateException("MCP rate-limit store unavailable", e);
        }
        if (result.allowed()) return PluginDecision.allow(null);
        long retryAfter = Math.max(1, result.resetAtEpochSecond() - now);
        return PluginDecision.rateLimit("MCP rate limit exceeded; retry after " + retryAfter + " seconds");
    }
}
