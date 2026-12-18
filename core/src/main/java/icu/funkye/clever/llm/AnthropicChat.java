package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.nonempty;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

final class AnthropicChat {
    // Published Claude model families with positional system messages on the Messages API.
    private static final Pattern MID_CONVERSATION_SYSTEM_MODEL = Pattern.compile(
            "claude-(?:opus-(?:4-8|5(?:-5)?)|(?:fable|mythos)-5(?:-[12])?|(?:sonnet|haiku)-5-5)(?:-[0-9]{8})?");

    private AnthropicChat() {}

    static ObjectNode request(ObjectNode input, String model, URI target) {
        // A legacy functions/function_call body is translated on a copy into modern tools so the caller's history
        // (and the OpenAI fallback) is never mutated. The translated copy is then projected as usual.
        boolean legacy = input.hasNonNull("functions");
        if (legacy) input = legacyRequest(input.deepCopy());
        for (String key : new String[] {"presence_penalty", "frequency_penalty"})
            if (input.path(key).asDouble(0) != 0) throw Failure.invalid(key, "Anthropic does not accept this penalty.");
        if (input.path("temperature").asDouble(0) > 1)
            throw Failure.invalid("temperature", "Anthropic temperature must be from zero to one.");
        var result = JSON.createObjectNode()
                .put("model", model)
                .put(
                        "max_tokens",
                        input.path("max_completion_tokens")
                                .asInt(input.path("max_tokens").asInt(1024)));
        for (String key : new String[] {"stream", "temperature", "top_p"})
            if (input.has(key)) result.set(key, input.get(key));
        var stop = input.path("stop");
        if (stop.isArray()) result.set("stop_sequences", stop);
        else if (stop.isTextual()) result.putArray("stop_sequences").add(stop);

        var messages = result.putArray("messages");
        ArrayNode system = null;
        ArrayNode toolResults = null;
        ArrayNode reminderBlocks = null;
        HashSet<String> pending = null;
        boolean positionalSystem = supportsPositionalSystem(target, model);
        var history = LlmInstructionHistory.chatMessages(input.path("messages"));
        for (int index = 0; index < history.size(); index++) {
            var message = history.get(index);
            String role = message.path("role").textValue();
            var content = message.path("content");
            boolean instruction = LlmInstructionHistory.isInstruction(message);
            if (instruction && messages.isEmpty()) {
                if (system == null) system = result.putArray("system");
                appendContent(system, content);
                continue;
            }
            if ("tool".equals(role)) {
                reminderBlocks = null;
                String callId = message.path("tool_call_id").textValue();
                if (pending == null || !pending.remove(callId))
                    throw Failure.invalid("messages", "Tool result must refer to a pending call.");
                if (toolResults == null)
                    toolResults = messages.addObject().put("role", "user").putArray("content");
                var block = toolResults.addObject().put("type", "tool_result").put("tool_use_id", callId);
                appendContent(block.putArray("content"), content);
                continue;
            }
            if (pending != null && !pending.isEmpty())
                throw Failure.invalid("messages", "Anthropic requires all tool results before the next turn.");
            toolResults = null;
            if (instruction) {
                int end = index + 1;
                while (end < history.size() && LlmInstructionHistory.isInstruction(history.get(end))) end++;
                boolean nativeSystem = positionalSystem
                        && textEquals(messages.get(messages.size() - 1).path("role"), "user")
                        && (end == history.size() || textEquals(history.get(end).path("role"), "assistant"));
                for (int instructionIndex = index; instructionIndex < end; instructionIndex++) {
                    var source = history.get(instructionIndex).path("content");
                    var blocks = LlmInstructionHistory.instructionBlocks(source, !nativeSystem);
                    if (blocks.isEmpty()) continue;
                    if (nativeSystem) {
                        messages.addObject().put("role", "system").set("content", blocks);
                    } else {
                        var last = messages.get(messages.size() - 1);
                        reminderBlocks = textEquals(last.path("role"), "user")
                                ? (ArrayNode) last.get("content")
                                : messages.addObject().put("role", "user").putArray("content");
                        reminderBlocks.addAll(blocks);
                    }
                }
                index = end - 1;
                continue;
            }
            var blocks = "user".equals(role) && reminderBlocks != null
                    ? reminderBlocks
                    : messages.addObject().put("role", role).putArray("content");
            reminderBlocks = null;
            int before = blocks.size();
            appendContent(blocks, content);
            for (var call : message.path("tool_calls")) {
                if (pending == null) pending = new HashSet<>();
                String id = call.path("id").textValue();
                var function = call.path("function");
                var bytes = function.path("arguments").textValue().getBytes(StandardCharsets.UTF_8);
                var arguments = legacy ? OpenAiChatJson.requestObject(bytes) : OpenAiChatJson.object(bytes);
                if (arguments == null || !pending.add(id))
                    throw Failure.invalid(
                            "messages", "Anthropic tool calls require object arguments and distinct IDs.");
                blocks.addObject()
                        .put("type", "tool_use")
                        .put("id", id)
                        .put("name", function.path("name").textValue())
                        .set("input", arguments);
            }
            if (blocks.size() == before)
                throw Failure.invalid("messages", "Expected an Anthropic message with content.");
        }
        if (messages.isEmpty() || (pending != null && !pending.isEmpty()))
            throw Failure.invalid("messages", "Expected dialogue with all requested tool results.");
        tools(input, result);
        return result;
    }

