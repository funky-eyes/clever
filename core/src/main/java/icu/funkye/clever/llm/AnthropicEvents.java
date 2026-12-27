package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

final class AnthropicEvents {
    private final OpenAiStreamChunks chunks;
    private final AnthropicStreamUsage reported = new AnthropicStreamUsage(AnthropicStreamUsage.Output.TERMINAL);
    private ObjectNode header;
    private ObjectNode usage;
    private volatile LlmUsageStore.Counts counts;
    private int index;
    private int toolIndex = -1;
    private boolean legacyArguments;
    private String block;
    private boolean finished;
    private boolean donePending;

    AnthropicEvents(OpenAiStreamChunks chunks) {
        this.chunks = chunks;
    }

    boolean donePending() {
        return donePending;
    }

    LlmUsageStore.Counts counts() {
        return counts;
    }

    byte[] project(byte[] data) {
        var result = projectChunk(data);
        if (result == null) return donePending ? OpenAiStreamChunks.DONE : null;
        return OpenAiStreamChunks.frame(JSON.writeValueAsBytes(result));
    }

    ObjectNode projectChunk(byte[] data) {
        var src = OpenAiChatJson.object(data);
        if (src == null || src.hasNonNull("error") || !src.path("type").isTextual() || donePending)
            throw Failure.provider();
        String type = src.path("type").textValue();
        if ("ping".equals(type)) return null;
        if ("message_start".equals(type)) return start(src.path("message"));
        if (header == null) throw Failure.provider();
        return switch (type) {
            case "content_block_start" -> blockStart(src);
            case "content_block_delta" -> delta(src);
            case "content_block_stop" -> blockStop(src);
            case "message_delta" -> finish(src);
            case "message_stop" -> end();
            default -> throw Failure.provider();
        };
    }

    private ObjectNode start(JsonNode source) {
        var message = AnthropicStreamUsage.start(source);
        if (header != null
                || message.hasNonNull("error")
                || !textEquals(message.path("type"), "message")
                || !textEquals(message.path("role"), "assistant")
                || !message.path("content").isArray()
                || !message.path("content").isEmpty()) throw Failure.provider();
        var initial = AnthropicChat.responseHeader(
                message, "chat.completion.chunk", Instant.now().getEpochSecond());
        if (message.has("usage")) reported.update(message.get("usage"));
        header = initial;
        return emit(JSON.createObjectNode().put("role", "assistant"), null);
    }

    private ObjectNode blockStart(JsonNode source) {
        verifyIndex(source, block == null && !finished);
        var value = source.path("content_block");
        if (textEquals(value.path("type"), "text") && value.path("text").isTextual()) {
            block = "text";
            return emit(
                    JSON.createObjectNode().put("content", value.path("text").textValue()), null);
        }
        if (!textEquals(value.path("type"), "tool_use")
                || !value.path("input").isObject()
                || !value.path("input").isEmpty()) throw Failure.provider();
        block = "tool_use";
        if (chunks.legacy()) {
            if (!OpenAiTools.id(value.path("id"))) throw Failure.provider();
            if (toolIndex >= 0) throw Failure.provider();
            toolIndex = 0;
            legacyArguments = false;
            return emitLegacy("name", value.path("name").textValue());
        }
        var delta = JSON.createObjectNode();
        var calls = delta.putArray("tool_calls");
        AnthropicChat.addCall(calls, value).put("arguments", "");
        ((ObjectNode) calls.get(0)).put("index", ++toolIndex);
        return emit(delta, null);
    }

    private ObjectNode delta(JsonNode source) {
        verifyIndex(source, block != null && !finished);
        var value = source.path("delta");
        if ("text".equals(block)
                && textEquals(value.path("type"), "text_delta")
                && value.path("text").isTextual())
            return emit(
                    JSON.createObjectNode().put("content", value.path("text").textValue()), null);
        if (!"tool_use".equals(block)
                || !textEquals(value.path("type"), "input_json_delta")
                || !value.path("partial_json").isTextual()) throw Failure.provider();
        if (chunks.legacy()) {
            String partial = value.path("partial_json").textValue();
            // An explicit empty fragment is a no-op so the settled "{}" is still emitted at block_stop.
            if (partial.isEmpty()) return null;
            legacyArguments = true;
            return emitLegacy("arguments", partial);
        }
        var delta = JSON.createObjectNode();
        delta.putArray("tool_calls")
                .addObject()
                .put("index", toolIndex)
                .putObject("function")
                .set("arguments", value.path("partial_json"));
        return emit(delta, null);
    }

    private ObjectNode blockStop(JsonNode source) {
        verifyIndex(source, block != null && !finished);
        boolean emptyArguments = "tool_use".equals(block) && chunks.legacy() && !legacyArguments;
        block = null;
        index++;
        // A legacy empty {} tool that produced no argument deltas still emits a complete "{}" object.
        if (emptyArguments) return emitLegacy("arguments", "{}");
        return null;
    }

    /** Emits the outer chunk delta wrapping a single legacy {@code function_call} field. */
    private ObjectNode emitLegacy(String key, String value) {
        var delta = JSON.createObjectNode();
        delta.putObject("function_call").put(key, value);
        return emit(delta, null);
    }

    private void verifyIndex(JsonNode source, boolean state) {
        var value = source.path("index");
        if (!state
                || !value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() != index
                || index >= 256) throw Failure.provider();
    }

    private ObjectNode finish(JsonNode source) {
        if (block != null || finished) throw Failure.provider();
        String reason = AnthropicChat.stopReason(source.path("delta").path("stop_reason"));
        // Validate the settled counts before publishing the final choice.
        usage = reported.update(source.path("usage"));
        // A legacy tool_use stop maps onto the single function_call finish; a plain stop stays a normal stop.
        if (chunks.legacy() && "tool_calls".equals(reason)) reason = "function_call";
        var chunk = emit(JSON.createObjectNode(), reason);
        finished = true;
        counts = OpenAiChatJson.reported(usage);
        return chunk;
    }

    private ObjectNode end() {
        if (!finished) throw Failure.provider();
        var finalUsage = JSON.createObjectNode().setAll(header);
        finalUsage.putArray("choices");
        finalUsage.set("usage", usage);
        var normalized = chunks.transform(finalUsage);
        donePending = true;
        usage = header = null;
        return normalized;
    }

    private ObjectNode emit(ObjectNode delta, String reason) {
        var normalized = JSON.createObjectNode().setAll(header);
        var item = normalized.putArray("choices").addObject().put("index", 0).put("finish_reason", reason);
        item.set("delta", delta);
        return chunks.transform(normalized);
    }
}
