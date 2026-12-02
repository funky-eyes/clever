package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Validates and projects the OpenAI choice token log probabilities shared by JSON and SSE. */
final class OpenAiChatLogprobs {
    private static final int MAX_TOP_LOGPROBS = 20;

    private OpenAiChatLogprobs() {}

    static void validate(ObjectNode body) {
        var enabled = body.path("logprobs");
        if (enabled.isNull()) body.remove("logprobs");
        else if (!enabled.isMissingNode() && !enabled.isBoolean())
            throw Failure.invalid("logprobs", "Expected a boolean.");

        var top = body.path("top_logprobs");
        if (top.isNull()) body.remove("top_logprobs");
        else if (!top.isMissingNode()) {
            if (!whole(top) || top.longValue() > MAX_TOP_LOGPROBS)
                throw Failure.invalid("top_logprobs", "Expected an integer from 0 to 20.");
            if (!requested(body)) throw Failure.invalid("top_logprobs", "This field requires logprobs to be true.");
        }
    }

    static boolean requested(ObjectNode body) {
        return body.path("logprobs").asBoolean(false);
    }

    static boolean incompatible(LlmRegistry.ChatPolicy policy) {
        var local = policy.guardrails();
        var external = policy.externalGuardrails();
        // Alternative tokens and byte sequences are outside the inspected message text.
        return policy.ensemble() != null
                || (local != null
                        && local.mode() == ENFORCE
                        && local.rules().stream().anyMatch(rule -> rule.direction() != INPUT))
                || (external != null && external.mode() == ENFORCE && external.applies(OUTPUT));
    }

    static void copy(JsonNode source, ObjectNode choice) {
        var value = source.get("logprobs");
        if (value == null) return;
        if (value.isNull()) {
            choice.putNull("logprobs");
            return;
        }
        if (!value.isObject()) throw Failure.provider();
        var result = choice.putObject("logprobs");
        for (String field : List.of("content", "refusal")) {
            var tokens = value.get(field);
            if (tokens == null) continue;
            if (tokens.isNull()) {
                result.putNull(field);
                continue;
            }
            if (!tokens.isArray()) throw Failure.provider();
            var output = result.putArray(field);
            for (var token : tokens) {
                var projected = entry(token);
                var candidates = token.path("top_logprobs");
                if (!candidates.isArray() || candidates.size() > MAX_TOP_LOGPROBS) throw Failure.provider();
                var top = projected.putArray("top_logprobs");
                for (var candidate : candidates) top.add(entry(candidate));
                output.add(projected);
            }
        }
    }

    private static ObjectNode entry(JsonNode source) {
        var token = source.path("token");
        var probability = source.path("logprob");
        var bytes = source.get("bytes");
        if (!token.isTextual() || !probability.isNumber() || !Double.isFinite(probability.doubleValue()))
            throw Failure.provider();
        var result = JSON.createObjectNode();
        result.set("token", token);
        result.set("logprob", probability);
        if (bytes != null) {
            if (!bytes.isNull()) {
                if (!bytes.isArray()) throw Failure.provider();
                for (var value : bytes) if (!whole(value) || value.longValue() > 255) throw Failure.provider();
            }
            result.set("bytes", bytes);
        }
        return result;
    }
}
