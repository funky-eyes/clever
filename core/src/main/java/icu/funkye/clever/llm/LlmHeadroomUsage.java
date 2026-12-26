package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Caller projection of provider-reported usage. Settlement and sidecar receipts stay per attempt. */
final class LlmHeadroomUsage {
    private static final String SHORT_WRITE = "ephemeral_5m_input_tokens";
    private static final String LONG_WRITE = "ephemeral_1h_input_tokens";
    private final Wire wire;
    private final ObjectNode totals = JSON.createObjectNode();
    private boolean complete = true;
    private boolean durationsValid = true;

    LlmHeadroomUsage(Wire wire) {
        this.wire = wire;
    }

    // The Chat, Responses and Messages decoders validate required counts before any relay.
    void add(JsonNode usage) {
        if (!usage.isObject()) {
            complete = false;
            return;
        }
        if (!complete) return;
        try {
            if (wire == Wire.MESSAGES) {
                // Messages reports both cache counters outside input_tokens.
                for (String key : new String[] {
                    "input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"
                }) {
                    if (usage.hasNonNull(key)) sum(totals, key, usage.path(key).longValue());
                }
                addDurations(usage);
                return;
            }
            String input = wire == Wire.CHAT ? "prompt_tokens" : "input_tokens";
            String output = wire == Wire.CHAT ? "completion_tokens" : "output_tokens";
            long prompt = usage.path(input).longValue();
            long generated = usage.path(output).longValue();
            long total = usage.path("total_tokens").longValue();
            var reasoning = usage.path(output + "_details").path("reasoning_tokens");
            sum(totals, input, prompt);
            sum(totals, output, OpenAiChatJson.meteredOutput(prompt, generated, total, reasoning));
            sum(totals, "total_tokens", total);
            detail(usage, input + "_details", "cached_tokens");
            detail(usage, input + "_details", "cache_write_tokens");
            detail(usage, output + "_details", "reasoning_tokens");
        } catch (ArithmeticException overflow) {
            throw LlmHeadroom.error();
        }
    }

    void apply(ObjectNode response) {
        add(response.path("usage"));
        // A local estimate is never provider-reported usage.
        if (!complete) {
            response.remove("usage");
            return;
        }
        var finalUsage = (ObjectNode) response.get("usage");
        if (!durationsValid) {
            totals.remove("cache_creation");
            var creation = finalUsage.remove("cache_creation");
            if (creation instanceof ObjectNode details) {
                details.remove(SHORT_WRITE);
                details.remove(LONG_WRITE);
                if (!details.isEmpty()) finalUsage.set("cache_creation", details);
            }
        }
        // Preserve the final provider's extension fields. Only known counters are additive.
        for (var field : totals.properties()) {
            if (field.getValue() instanceof ObjectNode details
                    && finalUsage.get(field.getKey()) instanceof ObjectNode existing) existing.setAll(details);
            else finalUsage.set(field.getKey(), field.getValue());
        }
    }

    private void addDurations(JsonNode usage) {
        // Native Messages allows provider extensions. Only carry recognized, consistent TTL counts.
        var creation = usage.path("cache_creation");
        var shortWrite = creation.path(SHORT_WRITE);
        var longWrite = creation.path(LONG_WRITE);
        long written = usage.path("cache_creation_input_tokens").asLong(0);
        if ((usage.hasNonNull("cache_creation") && !creation.isObject())
                || (!shortWrite.isMissingNode() && !whole(shortWrite))
                || (!longWrite.isMissingNode() && !whole(longWrite))
                || written - shortWrite.asLong(0) != longWrite.asLong(0)) {
            durationsValid = false;
            return;
        }
        detail(usage, "cache_creation", SHORT_WRITE);
        detail(usage, "cache_creation", LONG_WRITE);
    }

    private void detail(JsonNode usage, String parent, String key) {
        var count = usage.path(parent).path(key);
        if (whole(count)) sum(totals.withObjectProperty(parent), key, count.longValue());
    }

    private static void sum(ObjectNode object, String key, long amount) {
        object.put(key, Math.addExact(object.path(key).asLong(0), amount));
    }
}
