package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

final class AnthropicEvents {
    private final OpenAiStreamChunks chunks;
    private ObjectNode header;
    private ObjectNode usage;
    private volatile LlmUsageStore.Counts counts;
    private int index;
    private int toolIndex = -1;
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
        if (src == null || !src.path("type").isTextual() || donePending) throw Failure.provider();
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

    private ObjectNode start(JsonNode message) {
        if (header != null
                || !textEquals(message.path("type"), "message")
                || !textEquals(message.path("role"), "assistant")
                || !message.path("content").isArray()
                || !message.path("content").isEmpty()
                || !(message.path("usage") instanceof ObjectNode initial)) throw Failure.provider();
        header = AnthropicChat.responseHeader(
                message, "chat.completion.chunk", Instant.now().getEpochSecond());
        usage = initial;
        AnthropicChat.usage(usage);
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
        block = null;
        index++;
        return null;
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
        if (block != null
                || finished
                || !(source.path("usage") instanceof ObjectNode terminal)
                || !terminal.hasNonNull("output_tokens")) throw Failure.provider();
        usage.setAll(terminal);
        // Validate the settled counts before publishing the final choice.
        var normalizedUsage = AnthropicChat.usage(usage);
        finished = true;
        var chunk = emit(
                JSON.createObjectNode(),
                AnthropicChat.stopReason(source.path("delta").path("stop_reason")));
        counts = OpenAiChatJson.reported(normalizedUsage);
        return chunk;
    }

    private ObjectNode end() {
        if (!finished) throw Failure.provider();
        var finalUsage = JSON.createObjectNode().setAll(header);
        finalUsage.putArray("choices");
        finalUsage.set("usage", AnthropicChat.usage(usage));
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
