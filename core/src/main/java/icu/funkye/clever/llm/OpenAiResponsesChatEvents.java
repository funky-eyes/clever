package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiResponsesChatBridge.*;

/** Projects validated Chat chunks incrementally and retains only the bounded terminal snapshot. */
final class OpenAiResponsesChatEvents {
    private final String alias;
    private final OpenAiStreamChunks chunks;
    private final AnthropicEvents anthropic;
    private final OpenAiResponseEvents events;
    private final LlmUsageAttempt attempt;
    private final int charLimit;
    private final ArrayDeque<ObjectNode> queue = new ArrayDeque<>();
    private final ArrayList<Item> calls = new ArrayList<>();
    private final ArrayNode output = JSON.createArrayNode();
    private ObjectNode response;
    private JsonNode usage;
    private String finishReason;
    private Item text;
    private String textType;
    private int sequence;
    private int bufferedChars;

    private record Item(ObjectNode body, int index, StringBuilder value) {}

    OpenAiResponsesChatEvents(
            String alias,
            OpenAiTools.Selection tools,
            OpenAiResponseEvents events,
            LlmUsageAttempt attempt,
            int eventLimit,
            boolean anthropic) {
        this(alias, tools, events, attempt, eventLimit, anthropic, false);
    }

    OpenAiResponsesChatEvents(
            String alias,
            OpenAiTools.Selection tools,
            OpenAiResponseEvents events,
            LlmUsageAttempt attempt,
            int eventLimit,
            boolean anthropic,
            boolean azure) {
        this.alias = alias;
        this.events = events;
        this.attempt = attempt;
        charLimit = eventLimit;
        chunks = new OpenAiStreamChunks(alias, true, null, tools, azure);
        this.anthropic = anthropic ? new AnthropicEvents(chunks) : null;
    }

    byte[] project(byte[] data) {
        if (anthropic != null) {
            var chunk = anthropic.projectChunk(data);
            if (chunk != null) accept(chunk);
            if (anthropic.donePending()) end();
        } else if (chunks.done(data)) {
            end();
        } else {
            return project(OpenAiChatJson.object(data));
        }
        return pending();
    }

    byte[] project(ObjectNode source) {
        var chunk = chunks.transform(source);
        if (chunk != null) accept(chunk);
        return pending();
    }

    LlmUsageStore.Counts counts() {
        var reported = anthropic == null ? chunks.counts() : anthropic.counts();
        // A missing terminal marker cannot bypass the Responses usage-total validation.
        return reported != null && reported.total() - reported.input() == reported.output() ? reported : null;
    }

    byte[] pending() {
        var projected = events.bridgePending();
        if (projected != null) return projected;
        for (ObjectNode event; (event = queue.pollFirst()) != null; ) {
            byte[] frame = events.projectNode(event);
            if (frame != null) return frame;
        }
        return null;
    }

    private void accept(ObjectNode chunk) {
        if (response == null) {
            response = envelope(alias, chunk.path("created").longValue());
            event("response.created").set("response", response.deepCopy());
        }
        var choice = chunk.path("choices").path(0);
        var delta = choice.path("delta");
        if (attempt != null && !delta.isMissingNode()) attempt.observedChat(delta);
        text("reasoning_text", delta.path("reasoning_content"));
        text("output_text", delta.path("content"));
        text("refusal", delta.path("refusal"));
        for (var call : delta.path("tool_calls")) {
            int index = call.path("index").intValue();
            if (index == calls.size()) calls.add(add(call(call, "in_progress")));
            var arguments = call.path("function").path("arguments");
            if (arguments.isTextual() && !arguments.textValue().isEmpty()) {
                var current = calls.get(index);
                append(current, arguments.textValue(), OpenAiResponses.MAX_ARGUMENT_CHARS);
                event("response.function_call_arguments.delta", current).set("delta", arguments);
            }
        }
        if (choice.path("finish_reason").isTextual())
            finishReason = choice.get("finish_reason").textValue();
        if (finishReason != null && chunk.path("usage").isObject()) usage = chunk.get("usage");
    }

    private void text(String type, JsonNode value) {
        if (!value.isTextual() || value.textValue().isEmpty()) return;
        if (!type.equals(textType)) {
            closeText("completed");
            text = add("reasoning_text".equals(type) ? reasoning() : message());
            textType = type;
            event("response.content_part.added", text).put("content_index", 0).set("part", part(type, ""));
        }
        append(
                text,
                value.textValue(),
                "reasoning_text".equals(type) ? OpenAiResponses.MAX_REASONING_CHARS : charLimit);
        event("response." + type + ".delta", text).put("content_index", 0).set("delta", value);
    }

    private void closeText(String status) {
        if (text == null) return;
        String value = text.value().toString();
        String key = "refusal".equals(textType) ? "refusal" : "text";
        event("response." + textType + ".done", text).put("content_index", 0).put(key, value);
        var part = part(textType, value);
        event("response.content_part.done", text).put("content_index", 0).set("part", part);
        ((ArrayNode) text.body().get("content")).add(part);
        done(text, status);
    }

    private void end() {
        if (response == null || finishReason == null) throw Failure.provider();
        String status = status(finishReason);
        closeText(status);
        for (var call : calls) {
            String arguments = call.value().toString();
            event("response.function_call_arguments.done", call)
                    .put("name", call.body().path("name").textValue())
                    .put("arguments", arguments);
            call.body().put("arguments", arguments);
            done(call, status);
        }
        response.set("output", output);
        finish(response, finishReason, usage);
        event("response." + status).set("response", response);
    }

    private Item add(ObjectNode body) {
        if (output.size() >= OpenAiResponses.MAX_ITEMS) throw Failure.provider();
        var item = new Item(body, output.size(), new StringBuilder());
        output.add(body);
        event("response.output_item.added").put("output_index", item.index()).set("item", body.deepCopy());
        return item;
    }

    private void done(Item item, String status) {
        item.body().put("status", status);
        event("response.output_item.done").put("output_index", item.index()).set("item", item.body());
    }

    private void append(Item item, String value, int limit) {
        if (value.length() > charLimit - bufferedChars
                || value.length() > limit - item.value().length()) throw Failure.provider();
        item.value().append(value);
        bufferedChars += value.length();
    }

    private ObjectNode event(String type, Item item) {
        return event(type)
                .put("output_index", item.index())
                .put("item_id", item.body().path("id").textValue());
    }

    private ObjectNode event(String type) {
        var event = JSON.createObjectNode().put("type", type).put("sequence_number", sequence++);
        queue.addLast(event);
        return event;
    }
}
