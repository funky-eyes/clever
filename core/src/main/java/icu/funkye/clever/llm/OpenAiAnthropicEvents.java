package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;

/** Emits text live and serializes validated parallel Chat tool calls as Messages content blocks. */
final class OpenAiAnthropicEvents implements AnthropicOutputEvents {
    private static final int MAX_ARGUMENT_CHARS = 128 * 1024;
    private final OpenAiStreamChunks chunks;
    private final LlmUsageAttempt usage;
    private final int fragmentLimit;
    private final int argumentLimit;
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final ArrayList<Tool> tools = new ArrayList<>();
    private int argumentChars;
    private int blockIndex;
    private boolean started;
    private boolean textOpen;
    private boolean refusal;
    private boolean done;
    private boolean content;
    private String finish;

    private record Tool(String id, String name, StringBuilder arguments) {}

    OpenAiAnthropicEvents(String alias, OpenAiTools.Selection selection, LlmUsageAttempt usage, int eventLimit) {
        this(alias, selection, usage, eventLimit, false);
    }

    OpenAiAnthropicEvents(
            String alias, OpenAiTools.Selection selection, LlmUsageAttempt usage, int eventLimit, boolean azure) {
        chunks = new OpenAiStreamChunks(alias, true, null, selection, azure);
        this.usage = usage;
        argumentLimit = Math.min(eventLimit, MAX_ARGUMENT_CHARS);
        fragmentLimit = Math.max(1, Math.min(8192, (eventLimit - 256) / 6));
    }

    @Override
    public byte[] project(byte[] data) {
        if (chunks.done(data)) {
            end();
            done = true;
            return pending();
        }
        var normalized = chunks.transform(OpenAiChatJson.object(data));
        if (normalized == null) return null;
        if (!started) {
            event("message_start").set("message", OpenAiAnthropicBridge.message(normalized, null));
            started = true;
        }
        var choice = normalized.path("choices").path(0);
        if (!choice.isMissingNode()) {
            var delta = choice.get("delta");
            if (usage != null) usage.observedChat(delta);
            text(delta.path("content"));
            var refused = delta.path("refusal");
            refusal |= refused.isTextual() && !refused.textValue().isEmpty();
            text(refused);
            toolDeltas(delta.path("tool_calls"));
            if (choice.path("finish_reason").isTextual())
                finish = OpenAiAnthropicBridge.stopReason(
                        choice.get("finish_reason").textValue(), refusal);
        }
        return pending();
    }

    // The projection method finishes filling each event before the next frame is drained.
    private record Event(String type, ObjectNode data) {}

    private ObjectNode event(String type) {
        var data = JSON.createObjectNode().put("type", type);
        events.addLast(new Event(type, data));
        return data;
    }

    @Override
    public byte[] pending() {
        var event = events.pollFirst();
        return event == null ? null : AnthropicMessages.frame(event.type(), event.data());
    }

    @Override
    public LlmStreamOutcome terminal() {
        return done && events.isEmpty() ? SUCCESS : null;
    }

    @Override
    public LlmUsageStore.Counts counts() {
        return chunks.counts;
    }

    @Override
    public byte[] error(boolean timeout) {
        return AnthropicMessageEvents.failureFrame(timeout);
    }

    private void text(JsonNode value) {
        if (!value.isTextual() || value.textValue().isEmpty()) return;
        if (!textOpen) {
            event("content_block_start")
                    .put("index", blockIndex)
                    .putObject("content_block")
                    .put("type", "text")
                    .put("text", "");
            textOpen = true;
        }
        fragments(value.textValue(), "text_delta", "text");
        markContent();
    }

    private void fragments(String value, String type, String field) {
        int start = 0;
        while (start < value.length()) {
            int end = Math.min(value.length(), start + fragmentLimit);
            if (end < value.length() && Character.isSurrogatePair(value.charAt(end - 1), value.charAt(end))) end++;
            event("content_block_delta")
                    .put("index", blockIndex)
                    .putObject("delta")
                    .put("type", type)
                    .put(field, value.substring(start, end));
            start = end;
        }
    }

    private void toolDeltas(JsonNode calls) {
        for (var call : calls) {
            int index = call.get("index").intValue();
            var function = call.get("function");
            if (index == tools.size())
                tools.add(new Tool(
                        call.get("id").textValue(), function.get("name").textValue(), new StringBuilder()));
            var fragment = function.path("arguments");
            if (!fragment.isTextual()) continue;
            String value = fragment.textValue();
            if (value.length() > argumentLimit - argumentChars) throw Failure.provider();
            argumentChars += value.length();
            tools.get(index).arguments().append(value);
        }
    }

    private void end() {
        if (finish == null) throw Failure.provider();
        // Validate all calls before emitting any tool-use blocks, including partially generated calls.
        for (var tool : tools) OpenAiAnthropicBridge.toolInput(tool.arguments().toString());
        if (textOpen) closeBlock();
        for (var tool : tools) {
            var block = OpenAiAnthropicBridge.toolBlock(tool.id(), tool.name());
            block.putObject("input");
            event("content_block_start").put("index", blockIndex).set("content_block", block);
            fragments(tool.arguments().toString(), "input_json_delta", "partial_json");
            closeBlock();
            markContent();
        }
        var delta = event("message_delta");
        delta.putObject("delta").put("stop_reason", finish).putNull("stop_sequence");
        delta.set("usage", OpenAiAnthropicBridge.usage(counts()));
        event("message_stop");
    }

    private void closeBlock() {
        event("content_block_stop").put("index", blockIndex++);
    }

    private void markContent() {
        if (!content && usage != null) usage.content();
        content = true;
    }
}