    private static ObjectNode legacyRequest(ObjectNode copy) {
        var tools = copy.putArray("tools");
        for (var function : copy.remove("functions"))
            tools.addObject().put("type", "function").set("function", function);
        copy.put("parallel_tool_calls", false);
        var choice = copy.remove("function_call");
        if (choice != null) {
            if (choice.isObject())
                copy.putObject("tool_choice").put("type", "function").set("function", choice);
            else copy.set("tool_choice", choice);
        }
        int index = 0;
        for (var node : copy.path("messages")) {
            var message = (ObjectNode) node;
            var call = message.remove("function_call");
            if (call != null) {
                message.putArray("tool_calls")
                        .addObject()
                        .put("id", "call_legacy_" + (++index))
                        .put("type", "function")
                        .set("function", call);
            } else if (textEquals(message.path("role"), "function")) {
                message.remove("name");
                message.put("role", "tool").put("tool_call_id", "call_legacy_" + index);
            }
        }
        return copy;
    }

    private static boolean supportsPositionalSystem(URI target, String model) {
        return "https".equalsIgnoreCase(target.getScheme())
                && "api.anthropic.com".equalsIgnoreCase(target.getHost())
                && (target.getPort() == -1 || target.getPort() == 443)
                && "/v1/messages".equals(target.getRawPath())
                && MID_CONVERSATION_SYSTEM_MODEL.matcher(model).matches();
    }

    private static void appendContent(ArrayNode output, JsonNode source) {
        if (source.isTextual()) {
            output.addObject().put("type", "text").set("text", source);
            return;
        }
        if (!source.isArray()) return;
        for (var part : source) {
            if (textEquals(part.path("type"), "text")) {
                output.addObject().put("type", "text").set("text", part.path("text"));
                continue;
            }
            if (textEquals(part.path("type"), "file")) {
                String data = part.path("file").path("file_data").stringValue(null);
                String prefix = "data:application/pdf;base64,";
                if (data == null || !data.startsWith(prefix) || !OpenAiChatContent.validBase64(data, prefix.length()))
                    throw Failure.invalid("input", "Claude requires an inline Base64 PDF document.");
                output.addObject()
                        .put("type", "document")
                        .putObject("source")
                        .put("type", "base64")
                        .put("media_type", "application/pdf")
                        .put("data", data.substring(prefix.length()));
                continue;
            }
            String url = part.path("image_url").path("url").textValue();
            var image = output.addObject().put("type", "image").putObject("source");
            if (url.startsWith("data:")) {
                int separator = url.indexOf(';');
                image.put("type", "base64")
                        .put("media_type", url.substring(5, separator))
                        .put("data", url.substring(url.indexOf(',') + 1));
            } else image.put("type", "url").put("url", url);
        }
    }

    private static void tools(ObjectNode input, ObjectNode output) {
        var original = input.path("tools");
        if (original.isMissingNode()) return;
        var tools = output.putArray("tools");
        for (var item : original) {
            var function = item.path("function");
            var tool = tools.addObject().put("name", function.path("name").textValue());
            if (function.path("description").isTextual()) tool.set("description", function.get("description"));
            if (function.path("strict").isBoolean()) tool.set("strict", function.get("strict"));
            var schema = function.get("parameters");
            if (schema != null) tool.set("input_schema", schema);
            else tool.putObject("input_schema").put("type", "object");
        }
        var choice = input.path("tool_choice");
        boolean parallel = input.path("parallel_tool_calls").asBoolean(true);
        if (choice.isMissingNode() && parallel) return;
        var target = output.putObject("tool_choice");
        String type = choice.isObject() ? "tool" : choice.asText("auto");
        if ("required".equals(type)) type = "any";
        target.put("type", type);
        if (choice.isObject()) target.set("name", choice.path("function").path("name"));
        if (!parallel && !"none".equals(type)) target.put("disable_parallel_tool_use", true);
    }

