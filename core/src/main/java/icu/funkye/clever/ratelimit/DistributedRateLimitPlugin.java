package icu.funkye.clever.ratelimit;

import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Built-in exact JDBC-backed fixed-window limiter shared by every Clever replica. */
public final class DistributedRateLimitPlugin implements CleverPlugin {
    private static final Logger LOG = LoggerFactory.getLogger(DistributedRateLimitPlugin.class);
    private final RateLimitSettings settings;
    private final RateLimitStore store;
    private final LongSupplier epochSeconds;
    private final AtomicLong nextCleanupAt = new AtomicLong();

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
        return "Exact JDBC-backed multi-replica MCP fixed-window rate limit";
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
        return Set.of("rate-limit", "policy", "distributed");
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
        long windowStart = Math.floorDiv(now, windowSeconds) * windowSeconds;
        long resetAt = Math.addExact(windowStart, windowSeconds);
        RateLimitResult result;
        try {
            result = store.acquire(
                    settings.policyId(), settings.scopeHash(context), windowStart, resetAt, settings.requests());
        } catch (Exception e) {
            throw new IllegalStateException("MCP rate-limit store unavailable", e);
        }
        cleanupBestEffort(now, windowSeconds);
        if (result.allowed()) return PluginDecision.allow(null);
        long retryAfter = Math.max(1, result.resetAtEpochSecond() - now);
        return PluginDecision.deny("MCP rate limit exceeded; retry after " + retryAfter + " seconds");
    }

    private void cleanupBestEffort(long now, long windowSeconds) {
        long interval = Math.max(60L, windowSeconds);
        long current = nextCleanupAt.get();
        if (current > now || !nextCleanupAt.compareAndSet(current, Math.addExact(now, interval))) return;
        try {
            store.deleteExpired(now);
        } catch (Exception e) {
            // Counter retention is not part of admission correctness; acquisition failures remain fail-closed.
            LOG.warn("Unable to clean expired MCP rate-limit windows");
        }
    }
}
