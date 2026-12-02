package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Optional provider-attempt limits, always bounded by the inference request deadline. */
public record LlmTargetTimeouts(int timeoutMs, int streamTimeoutMs) {
    private static final int MAX_MILLIS = 6_000_000;
    private static final ScopedValue<Budget> ATTEMPT = ScopedValue.newInstance();
    static final LlmTargetTimeouts DEFAULT = new LlmTargetTimeouts(0, 0);

    public LlmTargetTimeouts {
        if (timeoutMs < 0 || timeoutMs > MAX_MILLIS || streamTimeoutMs < 0 || streamTimeoutMs > MAX_MILLIS)
            throw new IllegalArgumentException("Target timeouts must be between 0 and 6000000 milliseconds");
    }

    static LlmTargetTimeouts read(ObjectNode input, String prefix, LlmTargetTimeouts previous) {
        return new LlmTargetTimeouts(
                milliseconds(input, prefix + "timeout_ms", previous.timeoutMs()),
                milliseconds(input, prefix + "stream_timeout_ms", previous.streamTimeoutMs()));
    }

    private static int milliseconds(JsonNode input, String field, int previous) {
        var value = input.get(field);
        if (value == null) return previous;
        if (!value.isIntegralNumber() || !value.canConvertToInt())
            throw new IllegalArgumentException(field + " must be an integer");
        return value.intValue();
    }

    void write(ObjectNode output, String prefix) {
        if (timeoutMs != 0) output.put(prefix + "timeout_ms", timeoutMs);
        if (streamTimeoutMs != 0) output.put(prefix + "stream_timeout_ms", streamTimeoutMs);
    }

    Budget budget(long requestDeadline, boolean streaming) {
        int millis = streaming && streamTimeoutMs > 0 ? streamTimeoutMs : timeoutMs;
        long timeout = TimeUnit.MILLISECONDS.toNanos(millis);
        long now = System.nanoTime();
        long deadline = timeout == 0 || timeout >= requestDeadline - now ? requestDeadline : now + timeout;
        return new Budget(requestDeadline, deadline, streaming ? timeout : 0);
    }

    record Budget(long requestDeadline, long attemptDeadline, long streamNanos) {
        <T> T call(ScopedValue.CallableOp<T, Exception> send) throws Exception {
            try {
                return streamNanos != 0 || attemptDeadline != requestDeadline
                        ? ScopedValue.where(ATTEMPT, this).call(send)
                        : send.call();
            } catch (HttpTimeoutException timeout) {
                throw classify(timeout);
            }
        }

        HttpTimeoutException classify(HttpTimeoutException timeout) {
            long now = System.nanoTime();
            if (!(timeout instanceof HttpConnectTimeoutException)
                    && !(timeout instanceof Expired)
                    && attemptDeadline - now <= 0
                    && requestDeadline - now > 0
                    && attemptDeadline != requestDeadline) return new Expired();
            return timeout;
        }
    }

    static long currentDeadline(long fallback) {
        var budget = ATTEMPT.isBound() ? ATTEMPT.get() : null;
        return budget == null ? fallback : budget.attemptDeadline();
    }

    static Budget currentStream() {
        var budget = ATTEMPT.isBound() ? ATTEMPT.get() : null;
        return budget == null || budget.streamNanos() == 0 ? null : budget;
    }

    /** A configured attempt expired before handing off a response. The provider may already have seen it. */
    static final class Expired extends HttpTimeoutException {
        Expired() {
            super("Configured LLM target timeout expired");
        }
    }

    public record Policy(LlmTargetTimeouts primary, Map<String, LlmTargetTimeouts> targets) {
        static final Policy DEFAULT = new Policy(LlmTargetTimeouts.DEFAULT, Map.of());

        public Policy {
            java.util.Objects.requireNonNull(primary);
            var present = new LinkedHashMap<String, LlmTargetTimeouts>();
            targets.forEach((id, timing) -> {
                if (!LlmTargetTimeouts.DEFAULT.equals(timing)) present.put(id, timing);
            });
            targets = Map.copyOf(present);
            if (targets.size() > LlmRegistry.MAX_FALLBACKS)
                throw new IllegalArgumentException("Too many target timeouts");
        }

        LlmTargetTimeouts get(String provider) {
            return targets.getOrDefault(provider, LlmTargetTimeouts.DEFAULT);
        }

        public LlmTargetTimeouts select(int priority, String provider) {
            return priority == 0 ? primary : get(provider);
        }

        Policy retain(java.util.List<LlmRegistry.Target> selected) {
            var retained = new LinkedHashMap<String, LlmTargetTimeouts>();
            for (var target : selected) {
                var timing = targets.get(target.providerId());
                if (timing != null) retained.put(target.providerId(), timing);
            }
            return new Policy(primary, retained);
        }

        boolean isDefault() {
            return primary.equals(LlmTargetTimeouts.DEFAULT) && targets.isEmpty();
        }

        public String toStorage() {
            if (isDefault()) return null;
            var node = JSON.createObjectNode();
            primary.write(node.putObject("primary"), "");
            var entries = node.putObject("targets");
            targets.forEach((provider, timing) -> timing.write(entries.putObject(provider), ""));
            return node.toString();
        }

        public static Policy fromStorage(String value) {
            if (value == null) return DEFAULT;
            var node = JSON.readTree(value);
            if (!(node.path("primary") instanceof ObjectNode primary)
                    || !node.path("targets").isObject())
                throw new IllegalArgumentException("Invalid persisted LLM target timeouts");
            var targets = new LinkedHashMap<String, LlmTargetTimeouts>();
            node.path("targets").properties().forEach(entry -> {
                if (!(entry.getValue() instanceof ObjectNode timing))
                    throw new IllegalArgumentException("Invalid persisted LLM target timeouts");
                targets.put(entry.getKey(), read(timing, "", LlmTargetTimeouts.DEFAULT));
            });
            return new Policy(read(primary, "", LlmTargetTimeouts.DEFAULT), targets);
        }
    }
}
