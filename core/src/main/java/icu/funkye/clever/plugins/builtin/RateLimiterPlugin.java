package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.ratelimit.RateLimitAlgorithm;
import icu.funkye.clever.ratelimit.RateLimitResult;
import icu.funkye.clever.ratelimit.RateLimitStore;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Per-binding Tool rate limiter backed by replica-local counters. */
public final class RateLimiterPlugin implements CleverPlugin {
    private static final Pattern RATE = Pattern.compile("^([1-9][0-9]{0,6})/(s|m)$");
    private static final int MAX_RATE = 1_000_000;
    private final RateLimitStore store;
    private final LongSupplier epochMillis;

    public RateLimiterPlugin(RateLimitStore store) {
        this(store, () -> Instant.now().toEpochMilli());
    }

    RateLimiterPlugin(RateLimitStore store, LongSupplier epochMillis) {
        this.store = java.util.Objects.requireNonNull(store, "rate-limit store");
        this.epochMillis = java.util.Objects.requireNonNull(epochMillis, "rate-limit clock");
    }

    @Override
    public String name() {
        return "RateLimiterPlugin";
    }

    @Override
    public String kind() {
        return "cpex_rate_limiter.rate_limiter.RateLimiterPlugin";
    }

    @Override
    public String description() {
        return "Per-user, per-tenant, and per-tool fixed/sliding/token-bucket limits";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 40;
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.TOOL_PRE_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("rate-limit", "policy", "replica-local", "contextforge-compatible");
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        List<String> errors = new ArrayList<>();
        if (config == null || !config.isObject()) return List.of("config must be a JSON object");
        parseOptionalRate(config.get("by_user"), "by_user", errors);
        parseOptionalRate(config.get("by_tenant"), "by_tenant", errors);
        JsonNode byTool = config.get("by_tool");
        if (byTool != null && !byTool.isNull()) {
            if (!byTool.isObject()) errors.add("by_tool must be an object");
            else
                byTool.properties().iterator().forEachRemaining(entry -> {
                    if (entry.getKey().isBlank() || entry.getKey().length() > 512) errors.add("by_tool key is invalid");
                    parseOptionalRate(entry.getValue(), "by_tool." + entry.getKey(), errors);
                });
        }
        JsonNode burst = config.get("burst");
        if (burst != null
                && !burst.isNull()
                && (!burst.canConvertToInt() || burst.intValue() < 1 || burst.intValue() > MAX_RATE)) {
            errors.add("burst must be an integer between 1 and " + MAX_RATE);
        }
        try {
            RateLimitAlgorithm.parse(text(config, "algorithm", "token_bucket"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/RateLimiterPlugin.java:102", e);
            errors.add(e.getMessage());
        }
        String backend = text(config, "backend", "memory").toLowerCase(Locale.ROOT);
        if (!backend.equals("memory")) errors.add("backend must be memory");
        String failMode = text(config, "fail_mode", "open").toLowerCase(Locale.ROOT);
        if (!failMode.equals("open") && !failMode.equals("closed")) errors.add("fail_mode must be open or closed");
        return List.copyOf(errors);
    }

    @Override
    public PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode config) {
        List<String> errors = validateToolBindingConfig(config);
        if (!errors.isEmpty()) throw new IllegalArgumentException("invalid RateLimiterPlugin binding config");
        long now = epochMillis.getAsLong();
        if (now <= 0) throw new IllegalStateException("rate-limit clock is invalid");

        RateLimitAlgorithm algorithm = RateLimitAlgorithm.parse(text(config, "algorithm", "token_bucket"));
        String backend = text(config, "backend", "memory").toLowerCase(Locale.ROOT);
        boolean failClosed = text(config, "fail_mode", "open").equalsIgnoreCase("closed");
        int configuredBurst = integer(config.get("burst"), -1);

        List<Quota> quotas = new ArrayList<>(3);
        Rule user = rate(config.get("by_user"));
        if (user != null) quotas.add(new Quota("user", subject(context), user));
        Rule tenant = rate(config.get("by_tenant"));
        if (tenant != null && context.activeTeamId() != null)
            quotas.add(new Quota("tenant", context.activeTeamId(), tenant));
        Rule tool = toolRate(config.get("by_tool"), context.toolName());
        if (tool != null) quotas.add(new Quota("tool", context.toolName(), tool));

        for (Quota quota : quotas) {
            int burst = configuredBurst > 0 ? configuredBurst : quota.rule().limit();
            String policyId = policyId(context, quota, algorithm, backend, burst);
            String scopeHash = StableKeyHash.sha256(quota.dimension() + ':' + quota.scope());
            RateLimitResult result;
            try {
                result = store.acquire(
                        policyId,
                        scopeHash,
                        now,
                        quota.rule().limit(),
                        quota.rule().periodMillis(),
                        burst,
                        algorithm);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/builtin/RateLimiterPlugin.java:149", failure);
                // Do not surface backend exception details to callers.
                if (failClosed) return PluginDecision.deny("Rate limiter backend unavailable");
                continue;
            }
            if (!result.allowed()) return PluginDecision.rateLimit("Rate limit exceeded");
        }
        return PluginDecision.allow(context.arguments());
    }

    private static String policyId(
            ToolPreInvokeContext context, Quota quota, RateLimitAlgorithm algorithm, String backend, int burst) {
        Rule rule = quota.rule();
        String material = String.join(
                "|",
                "bound-rate-v1",
                safe(context.activeTeamId()),
                context.toolName(),
                quota.dimension(),
                Integer.toString(rule.limit()),
                Long.toString(rule.periodMillis()),
                Integer.toString(burst),
                algorithm.wireName(),
                backend);
        return "bound-" + StableKeyHash.sha256(material).substring(0, 40);
    }

    private static String subject(ToolPreInvokeContext context) {
        return context.subject() == null || context.subject().isBlank() ? "anonymous" : context.subject();
    }

    private static Rule toolRate(JsonNode byTool, String toolName) {
        if (byTool == null || !byTool.isObject()) return null;
        JsonNode value = byTool.get(toolName);
        if (value == null) value = byTool.get("*");
        return rate(value);
    }

    private static Rule rate(JsonNode value) {
        if (value == null || value.isNull()) return null;
        Matcher matcher = RATE.matcher(value.asText(""));
        if (!matcher.matches()) throw new IllegalArgumentException("invalid rate-limit expression");
        int limit = Integer.parseInt(matcher.group(1));
        if (limit > MAX_RATE) throw new IllegalArgumentException("rate-limit value exceeds maximum");
        long period = matcher.group(2).equals("s") ? 1_000L : 60_000L;
        return new Rule(limit, period);
    }

    private static void parseOptionalRate(JsonNode value, String field, List<String> errors) {
        if (value == null || value.isNull()) return;
        if (!value.isTextual() || !RATE.matcher(value.asText()).matches()) {
            errors.add(field + " must be a positive integer rate such as 30/m or 5/s");
            return;
        }
        try {
            if (Integer.parseInt(value.asText().substring(0, value.asText().indexOf('/'))) > MAX_RATE) {
                errors.add(field + " must not exceed " + MAX_RATE);
            }
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/RateLimiterPlugin.java:209", e);
            errors.add(field + " is invalid");
        }
    }

    private static String text(JsonNode config, String field, String fallback) {
        JsonNode value = config.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isTextual()) return "";
        return value.asText().trim();
    }

    private static int integer(JsonNode value, int fallback) {
        return value == null || value.isNull() || !value.canConvertToInt() ? fallback : value.intValue();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private record Rule(int limit, long periodMillis) {}

    private record Quota(String dimension, String scope, Rule rule) {}
}
