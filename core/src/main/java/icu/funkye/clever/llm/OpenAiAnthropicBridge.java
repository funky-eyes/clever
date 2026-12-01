package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Translates validated Anthropic Messages requests and verified Chat Completions. */
final class OpenAiAnthropicBridge {
    private OpenAiAnthropicBridge() {}

    /** A null result requires a native Anthropic target to preserve the request semantics. */
    static ObjectNode request(AnthropicMessages.Request input) {
        var source = input.body();
        var stops = source.path("stop_sequences");
        if (source.has("cache_control")
                || source.has("top_k")
                || source.path("metadata").has("user_id")
                || stops.size() > 4) return null;
        var result = JSON.createObjectNode();
        result.set("model", source.get("model"));
        result.set("max_completion_tokens", source.get("max_tokens"));
        for (String key : List.of("temperature", "top_p", "stream")) {
            if (source.has(key)) result.set(key, source.get(key));
        }
        if (!stops.isEmpty()) result.set("stop", stops);
        var messages = result.putArray("messages");
        if (source.has("system")) {
            var system = parts(source.get("system"), false);
            if (system == null) return null;
            messages.addObject().put("role", "system").set("content", system);
        }
        for (var message : source.path("messages")) {
            String role = message.get("role").textValue();
            var content = message.get("content");
            if (content.isTextual()) {
                messages.addObject().put("role", role).set("content", content);
            } else if (!appendMessage(messages, role, content)) return null;
        }
        var tools = source.path("tools");
        if (!tools.isEmpty()) {
            var target = result.putArray("tools");
            for (var tool : tools) {
                if (tool.has("cache_control")) return null;
                var function = target.addObject().put("type", "function").putObject("function");
                function.set("name", tool.get("name"));
                function.set("parameters", tool.get("input_schema"));
                if (tool.has("description")) function.set("description", tool.get("description"));
            }
            var choice = source.path("tool_choice");
            if (!choice.isMissingNode()) {
                switch (choice.get("type").textValue()) {
                    case "tool" ->
                        result.putObject("tool_choice")
                                .put("type", "function")
                                .putObject("function")
                                .set("name", choice.get("name"));
                    case "any" -> result.put("tool_choice", "required");
                    default -> result.set("tool_choice", choice.get("type"));
                }
                if (choice.path("disable_parallel_tool_use").asBoolean(false)) result.put("parallel_tool_calls", false);
            }
        }
        return result;
    }

    private static boolean appendMessage(ArrayNode messages, String role, JsonNode content) {
        var parts = JSON.createArrayNode();
        var calls = JSON.createArrayNode();
        for (var block : content) {
            if (block.has("cache_control")) return false;
            switch (block.get("type").textValue()) {
                case "tool_result" -> {
                    if (block.path("is_error").asBoolean(false)) return false;
                    var value = block.has("content")
                            ? parts(block.get("content"), false)
                            : JSON.getNodeFactory().textNode("");
                    if (value == null) return false;
                    messages.addObject()
                            .put("role", "tool")
                            .set("tool_call_id", block.get("tool_use_id"))
                            .set("content", value);
                }
                case "tool_use" -> {
                    if (calls.size() == 128) return false;
                    var call = calls.addObject().put("type", "function");
                    call.set("id", block.get("id"));
                    call.putObject("function")
                            .put("name", block.get("name").textValue())
                            .put("arguments", JSON.writeValueAsString(block.get("input")));
                }
                default -> {
                    // Chat Completions places all text before the assistant tool calls.
                    if (!calls.isEmpty() || !appendPart(parts, block, true)) return false;
                }
            }
        }
        if (!parts.isEmpty() || !calls.isEmpty()) {
            var target = messages.addObject().put("role", role);
            if (!parts.isEmpty()) target.set("content", parts);
            if (!calls.isEmpty()) target.set("tool_calls", calls);
        }
        return true;
    }

    private static JsonNode parts(JsonNode content, boolean images) {
        if (content.isTextual()) return content;
        var parts = JSON.createArrayNode();
        for (var block : content) {
            if (!appendPart(parts, block, images)) return null;
        }
        return parts.isEmpty() ? JSON.getNodeFactory().textNode("") : parts;
    }

    private static boolean appendPart(ArrayNode target, JsonNode block, boolean images) {
        if (block.has("cache_control")) return false;
        if (OpenAiChatJson.textEquals(block.path("type"), "text")) {
            target.addObject().put("type", "text").set("text", block.get("text"));
            return true;
        }
        if (!images) return false;
        var source = block.get("source");
        String url = OpenAiChatJson.textEquals(source.path("type"), "url")
                ? source.get("url").textValue()
                : "data:" + source.get("media_type").textValue() + ";base64,"
                        + source.get("data").textValue();
        target.addObject().put("type", "image_url").putObject("image_url").put("url", url);
        return true;
    }

    static ObjectNode response(ObjectNode chat) {
        var counts = OpenAiChatJson.reported(chat.get("usage"));
        var message = message(chat, counts);
        var blocks = (ArrayNode) message.get("content");
        var choice = chat.path("choices").get(0);
        var output = choice.get("message");
        var refusal = output.path("refusal");
        for (var value : List.of(output.path("content"), refusal)) {
            if (value.isTextual() && !value.textValue().isEmpty())
                blocks.addObject().put("type", "text").set("text", value);
        }
        for (var call : output.path("tool_calls")) {
            var function = call.get("function");
            blocks.add(
                    toolBlock(call.get("id").textValue(), function.get("name").textValue())
                            .set("input", toolInput(function.get("arguments").textValue())));
        }
        message.put("stop_reason", stopReason(choice.get("finish_reason").textValue(), refusal.isTextual()));
        return message;
    }

    static ObjectNode message(ObjectNode chat, LlmUsageStore.Counts counts) {
        if (!OpenAiTools.id(chat.path("id"))) throw Failure.provider();
        var message = JSON.createObjectNode()
                .put("id", chat.get("id").textValue())
                .put("type", "message")
                .put("role", "assistant")
                .put("model", chat.get("model").textValue())
                .putNull("stop_reason")
                .putNull("stop_sequence");
        message.putArray("content");
        message.set("usage", usage(counts));
        return message;
    }

    static String stopReason(String reason, boolean refusal) {
        return switch (reason) {
            case "stop" -> refusal ? "refusal" : "end_turn";
            case "length" -> "max_tokens";
            case "content_filter" -> "refusal";
            case "tool_calls" -> "tool_use";
            default -> throw Failure.provider();
        };
    }

    static ObjectNode usage(LlmUsageStore.Counts counts) {
        var usage = JSON.createObjectNode();
        long cached = counts == null || counts.cached() == null ? 0 : counts.cached();
        long written = counts == null || counts.cacheCreation() == null ? 0 : counts.cacheCreation();
        usage.put("input_tokens", counts == null ? 0 : counts.input() - cached - written);
        usage.put("output_tokens", counts == null ? 0 : counts.output());
        if (counts != null && counts.cached() != null) usage.put("cache_read_input_tokens", cached);
        if (counts != null && counts.cacheCreation() != null) usage.put("cache_creation_input_tokens", written);
        return usage;
    }

    static ObjectNode toolBlock(String id, String name) {
        return JSON.createObjectNode().put("type", "tool_use").put("id", id).put("name", name);
    }

    static ObjectNode toolInput(String arguments) {
        var input = StandardCharsets.UTF_8.newEncoder().canEncode(arguments)
                ? OpenAiChatJson.object(arguments.getBytes(StandardCharsets.UTF_8))
                : null;
        if (input == null) throw Failure.provider();
        return input;
    }
}
