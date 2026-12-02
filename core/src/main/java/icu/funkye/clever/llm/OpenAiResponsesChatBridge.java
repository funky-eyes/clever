package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.UUID;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Translates the stateless Responses subset through the canonical Chat wire shape. */
final class OpenAiResponsesChatBridge {
    private OpenAiResponsesChatBridge() {}

    static ObjectNode request(OpenAiResponses.Request input) {
        return request(input, false);
    }

    static ObjectNode request(OpenAiResponses.Request input, boolean acceptsEffort) {
        var source = input.body();
        if (source.has("reasoning") && !acceptsEffort)
            throw Failure.invalid("reasoning", "Reasoning effort requires a native Responses model alias.");
        if (OpenAiResponses.hasReasoningHistory(source.path("input")))
            throw Failure.invalid("input", "Reasoning history requires a native Responses model alias.");
        if (input.media().pdfDetail())
            throw Failure.invalid("input", "PDF detail requires a native Responses model alias.");
        var chat = JSON.createObjectNode();
        copy(source, chat, "model", "stream", "temperature", "top_p", "parallel_tool_calls");
        if (input.media().audio()) chat.putArray("modalities").add("text");
        if (source.has("reasoning"))
            chat.set("reasoning_effort", source.path("reasoning").get("effort"));
        if (source.has("max_output_tokens")) chat.set("max_completion_tokens", source.get("max_output_tokens"));
        var messages = chat.putArray("messages");
        var instructions = source.path("instructions");
        if (instructions.isTextual() && !instructions.textValue().isEmpty())
            messages.addObject().put("role", "developer").set("content", instructions);
        var history = source.get("input");
        if (history.isTextual()) messages.addObject().put("role", "user").set("content", history);
        else history(history, messages);
        var tools = source.path("tools");
        if (!tools.isEmpty()) {
            var definitions = chat.putArray("tools");
            for (var tool : tools) {
                var function = definitions.addObject().put("type", "function").putObject("function");
                copy(tool, function, "name", "description", "parameters", "strict");
            }
        }
        var choice = source.path("tool_choice");
        if (choice.isTextual()) chat.set("tool_choice", choice);
        else if (choice.isObject()) {
            chat.putObject("tool_choice")
                    .put("type", "function")
                    .putObject("function")
                    .set("name", choice.get("name"));
        }
        return chat;
    }

    private static void history(JsonNode input, ArrayNode messages) {
        var pending = new HashSet<String>();
        ArrayNode calls = null;
        for (var item : LlmInstructionHistory.responsesItems(input)) {
            String type = item.path("type").asText("message");
            if ("function_call".equals(type)) {
                if (calls == null) {
                    if (!pending.isEmpty()) throw toolOrder();
                    calls = messages.addObject().put("role", "assistant").putArray("tool_calls");
                }
                var call = calls.addObject().put("type", "function");
                call.set("id", item.get("call_id"));
                copy(item, call.putObject("function"), "name", "arguments");
                pending.add(item.get("call_id").textValue());
            } else {
                calls = null;
                if ("function_call_output".equals(type)) {
                    if (!pending.remove(item.get("call_id").textValue())) throw toolOrder();
                    var result = messages.addObject().put("role", "tool");
                    result.set("tool_call_id", item.get("call_id"));
                    result.set("content", item.get("output"));
                } else {
                    if (!pending.isEmpty()) throw toolOrder();
                    var message =
                            messages.addObject().put("role", item.get("role").textValue());
                    var content = item.get("content");
                    if (content.isTextual()) message.set("content", content);
                    else {
                        var parts = message.putArray("content");
                        for (var part : content) {
                            appendPart(parts, part);
                        }
                    }
                }
            }
        }
    }

    private static void appendPart(ArrayNode parts, JsonNode part) {
        switch (part.path("type").asText("")) {
            case "input_image" -> {
                var image = parts.addObject().put("type", "image_url").putObject("image_url");
                image.set("url", part.get("image_url"));
                copy(part, image, "detail");
            }
            case "input_audio" -> parts.add(part);
            case "input_file" ->
                copy(part, parts.addObject().put("type", "file").putObject("file"), "file_data", "filename", "file_id");
            default ->
                parts.addObject()
                        .put("type", "text")
                        .set(
                                "text",
                                part.get(OpenAiResponses.matches(part.path("type"), "refusal") ? "refusal" : "text"));
        }
    }

    private static Failure toolOrder() {
        return Failure.invalid(
                "input", "Bridge history requires each group of tool calls and matching results before the next turn.");
    }

