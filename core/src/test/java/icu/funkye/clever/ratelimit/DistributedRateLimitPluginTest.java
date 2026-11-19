package icu.funkye.clever.ratelimit;

import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DistributedRateLimitPluginTest {

    @Test
    void userWorkloadScopeIsStableAndSeparatesWorkloads() {
        RateLimitSettings settings =
                new RateLimitSettings(true, 2, Duration.ofSeconds(60), RateLimitScope.USER_WORKLOAD);
        InMemoryStore store = new InMemoryStore();
        DistributedRateLimitPlugin plugin = new DistributedRateLimitPlugin(settings, store, () -> 125L);
        McpPreRequestContext finance = context("user-1", "workload-finance", "server-1");
        McpPreRequestContext hr = context("user-1", "workload-hr", "server-1");

        assertThat(plugin.mode()).isEqualTo(PluginMode.ENFORCE);
        assertThat(plugin.onMcpPreRequest(finance).allowed()).isTrue();
        assertThat(plugin.onMcpPreRequest(finance).allowed()).isTrue();
        assertThat(plugin.onMcpPreRequest(finance).allowed()).isFalse();
        assertThat(plugin.onMcpPreRequest(finance).reason())
                .isEqualTo("MCP rate limit exceeded; retry after 55 seconds");
        assertThat(plugin.onMcpPreRequest(hr).allowed()).isTrue();

        String financeHash = settings.scopeHash(finance);
        assertThat(financeHash).hasSize(64).matches("[0-9a-f]{64}").doesNotContain("user-1", "workload-finance");
        assertThat(financeHash).isNotEqualTo(settings.scopeHash(hr));
    }

    @Test
    void nextWindowResetsAndCleanupIsBestEffort() {
        RateLimitSettings settings = new RateLimitSettings(true, 1, Duration.ofSeconds(60), RateLimitScope.GLOBAL);
        InMemoryStore store = new InMemoryStore();
        AtomicInteger clock = new AtomicInteger(119);
        DistributedRateLimitPlugin plugin = new DistributedRateLimitPlugin(settings, store, clock::get);
        McpPreRequestContext context = context("user-1", "workload-1", "server-1");

        assertThat(plugin.onMcpPreRequest(context).allowed()).isTrue();
        assertThat(plugin.onMcpPreRequest(context).allowed()).isFalse();
        clock.set(120);
        assertThat(plugin.onMcpPreRequest(context).allowed()).isTrue();
        assertThat(store.cleanupCalls.get()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void disabledPluginDoesNotTouchStoreAndStoreFailureIsFailClosed() {
        RateLimitSettings disabled = new RateLimitSettings(false, 1, Duration.ofSeconds(60), RateLimitScope.USER);
        RateLimitStore exploding = new RateLimitStore() {
            @Override
            public RateLimitResult acquire(String p, String s, long w, long r, int l) {
                throw new AssertionError("disabled plugin must not touch store");
            }

            @Override
            public int deleteExpired(long now) {
                throw new AssertionError("disabled plugin must not clean");
            }
        };
        DistributedRateLimitPlugin disabledPlugin = new DistributedRateLimitPlugin(disabled, exploding, () -> 60L);
        assertThat(disabledPlugin.mode()).isEqualTo(PluginMode.DISABLED);
        assertThat(disabledPlugin.onMcpPreRequest(context("u", null, null)).allowed())
                .isTrue();

        RateLimitSettings enabled = new RateLimitSettings(true, 1, Duration.ofSeconds(60), RateLimitScope.USER);
        RateLimitStore unavailable = new RateLimitStore() {
            @Override
            public RateLimitResult acquire(String p, String s, long w, long r, int l) throws Exception {
                throw new java.sql.SQLException("jdbc password secret");
            }

            @Override
            public int deleteExpired(long now) {
                return 0;
            }
        };
        DistributedRateLimitPlugin plugin = new DistributedRateLimitPlugin(enabled, unavailable, () -> 60L);
        assertThatThrownBy(() -> plugin.onMcpPreRequest(context("u", null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("MCP rate-limit store unavailable")
                .hasMessageNotContaining("password")
                .hasMessageNotContaining("jdbc");
    }

    @Test
    void scopesProduceDifferentKeysForUserWorkloadAndServerDimensions() {
        McpPreRequestContext context = context("user-a", "agent-a", "server-a");
        assertThat(RateLimitScope.USER.key(context)).isNotEqualTo(RateLimitScope.WORKLOAD.key(context));
        assertThat(RateLimitScope.USER_WORKLOAD.key(context)).contains("user-a", "agent-a");
        assertThat(RateLimitScope.WORKLOAD_SERVER.key(context)).contains("agent-a", "server-a");
        assertThat(RateLimitScope.parse("workload-server")).isEqualTo(RateLimitScope.WORKLOAD_SERVER);
    }

    private static McpPreRequestContext context(String user, String workload, String server) {
        return new McpPreRequestContext(
                "tools/call",
                false,
                user,
                "session",
                Set.of("tools.execute"),
                Set.of("finance"),
                server,
                "model",
                workload,
                workload == null ? null : "agent",
                workload);
    }

    private static final class InMemoryStore implements RateLimitStore {
        private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();
        private final AtomicInteger cleanupCalls = new AtomicInteger();

        @Override
        public RateLimitResult acquire(String policyId, String scopeHash, long windowStart, long resetAt, int limit) {
            String key = policyId + ':' + scopeHash + ':' + windowStart;
            AtomicInteger counter = counters.computeIfAbsent(key, ignored -> new AtomicInteger());
            while (true) {
                int current = counter.get();
                if (current >= limit) return new RateLimitResult(false, 0, resetAt);
                if (counter.compareAndSet(current, current + 1)) {
                    return new RateLimitResult(true, limit - current - 1L, resetAt);
                }
            }
        }

        @Override
        public int deleteExpired(long nowEpochSecond) {
            cleanupCalls.incrementAndGet();
            return 0;
        }
    }
}
