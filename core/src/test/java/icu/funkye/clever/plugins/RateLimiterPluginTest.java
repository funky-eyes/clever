package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.plugins.builtin.RateLimiterPlugin;
import icu.funkye.clever.ratelimit.RateLimitAlgorithm;
import icu.funkye.clever.ratelimit.RateLimitResult;
import icu.funkye.clever.ratelimit.RateLimitStore;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterPluginTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void distributedCompatibilityBackendCarriesRateBurstAndAlgorithm() throws Exception {
        AtomicReference<Call> seen = new AtomicReference<>();
        RateLimitStore store = new RateLimitStore() {
            @Override
            public RateLimitResult acquire(String p, String s, long ws, long r, int l) {
                return new RateLimitResult(true, l - 1L, r);
            }

            @Override
            public RateLimitResult acquire(
                    String p, String s, long now, int limit, long period, int burst, RateLimitAlgorithm algorithm) {
                seen.set(new Call(limit, period, burst, algorithm));
                return new RateLimitResult(true, burst - 1L, Math.floorDiv(now, 1000L) + 1L);
            }

            @Override
            public int deleteExpired(long now) {
                return 0;
            }
        };
        RateLimiterPlugin plugin = new RateLimiterPlugin(store);
        JsonNode config = JSON.readTree(
                """
                {"by_user":"2/s","burst":4,"algorithm":"token_bucket","backend":"redis","fail_mode":"closed"}
                """);

        PluginDecision decision = plugin.onToolPreInvoke(context("payments.charge"), config);

        assertThat(decision.allowed()).isTrue();
        assertThat(seen.get()).isEqualTo(new Call(2, 1_000L, 4, RateLimitAlgorithm.TOKEN_BUCKET));
    }

    @Test
    void toolQuotaOnlyAppliesToMatchingToolAndConfigIsValidated() throws Exception {
        RateLimitStore deny = new RateLimitStore() {
            @Override
            public RateLimitResult acquire(String p, String s, long ws, long r, int l) {
                return new RateLimitResult(false, 0, r);
            }

            @Override
            public RateLimitResult acquire(
                    String p, String s, long now, int limit, long period, int burst, RateLimitAlgorithm algorithm) {
                return new RateLimitResult(false, 0, Math.floorDiv(now, 1000L) + 1L);
            }

            @Override
            public int deleteExpired(long now) {
                return 0;
            }
        };
        RateLimiterPlugin plugin = new RateLimiterPlugin(deny);
        JsonNode config = JSON.readTree(
                """
                {"by_tool":{"payments.charge":"10/m"},"backend":"redis"}
                """);

        assertThat(plugin.onToolPreInvoke(context("other.tool"), config).allowed())
                .isTrue();
        assertThat(plugin.onToolPreInvoke(context("payments.charge"), config).allowed())
                .isFalse();
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"by_user\":\"0/m\"}")))
                .isNotEmpty();
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"algorithm\":\"bogus\"}")))
                .isNotEmpty();
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"burst\":4,\"by_user\":\"2/s\"}")))
                .isEmpty();
    }

    @Test
    void openAndClosedFailureModesNeverLeakBackendExceptionText() throws Exception {
        RateLimitStore broken = new RateLimitStore() {
            @Override
            public RateLimitResult acquire(String p, String s, long ws, long r, int l) {
                throw new IllegalStateException("jdbc:secret-password");
            }

            @Override
            public RateLimitResult acquire(
                    String p, String s, long now, int limit, long period, int burst, RateLimitAlgorithm algorithm) {
                throw new IllegalStateException("jdbc:secret-password");
            }

            @Override
            public int deleteExpired(long now) {
                return 0;
            }
        };
        RateLimiterPlugin plugin = new RateLimiterPlugin(broken);

        assertThat(plugin.onToolPreInvoke(
                                context("echo"),
                                JSON.readTree("{\"by_user\":\"1/s\",\"backend\":\"redis\",\"fail_mode\":\"open\"}"))
                        .allowed())
                .isTrue();
        PluginDecision closed = plugin.onToolPreInvoke(
                context("echo"), JSON.readTree("{\"by_user\":\"1/s\",\"backend\":\"redis\",\"fail_mode\":\"closed\"}"));
        assertThat(closed.allowed()).isFalse();
        assertThat(closed.reason()).doesNotContain("jdbc", "password").isEqualTo("Rate limiter backend unavailable");
    }

    private static ToolPreInvokeContext context(String tool) {
        return new ToolPreInvokeContext(
                tool,
                JSON.createObjectNode(),
                "user-1",
                "session",
                Set.of("tools.execute"),
                Set.of("finance"),
                "server-finance",
                "model",
                "finance");
    }

    private record Call(int limit, long period, int burst, RateLimitAlgorithm algorithm) {}
}
