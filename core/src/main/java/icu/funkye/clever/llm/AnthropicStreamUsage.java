package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** A stream has at most two snapshots. Keep validated counts only, never input or provider-specific fields. */
final class AnthropicStreamUsage {
    enum Output {
        CUMULATIVE,
        TERMINAL
    }

    private static final List<String> INPUTS =
            List.of("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens");
    private final Output output;
    private ObjectNode snapshot = JSON.createObjectNode();

    AnthropicStreamUsage(Output output) {
        this.output = output;
    }

    static ObjectNode start(JsonNode node) {
        if (!(node instanceof ObjectNode message)) throw Failure.provider();
        // Some relays omit both fields on an unfinished message. Never replace explicit nulls or a wrong type.
        if (!message.has("usage")) {
            if (!message.path("stop_reason").isNull()) throw Failure.provider();
            if (!message.has("type")) message.put("type", "message");
        }
        return message;
    }

    ObjectNode update(JsonNode report) {
        var tokens = report.path("output_tokens");
        if (!whole(tokens)) throw Failure.provider();
        var next = JSON.createObjectNode().setAll(snapshot);
        for (String name : INPUTS) {
            var value = report.path(name);
            if (value.isMissingNode() || value.isNull() && !name.equals("input_tokens")) continue;
            if (!whole(value)) throw Failure.provider();
            next.put(name, Math.max(value.longValue(), snapshot.path(name).asLong(0)));
        }
        // Native Messages reports a cumulative output. On the Chat bridge the opening count
        // is a placeholder, and the terminal report can explicitly correct it down to zero.
        long count = tokens.longValue();
        if (output == Output.CUMULATIVE)
            count = Math.max(count, snapshot.path("output_tokens").asLong(0));
        next.put("output_tokens", count);
        var normalized = AnthropicChat.usage(next);
        snapshot = next;
        return normalized;
    }
}
