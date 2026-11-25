package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.governance.ToolCircuitBreakerStore;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/** ContextForge-compatible per-tool circuit breaker with a supplied state store. */
public final class CircuitBreakerPlugin implements CleverPlugin {
    private final ToolCircuitBreakerStore store;

    public CircuitBreakerPlugin(ToolCircuitBreakerStore store) {
        this.store = java.util.Objects.requireNonNull(store);
    }

    @Override
    public String name() {
        return "CircuitBreaker";
    }

    @Override
    public String description() {
        return "Per-tool rolling-window circuit breaker";
    }

    @Override
    public String author() {
        return "Clever";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_POST_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("resilience", "circuit-breaker");
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 70;
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config.parse(config, null);
            return List.of();
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java:69", invalid);
            return List.of(invalid.getMessage());
        }
    }

    @Override
    public PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode config) {
        Config cfg = Config.parse(config, context.toolName());
        try {
            var permit = store.acquire(scope(context), cfg.policy(), System.currentTimeMillis());
            if (!permit.allowed())
                return PluginDecision.deny(
                        permit.state() == ToolCircuitBreakerStore.State.HALF_OPEN
                                ? "Circuit half-open probe in progress"
                                : "Circuit open");
            return PluginDecision.allow(context.arguments());
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java:87", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java:91", e);
            throw new IllegalStateException("circuit breaker store unavailable", e);
        }
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        Config cfg = Config.parse(config, context.toolName());
        boolean success =
                context.result() == null || !context.result().path("isError").asBoolean(false);
        try {
            store.record(scope(context), cfg.policy(), System.currentTimeMillis(), success);
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java:105", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/CircuitBreakerPlugin.java:109", e);
            throw new IllegalStateException("circuit breaker store unavailable", e);
        }
        return PluginDecision.allow(context.result());
    }

    private static String scope(ToolPreInvokeContext c) {
        return StableKeyHash.composite(c.activeTeamId() == null ? "*" : c.activeTeamId(), c.toolName());
    }

    private static String scope(ToolPostInvokeContext c) {
        return StableKeyHash.composite(c.activeTeamId() == null ? "*" : c.activeTeamId(), c.toolName());
    }

    private record Config(
            double errorRateThreshold,
            int windowSeconds,
            int minCalls,
            int consecutiveFailureThreshold,
            int cooldownSeconds) {
        ToolCircuitBreakerStore.Policy policy() {
            return new ToolCircuitBreakerStore.Policy(
                    errorRateThreshold, windowSeconds, minCalls, consecutiveFailureThreshold, cooldownSeconds);
        }

        static Config parse(JsonNode node, String tool) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            JsonNode effective = node;
            JsonNode overrides = node.get("tool_overrides");
            if (tool != null && overrides != null && overrides.isObject() && overrides.has(tool)) {
                JsonNode override = overrides.get(tool);
                if (!override.isObject()) throw new IllegalArgumentException("tool_overrides values must be objects");
                var merged = ((tools.jackson.databind.node.ObjectNode) node.deepCopy());
                override.properties()
                        .iterator()
                        .forEachRemaining(
                                e -> merged.set(e.getKey(), e.getValue().deepCopy()));
                effective = merged;
            } else if (overrides != null && !overrides.isObject())
                throw new IllegalArgumentException("tool_overrides must be an object");
            double rate = number(effective, "error_rate_threshold", 0.5, 0, 1);
            int window = integer(effective, "window_seconds", 60, 1, 86400);
            int min = integer(effective, "min_calls", 10, 1, 1_000_000);
            int consecutive = integer(effective, "consecutive_failure_threshold", 5, 1, 1_000_000);
            int cooldown = integer(effective, "cooldown_seconds", 60, 1, 86400);
            return new Config(rate, window, min, consecutive, cooldown);
        }

        private static double number(JsonNode n, String f, double d, double min, double max) {
            JsonNode v = n.get(f);
            if (v == null || v.isNull()) return d;
            if (!v.isNumber()) throw new IllegalArgumentException(f + " must be numeric");
            double x = v.doubleValue();
            if (!Double.isFinite(x) || x < min || x > max) throw new IllegalArgumentException(f + " is out of range");
            return x;
        }

        private static int integer(JsonNode n, String f, int d, int min, int max) {
            JsonNode v = n.get(f);
            if (v == null || v.isNull()) return d;
            if (!v.canConvertToInt()) throw new IllegalArgumentException(f + " must be an integer");
            int x = v.intValue();
            if (x < min || x > max) throw new IllegalArgumentException(f + " is out of range");
            return x;
        }
    }
}
