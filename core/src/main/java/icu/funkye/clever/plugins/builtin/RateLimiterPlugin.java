package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.ratelimit.RateLimitAlgorithm;
import icu.funkye.clever.ratelimit.RateLimitResult;
import icu.funkye.clever.ratelimit.RateLimitStore;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ContextForge-compatible per-binding Tool rate limiter with local-memory or distributed JDBC state. */
public final class RateLimiterPlugin implements CleverPlugin {
    private static final Pattern RATE = Pattern.compile("^([1-9][0-9]{0,6})/(s|m)$");
    private static final int MAX_RATE = 1_000_000;
    private static final long TOKEN_MICROS = 1_000_000L;
    private static final long CLEANUP_INTERVAL_MILLIS = 60_000L;

    private final RateLimitStore distributed;
    private final LongSupplier epochMillis;
    private final ConcurrentHashMap<String, MemoryState> memory = new ConcurrentHashMap<>();
    private volatile long nextCleanupAt;

    public RateLimiterPlugin(RateLimitStore distributed) {
        this(distributed, () -> Instant.now().toEpochMilli());
    }

    RateLimiterPlugin(RateLimitStore distributed, LongSupplier epochMillis) {
        this.distributed = java.util.Objects.requireNonNull(distributed, "distributed rate-limit store");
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
        return Set.of("rate-limit", "policy", "distributed", "contextforge-compatible");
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
                byTool.fields().forEachRemaining(entry -> {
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
            RateLimitAlgorithm.parse(text(config, "algorithm", "fixed_window"));
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }
        String backend = text(config, "backend", "memory").toLowerCase(Locale.ROOT);
        if (!backend.equals("memory") && !backend.equals("redis")) errors.add("backend must be memory or redis");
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

        RateLimitAlgorithm algorithm = RateLimitAlgorithm.parse(text(config, "algorithm", "fixed_window"));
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
                result = backend.equals("redis")
                        ? distributed.acquire(
                                policyId,
                                scopeHash,
                                now,
                                quota.rule().limit(),
                                quota.rule().periodMillis(),
                                burst,
                                algorithm)
                        : acquireMemory(policyId, scopeHash, now, quota.rule(), burst, algorithm);
            } catch (Exception failure) {
                // Never surface backend exception text: JDBC/Redis compatibility settings may contain credentials.
                if (failClosed) return PluginDecision.deny("Rate limiter backend unavailable");
                continue;
            }
            if (!result.allowed()) return PluginDecision.deny("Rate limit exceeded");
        }
        cleanupMemory(now);
        return PluginDecision.allow(context.arguments());
    }

    private RateLimitResult acquireMemory(
            String policyId, String scopeHash, long now, Rule rule, int burst, RateLimitAlgorithm algorithm) {
        String key = policyId + ':' + scopeHash;
        MemoryState state = memory.computeIfAbsent(key, ignored -> new MemoryState(algorithm, now, burst));
        synchronized (state) {
            if (state.algorithm != algorithm) throw new IllegalStateException("rate-limit algorithm mismatch");
            state.lastSeen = now;
            return switch (algorithm) {
                case FIXED_WINDOW -> state.fixed(now, rule);
                case SLIDING_WINDOW -> state.sliding(now, rule);
                case TOKEN_BUCKET -> state.token(now, rule, burst);
            };
        }
    }

    private void cleanupMemory(long now) {
        if (now < nextCleanupAt) return;
        synchronized (this) {
            if (now < nextCleanupAt) return;
            nextCleanupAt = now + CLEANUP_INTERVAL_MILLIS;
        }
        memory.entrySet().removeIf(entry -> now - entry.getValue().lastSeen > 120_000L);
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

    private static long secondCeil(long millis) {
        return Math.floorDiv(Math.addExact(millis, 999L), 1000L);
    }

    private static long scaledFloor(long left, long right, long divisor) {
        return BigInteger.valueOf(left)
                .multiply(BigInteger.valueOf(right))
                .divide(BigInteger.valueOf(divisor))
                .longValueExact();
    }

    private static long scaledCeil(long left, long right, long divisor) {
        if (left == 0 || right == 0) return 0L;
        BigInteger n = BigInteger.valueOf(left).multiply(BigInteger.valueOf(right));
        BigInteger d = BigInteger.valueOf(divisor);
        return n.add(d).subtract(BigInteger.ONE).divide(d).longValueExact();
    }

    private record Rule(int limit, long periodMillis) {}

    private record Quota(String dimension, String scope, Rule rule) {}

    private static final class MemoryState {
        private final RateLimitAlgorithm algorithm;
        private final ArrayDeque<Long> events = new ArrayDeque<>();
        private long windowStart = -1;
        private long count;
        private long balanceMicros;
        private long lastRefill;
        private volatile long lastSeen;

        private MemoryState(RateLimitAlgorithm algorithm, long now, int burst) {
            this.algorithm = algorithm;
            this.lastSeen = now;
            this.lastRefill = now;
            this.balanceMicros = Math.multiplyExact((long) burst, TOKEN_MICROS);
        }

        private RateLimitResult fixed(long now, Rule rule) {
            long start = Math.floorDiv(now, rule.periodMillis()) * rule.periodMillis();
            if (windowStart != start) {
                windowStart = start;
                count = 0;
            }
            long reset = secondCeil(start + rule.periodMillis());
            if (count >= rule.limit()) return new RateLimitResult(false, 0, reset);
            count++;
            return new RateLimitResult(true, rule.limit() - count, reset);
        }

        private RateLimitResult sliding(long now, Rule rule) {
            long cutoff = now - rule.periodMillis();
            while (!events.isEmpty() && events.peekFirst() <= cutoff) events.removeFirst();
            if (events.size() >= rule.limit()) {
                return new RateLimitResult(false, 0, secondCeil(events.peekFirst() + rule.periodMillis()));
            }
            events.addLast(now);
            return new RateLimitResult(
                    true, rule.limit() - events.size(), secondCeil(events.peekFirst() + rule.periodMillis()));
        }

        private RateLimitResult token(long now, Rule rule, int burst) {
            long capacity = Math.multiplyExact((long) burst, TOKEN_MICROS);
            long rateMicros = Math.multiplyExact((long) rule.limit(), TOKEN_MICROS);
            long elapsed = Math.max(0, now - lastRefill);
            balanceMicros = Math.min(
                    capacity,
                    Math.addExact(
                            balanceMicros, Math.min(capacity, scaledFloor(elapsed, rateMicros, rule.periodMillis()))));
            lastRefill = now;
            if (balanceMicros < TOKEN_MICROS) {
                long wait = scaledCeil(TOKEN_MICROS - balanceMicros, rule.periodMillis(), rateMicros);
                return new RateLimitResult(false, 0, secondCeil(now + wait));
            }
            balanceMicros -= TOKEN_MICROS;
            long toFull = scaledCeil(capacity - balanceMicros, rule.periodMillis(), rateMicros);
            return new RateLimitResult(true, balanceMicros / TOKEN_MICROS, secondCeil(now + toFull));
        }
    }
}
