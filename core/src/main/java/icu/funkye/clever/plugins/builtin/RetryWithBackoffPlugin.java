package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolRetryDirective;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/** Requests real gateway re-invocation for transient MCP Tool failures using bounded exponential backoff. */
public final class RetryWithBackoffPlugin implements CleverPlugin {
    private static final Set<Integer> DEFAULT_RETRY_STATUS = Set.of(429, 500, 502, 503, 504);

    @Override
    public String name() {
        return "RetryWithBackoffPlugin";
    }

    @Override
    public String kind() {
        return "cpex_retry_with_backoff.RetryWithBackoffPlugin";
    }

    @Override
    public String description() {
        return "Retries transient Tool failures with bounded jittered exponential backoff";
    }

    @Override
    public String version() {
        return "0.3.7-compatible";
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 170;
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.TOOL_POST_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("retry", "backoff", "resilience", "contextforge-compatible");
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        List<String> errors = new ArrayList<>();
        if (config == null || !config.isObject()) return List.of("config must be a JSON object");
        int retries = integer(config, "max_retries", 2, errors);
        long base = longValue(config, "backoff_base_ms", 200L, errors);
        long max = longValue(config, "max_backoff_ms", 5_000L, errors);
        if (retries < 0 || retries > 10) errors.add("max_retries must be between 0 and 10");
        if (base < 0 || base > 60_000L) errors.add("backoff_base_ms must be between 0 and 60000");
        if (max < 0 || max > 60_000L) errors.add("max_backoff_ms must be between 0 and 60000");
        if (max < base) errors.add("max_backoff_ms must be greater than or equal to backoff_base_ms");
        booleanValue(config, "jitter", true, errors);
        booleanValue(config, "check_text_content", false, errors);
        retryStatuses(config.get("retry_on_status"), errors);
        return List.copyOf(errors);
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        // Retry is a gateway action, not a result transform. Preserve the current result for downstream post plugins.
        return PluginDecision.allow(context.result());
    }

    @Override
    public ToolRetryDirective onToolRetry(ToolPostInvokeContext context, int attempt, JsonNode config) {
        if (!validateToolBindingConfig(config).isEmpty()) {
            throw new IllegalArgumentException("invalid RetryWithBackoffPlugin binding config");
        }
        int maxRetries = config.path("max_retries").asInt(2);
        if (attempt < 0 || attempt >= maxRetries || !retryable(context.result(), config)) {
            return ToolRetryDirective.none();
        }
        long base = config.path("backoff_base_ms").asLong(200L);
        long max = config.path("max_backoff_ms").asLong(5_000L);
        long exponential = base;
        for (int i = 0; i < attempt && exponential < max; i++) {
            exponential = Math.min(max, exponential > Long.MAX_VALUE / 2 ? max : exponential * 2L);
        }
        long delay = Math.min(max, exponential);
        if (config.path("jitter").isMissingNode() || config.path("jitter").asBoolean(true)) {
            // Full jitter [0, delay] avoids synchronized retry waves across Clever replicas.
            delay = delay <= 0 ? 0 : ThreadLocalRandom.current().nextLong(delay + 1L);
        }
        return ToolRetryDirective.retryAfter(delay);
    }

    private static boolean retryable(JsonNode result, JsonNode config) {
        if (result == null || !result.path("isError").asBoolean(false)) return false;
        JsonNode statusNode = result.at("/_meta/httpStatus");
        if (statusNode.isIntegralNumber()) {
            return retryStatuses(config.get("retry_on_status"), new ArrayList<>())
                    .contains(statusNode.intValue());
        }
        if (config.path("check_text_content").asBoolean(false)) {
            String text = result.path("content").toString();
            for (int status : retryStatuses(config.get("retry_on_status"), new ArrayList<>())) {
                if (text.contains(Integer.toString(status))) return true;
            }
        }
        // MCP backends commonly expose only isError without an HTTP status; ContextForge treats that as retryable.
        return true;
    }

    private static Set<Integer> retryStatuses(JsonNode node, List<String> errors) {
        if (node == null || node.isNull()) return DEFAULT_RETRY_STATUS;
        if (!node.isArray() || node.isEmpty()) {
            errors.add("retry_on_status must be a non-empty array");
            return DEFAULT_RETRY_STATUS;
        }
        LinkedHashSet<Integer> values = new LinkedHashSet<>();
        for (JsonNode value : node) {
            if (!value.canConvertToInt() || value.intValue() < 100 || value.intValue() > 599) {
                errors.add("retry_on_status entries must be HTTP status integers between 100 and 599");
                continue;
            }
            values.add(value.intValue());
        }
        return values.isEmpty() ? DEFAULT_RETRY_STATUS : Set.copyOf(values);
    }

    private static int integer(JsonNode node, String field, int fallback, List<String> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) {
            errors.add(field + " must be an integer");
            return fallback;
        }
        return value.intValue();
    }

    private static long longValue(JsonNode node, String field, long fallback, List<String> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isIntegralNumber()) {
            errors.add(field + " must be an integer");
            return fallback;
        }
        return value.longValue();
    }

    private static boolean booleanValue(JsonNode node, String field, boolean fallback, List<String> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) {
            errors.add(field + " must be boolean");
            return fallback;
        }
        return value.booleanValue();
    }
}
