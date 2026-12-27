package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

import static icu.funkye.clever.llm.LlmQuotaPolicy.Window;

/** A single per-gateway policy can constrain several windows for each matching group. */
public record LlmQuotaLimits(
        Map<Metric, Long> caps, boolean sliding, boolean chargeAtCompletion, RequestAccounting requestAccounting) {
    public enum RequestAccounting {
        ATTEMPT,
        REQUEST,
        CCR_TURN
    }

    public enum Metric {
        RPS(Window.SECOND),
        RPM(Window.MINUTE),
        RPH(Window.HOUR),
        RPD(Window.DAY),
        TPM(Window.MINUTE),
        TPD(Window.DAY),
        CONCURRENCY(null);

        final Window window;
        final String key = name().toLowerCase(Locale.ROOT);

        Metric(Window window) {
            this.window = window;
        }

        boolean token() {
            return this == TPM || this == TPD;
        }

        boolean request() {
            return window != null && !token();
        }

        static Metric requests(Window window) {
            return switch (window) {
                case SECOND -> RPS;
                case MINUTE -> RPM;
                case HOUR -> RPH;
                case DAY -> RPD;
            };
        }

        static Metric parse(String key) {
            for (var metric : values()) if (metric.key.equals(key)) return metric;
            throw new IllegalArgumentException("Unsupported quota limit");
        }
    }

    public LlmQuotaLimits(Map<Metric, Long> caps, boolean sliding) {
        this(caps, sliding, false);
    }

    public LlmQuotaLimits(Map<Metric, Long> caps, boolean sliding, boolean chargeAtCompletion) {
        this(caps, sliding, chargeAtCompletion, false);
    }

    public LlmQuotaLimits(Map<Metric, Long> caps, boolean sliding, boolean chargeAtCompletion, boolean perRequest) {
        this(caps, sliding, chargeAtCompletion, perRequest ? RequestAccounting.REQUEST : RequestAccounting.ATTEMPT);
    }

    public boolean perRequest() {
        return requestAccounting == RequestAccounting.REQUEST;
    }

    boolean ccrTurn() {
        return requestAccounting == RequestAccounting.CCR_TURN;
    }

    boolean sharesRequests() {
        return requestAccounting != RequestAccounting.ATTEMPT;
    }

    public LlmQuotaLimits {
        if (caps == null || caps.isEmpty()) throw new IllegalArgumentException("Expected at least one quota limit");
        var copy = new EnumMap<Metric, Long>(Metric.class);
        caps.forEach((metric, limit) -> {
            if (metric == null || limit == null || limit < 0 || metric == Metric.CONCURRENCY && limit > 0xffff_ffffL) {
                throw new IllegalArgumentException("Invalid quota limit");
            }
            copy.put(metric, limit);
        });
        if (chargeAtCompletion) requireTokens(copy);
        if (requestAccounting == null) throw new IllegalArgumentException("Expected request accounting mode");
        if (requestAccounting != RequestAccounting.ATTEMPT) requireRequests(copy);
        caps = Collections.unmodifiableMap(copy);
    }

    private static void requireTokens(Map<Metric, Long> caps) {
        if (!caps.containsKey(Metric.TPM) && !caps.containsKey(Metric.TPD))
            throw new IllegalArgumentException("Token accounting requires a token limit");
    }

    private static void requireRequests(Map<Metric, Long> caps) {
        if (caps.keySet().stream().noneMatch(Metric::request))
            throw new IllegalArgumentException("Request accounting requires a request limit");
    }

    static LlmQuotaLimits parse(JsonNode limits) {
        if (!(limits instanceof ObjectNode object)) throw new IllegalArgumentException("Expected quota limits");
        var caps = new EnumMap<Metric, Long>(Metric.class);
        for (var key : object.propertyNames()) {
            if ("window_type".equals(key) || "token_accounting".equals(key) || "request_accounting".equals(key))
                continue;
            JsonNode amount = object.get(key);
            if (!amount.isIntegralNumber() || !amount.canConvertToLong())
                throw new IllegalArgumentException("Expected integer quota limit");
            caps.put(Metric.parse(key), amount.longValue());
        }
        var accounting = object.get("token_accounting");
        boolean completion = false;
        if (accounting != null) {
            if (!accounting.isTextual()) throw new IllegalArgumentException("Expected token accounting mode");
            switch (accounting.textValue()) {
                case "admission" -> requireTokens(caps);
                case "completion" -> completion = true;
                default -> throw new IllegalArgumentException("Invalid token accounting mode");
            }
        }
        var requests = object.get("request_accounting");
        var mode = RequestAccounting.ATTEMPT;
        if (requests != null) {
            if (!requests.isTextual()) throw new IllegalArgumentException("Expected request accounting mode");
            switch (requests.textValue()) {
                case "attempt" -> requireRequests(caps);
                case "request" -> mode = RequestAccounting.REQUEST;
                case "ccr_turn" -> mode = RequestAccounting.CCR_TURN;
                default -> throw new IllegalArgumentException("Invalid request accounting mode");
            }
        }
        return new LlmQuotaLimits(caps, LlmQuotaPolicy.sliding(object), completion, mode);
    }

    void write(ObjectNode value) {
        caps.forEach((metric, amount) -> value.put(metric.key, amount.longValue()));
        if (sliding) value.put("window_type", "sliding");
        if (chargeAtCompletion) value.put("token_accounting", "completion");
        if (perRequest()) value.put("request_accounting", "request");
        if (ccrTurn()) value.put("request_accounting", "ccr_turn");
    }
}