    static ObjectNode response(byte[] bytes) {
        return response(bytes, false);
    }

    static ObjectNode response(byte[] bytes, boolean legacy) {
        // Legacy callers keep fractional argument precision by parsing with the request reader.
        var source = legacy ? OpenAiChatJson.requestObject(bytes) : OpenAiChatJson.object(bytes);
        if (source == null
                || !textEquals(source.path("type"), "message")
                || !textEquals(source.path("role"), "assistant")
                || !source.path("content").isArray()) throw Failure.provider();
        var result = responseHeader(source, "chat.completion", Instant.now().getEpochSecond());
        var message = JSON.createObjectNode().put("role", "assistant");
        StringBuilder text = null;
        ArrayNode calls = null;
        for (var block : source.path("content")) {
            if (textEquals(block.path("type"), "text") && block.path("text").isTextual()) {
                if (text == null) text = new StringBuilder();
                text.append(block.path("text").textValue());
            } else if (textEquals(block.path("type"), "tool_use")
                    && block.path("input").isObject()) {
                if (calls == null) calls = message.putArray("tool_calls");
                addCall(calls, block).put("arguments", JSON.writeValueAsString(block.get("input")));
            } else throw Failure.provider();
        }
        String finish = stopReason(source.path("stop_reason"));
        if (legacy) {
            if (calls != null) {
                if (calls.size() != 1 || !textEquals(source.path("stop_reason"), "tool_use")) throw Failure.provider();
                message.remove("tool_calls");
                message.set("function_call", calls.get(0).path("function"));
                finish = "function_call";
            } else if (textEquals(source.path("stop_reason"), "tool_use")) {
                throw Failure.provider();
            }
        }
        var choice = result.putArray("choices").addObject().put("index", 0).put("finish_reason", finish);
        choice.set("message", message);
        if (text == null) {
            if (calls == null && !textEquals(source.path("stop_reason"), "refusal")) message.put("content", "");
            else message.putNull("content");
        } else message.put("content", text.toString());
        result.set("usage", usage(source.path("usage")));
        return result;
    }

    static ObjectNode addCall(ArrayNode calls, JsonNode block) {
        if (!OpenAiTools.id(block.path("id")) || !nonempty(block.path("name"))) throw Failure.provider();
        return calls.addObject()
                .put("id", block.path("id").textValue())
                .put("type", "function")
                .putObject("function")
                .put("name", block.path("name").textValue());
    }

    static ObjectNode responseHeader(JsonNode source, String type, long created) {
        if (!OpenAiTools.id(source.path("id")) || !nonempty(source.path("model"))) throw Failure.provider();
        return JSON.createObjectNode()
                .put("id", source.path("id").textValue())
                .put("model", source.path("model").textValue())
                .put("object", type)
                .put("created", created);
    }

    static ObjectNode usage(JsonNode source) {
        long input = count(source.path("input_tokens"), false);
        long output = count(source.path("output_tokens"), false);
        long read = count(source.path("cache_read_input_tokens"), true);
        long written = count(source.path("cache_creation_input_tokens"), true);
        try {
            long prompt = Math.addExact(Math.addExact(input, read), written);
            var result = JSON.createObjectNode()
                    .put("prompt_tokens", prompt)
                    .put("completion_tokens", output)
                    .put("total_tokens", Math.addExact(prompt, output));
            if (source.hasNonNull("cache_read_input_tokens"))
                result.withObjectProperty("prompt_tokens_details").put("cached_tokens", read);
            if (source.hasNonNull("cache_creation_input_tokens"))
                result.withObjectProperty("prompt_tokens_details").put("cache_write_tokens", written);
            return result;
        } catch (ArithmeticException e) {
            throw Failure.provider();
        }
    }

    private static long count(JsonNode value, boolean optional) {
        if (optional && OpenAiTools.absent(value)) return 0;
        if (!whole(value)) throw Failure.provider();
        return value.longValue();
    }

    static String stopReason(JsonNode reason) {
        if (!reason.isTextual()) throw Failure.provider();
        return switch (reason.textValue()) {
            case "end_turn", "stop_sequence" -> "stop";
            case "max_tokens" -> "length";
            case "tool_use" -> "tool_calls";
            case "refusal" -> "content_filter";
            default -> throw Failure.provider();
        };
    }
}