    static OpenAiResponses.Response response(ObjectNode chat, String alias, OpenAiResponses.Request spec) {
        var choice = chat.path("choices").path(0);
        var message = choice.path("message");
        var body = envelope(alias, chat.path("created").longValue());
        var output = (ArrayNode) body.get("output");
        String finish = choice.path("finish_reason").textValue();
        String status = status(finish);
        var reasoningText = message.path("reasoning_content");
        if (reasoningText.isTextual() && !reasoningText.textValue().isEmpty()) {
            var item = reasoning().put("status", status);
            item.withArrayProperty("content").add(part("reasoning_text", reasoningText.textValue()));
            output.add(item);
        }
        var parts = JSON.createArrayNode();
        if (message.path("content").isTextual()
                && !message.path("content").textValue().isEmpty())
            parts.add(part("output_text", message.get("content").textValue()));
        if (message.path("refusal").isTextual()
                && !message.path("refusal").textValue().isEmpty())
            parts.add(part("refusal", message.get("refusal").textValue()));
        if (!parts.isEmpty()) {
            var item = message().put("status", status);
            item.set("content", parts);
            output.add(item);
        }
        for (var call : message.path("tool_calls")) {
            var function = call.get("function");
            output.add(call(call, status).set("arguments", function.get("arguments")));
        }
        finish(body, finish, chat.path("usage"));
        var response = OpenAiResponses.envelope(body, alias, spec, status);
        if (spec.bridgeTools() != null) spec.bridgeTools().response(response.body());
        return response;
    }

    static ObjectNode envelope(String alias, long created) {
        var response = JSON.createObjectNode()
                .put("id", id("resp_"))
                .put("object", "response")
                .put("created_at", created)
                .put("model", alias)
                .put("status", "in_progress");
        response.putArray("output");
        return response;
    }

    static String status(String finish) {
        return "length".equals(finish) || "content_filter".equals(finish) ? "incomplete" : "completed";
    }

    static void finish(ObjectNode body, String finish, JsonNode usage) {
        String status = status(finish);
        body.put("status", status);
        if ("incomplete".equals(status))
            body.putObject("incomplete_details").put("reason", "length".equals(finish) ? "max_output_tokens" : finish);
        if (usage != null && usage.isObject()) {
            var normalized = body.putObject("usage");
            normalized.set("input_tokens", usage.get("prompt_tokens"));
            normalized.set("output_tokens", usage.get("completion_tokens"));
            normalized.set("total_tokens", usage.get("total_tokens"));
            var cached = usage.path("prompt_tokens_details").path("cached_tokens");
            if (cached.isIntegralNumber())
                normalized.withObjectProperty("input_tokens_details").set("cached_tokens", cached);
            var written = usage.path("prompt_tokens_details").path("cache_write_tokens");
            if (written.isIntegralNumber())
                normalized.withObjectProperty("input_tokens_details").set("cache_write_tokens", written);
            var reasoning = usage.path("completion_tokens_details").path("reasoning_tokens");
            if (reasoning.isIntegralNumber())
                normalized.putObject("output_tokens_details").set("reasoning_tokens", reasoning);
        }
    }

    static ObjectNode message() {
        var message = JSON.createObjectNode()
                .put("id", id("msg_"))
                .put("type", "message")
                .put("role", "assistant")
                .put("status", "in_progress");
        message.putArray("content");
        return message;
    }

    static ObjectNode reasoning() {
        var item = JSON.createObjectNode()
                .put("id", id("rs_"))
                .put("type", "reasoning")
                .put("status", "in_progress");
        item.putArray("summary");
        item.putArray("content");
        return item;
    }

    static ObjectNode part(String type, String text) {
        var part = JSON.createObjectNode().put("type", type);
        if ("refusal".equals(type)) part.put("refusal", text);
        else {
            part.put("text", text);
            if ("output_text".equals(type)) part.putArray("annotations");
        }
        return part;
    }

    static ObjectNode call(JsonNode call, String status) {
        var item = JSON.createObjectNode()
                .put("id", id("fc_"))
                .put("type", "function_call")
                .put("status", status)
                .put("arguments", "");
        item.set("call_id", call.get("id"));
        item.set("name", call.path("function").get("name"));
        return item;
    }

    private static void copy(JsonNode source, ObjectNode target, String... fields) {
        for (String field : fields) {
            if (source.hasNonNull(field)) target.set(field, source.get(field));
        }
    }

    private static String id(String prefix) {
        return prefix + UUID.randomUUID();
    }
}
