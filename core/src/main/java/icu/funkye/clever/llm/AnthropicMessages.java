package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.nonempty;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;

/** The supported stable Anthropic Messages request and response shapes. */
final class AnthropicMessages {
    static final String VERSION = "2023-06-01";
    private static final Set<String> FIELDS = Set.of(
            "model",
            "messages",
            "max_tokens",
            "stream",
            "system",
            "tools",
            "tool_choice",
            "temperature",
            "top_p",
            "top_k",
            "stop_sequences",
            "metadata",
            "cache_control");
    private static final Set<String> COUNT_FIELDS = Set.of("model", "messages", "system", "tools", "tool_choice");
    private static final Set<String> STOP_REASONS = Set.of(
            "end_turn",
            "max_tokens",
            "stop_sequence",
            "tool_use",
            "pause_turn",
            "refusal",
            "model_context_window_exceeded");
    private static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");

    record Request(ObjectNode body, boolean stream, Set<String> outputTools, AnthropicRequestOptions options) {}

    private AnthropicMessages() {}

    static Request request(byte[] bytes) {
        return parseRequest(bytes, false, AnthropicRequestOptions.STABLE);
    }

    static Request countRequest(byte[] bytes) {
        return parseRequest(bytes, true, AnthropicRequestOptions.STABLE);
    }

    static Request parseRequest(byte[] bytes, boolean countOnly, AnthropicRequestOptions options) {
        var body = OpenAiChatJson.messagesObject(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        var fields = countOnly ? COUNT_FIELDS : FIELDS;
        if (body.propertyNames().stream()
                .anyMatch(name -> !fields.contains(name)
                        && (!options.enabled() || !AnthropicRequestOptions.BETA_FIELDS.contains(name))))
            throw Failure.invalid(null, "Unsupported Messages field.");
        if (options.enabled()) {
            var config = body.path("output_config");
            if (config.isNull()
                    || config.isObject()
                            && config.size() == 1
                            && (config.path("effort").isNull() || textEquals(config.path("effort"), "")))
                body.remove("output_config");
            AnthropicRequestOptions.validateBody(body);
        }
        if (!nonempty(body.path("model")) || body.path("model").textValue().length() > 128)
            throw Failure.invalid("model", "Expected a model alias.");
        if (!countOnly) {
            validateGeneration(body);
            if (!cacheControl(body)
                    || AnthropicPromptCache.explicitBreakpoints(body) > AnthropicPromptCache.PROVIDER_MAX_BREAKPOINTS)
                throw Failure.invalid("cache_control", "Expected at most four valid prompt cache breakpoints.");
        }
        if (body.has("system") && !textContent(body.path("system")))
            throw Failure.invalid("system", "Expected system text or text blocks.");
        if (!conversation(body.path("messages"), options.enabled()))
            throw Failure.invalid("messages", "Invalid message or tool history.");
        return new Request(body, body.path("stream").asBoolean(false), tools(body), options);
    }

    private static void validateGeneration(ObjectNode body) {
        if (!integer(body.path("max_tokens"), 1)) throw Failure.invalid("max_tokens", "Expected a positive integer.");
        if (body.has("stream") && !body.path("stream").isBoolean())
            throw Failure.invalid("stream", "Expected a boolean.");
        if ((body.has("temperature") && !probability(body.path("temperature")))
                || (body.has("top_p") && !probability(body.path("top_p")))
                || (body.has("top_k") && !integer(body.path("top_k"), 0)))
            throw Failure.invalid(null, "Invalid sampling options.");
        if (body.has("stop_sequences")) {
            var stops = body.path("stop_sequences");
            if (!stops.isArray()) throw Failure.invalid("stop_sequences", "Expected a string array.");
            for (var stop : stops)
                if (!nonempty(stop)) throw Failure.invalid("stop_sequences", "Expected nonempty strings.");
        }
        if (body.has("metadata")) {
            var metadata = body.path("metadata");
            if (!metadata.isObject()
                    || !Set.of("user_id").containsAll(metadata.propertyNames())
                    || (metadata.has("user_id") && !metadata.path("user_id").isTextual()))
                throw Failure.invalid("metadata", "Invalid message metadata.");
        }
    }

    static ObjectNode countResponse(byte[] bytes) {
        return countResponse(bytes, "input_tokens");
    }

    static ObjectNode countResponse(byte[] bytes, String field) {
        var body = OpenAiChatJson.object(bytes);
        if (body == null || body.hasNonNull("error")) throw Failure.provider();
        var tokens = body.path(field);
        if (!tokens.isIntegralNumber() || !tokens.canConvertToLong() || tokens.longValue() < 0)
            throw Failure.provider();
        return JSON.createObjectNode().put("input_tokens", tokens.longValue());
    }

    private static Set<String> tools(JsonNode body) {
        var names = new HashSet<String>();
        if (body.has("tools")) {
            var tools = body.path("tools");
            if (!tools.isArray() || tools.size() > 128) throw Failure.invalid("tools", "Expected at most 128 tools.");
            for (var tool : tools) {
                var name = tool.path("name");
                if (!tool.isObject()
                        || !Set.of("type", "name", "description", "input_schema", "cache_control")
                                .containsAll(tool.propertyNames())
                        || (tool.has("type") && !textEquals(tool.path("type"), "custom"))
                        || !toolName(name)
                        || !names.add(name.textValue())
                        || !tool.path("input_schema").isObject()
                        || !textEquals(tool.path("input_schema").path("type"), "object")
                        || (tool.has("description") && !tool.path("description").isTextual())
                        || !cacheControl(tool))
                    throw Failure.invalid("tools", "Expected unique custom tools with object input schemas.");
            }
        }
        if (!body.has("tool_choice")) return Set.copyOf(names);
        var choice = body.path("tool_choice");
        var type = choice.path("type");
        if (!choice.isObject()
                || !Set.of("type", "name", "disable_parallel_tool_use").containsAll(choice.propertyNames())
                || (choice.has("disable_parallel_tool_use")
                        && !choice.path("disable_parallel_tool_use").isBoolean())
                || !type.isTextual()
                || ("tool".equals(type.textValue()) != choice.has("name")))
            throw Failure.invalid("tool_choice", "Invalid tool choice.");
        return switch (type.textValue()) {
            case "auto" -> Set.copyOf(names);
            case "none" -> Set.of();
            case "any" -> {
                if (names.isEmpty()) throw Failure.invalid("tool_choice", "Expected declared tools.");
                yield Set.copyOf(names);
            }
            case "tool" -> {
                var name = choice.path("name");
                if (!name.isTextual() || !names.contains(name.textValue()))
                    throw Failure.invalid("tool_choice", "Expected a declared tool.");
                yield Set.of(name.textValue());
            }
            default -> throw Failure.invalid("tool_choice", "Invalid tool choice.");
        };
    }

    private static boolean conversation(JsonNode messages, boolean beta) {
        if (!messages.isArray() || messages.isEmpty()) return false;
        var pending = new HashSet<String>();
        for (var message : messages) {
            var role = message.path("role");
            boolean user = textEquals(role, "user");
            boolean system = textEquals(role, "system");
            if (!message.isObject()
                    || !Set.of("role", "content").containsAll(message.propertyNames())
                    || (!user && !system && !textEquals(role, "assistant"))
                    || (!pending.isEmpty() && !user)) return false;
            var content = message.path("content");
            if (content.isTextual()) {
                if (!pending.isEmpty()) return false;
                continue;
            }
            if (!content.isArray() || content.isEmpty()) return false;
            for (var block : content) {
                var type = block.path("type");
                if (user && textEquals(type, "tool_result")) {
                    if (!toolResult(block, pending)) return false;
                } else if (user && !pending.isEmpty()) {
                    return false;
                } else if (textBlock(block) || (user && imageBlock(block))) {
                    continue;
                } else if (beta && !user && !system && AnthropicRequestOptions.thinkingBlock(block)) {
                    continue;
                } else if (!user && !system && toolBlock(block) && cacheControl(block)) {
                    if (!pending.add(block.path("id").textValue())) return false;
                } else return false;
            }
            if (user && !pending.isEmpty()) return false;
        }
        return pending.isEmpty();
    }

    private static boolean toolResult(JsonNode block, Set<String> pending) {
        var id = block.path("tool_use_id");
        var content = block.path("content");
        if (!id.isTextual()
                || !pending.remove(id.textValue())
                || !Set.of("type", "tool_use_id", "content", "is_error", "cache_control")
                        .containsAll(block.propertyNames())
                || (block.has("is_error") && !block.path("is_error").isBoolean())
                || !cacheControl(block)) return false;
        if (!block.has("content") || content.isTextual()) return true;
        if (!content.isArray()) return false;
        for (var part : content) if (!textBlock(part) && !imageBlock(part)) return false;
        return true;
    }

    private static boolean textContent(JsonNode node) {
        if (node.isTextual()) return true;
        if (!node.isArray() || node.isEmpty()) return false;
        for (var block : node) if (!textBlock(block)) return false;
        return true;
    }

    private static boolean textBlock(JsonNode block) {
        return textEquals(block.path("type"), "text")
                && block.path("text").isTextual()
                && Set.of("type", "text", "cache_control").containsAll(block.propertyNames())
                && cacheControl(block);
    }

    static boolean hasRemoteImage(Request input) {
        for (var message : input.body().path("messages")) {
            for (var block : message.path("content")) {
                if (remoteImage(block)) return true;
                if (textEquals(block.path("type"), "tool_result")) {
                    for (var part : block.path("content")) {
                        if (remoteImage(part)) return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean remoteImage(JsonNode block) {
        return textEquals(block.path("type"), "image")
                && textEquals(block.path("source").path("type"), "url");
    }

    private static boolean imageBlock(JsonNode block) {
        if (!textEquals(block.path("type"), "image")
                || !Set.of("type", "source", "cache_control").containsAll(block.propertyNames())
                || !cacheControl(block)) return false;
        var source = block.path("source");
        if (textEquals(source.path("type"), "url"))
            return Set.of("type", "url").containsAll(source.propertyNames())
                    && source.path("url").isTextual()
                    && OpenAiChatContent.https(source.path("url").textValue());
        var media = source.path("media_type");
        var data = source.path("data");
        return textEquals(source.path("type"), "base64")
                && Set.of("type", "media_type", "data").containsAll(source.propertyNames())
                && media.isTextual()
                && IMAGE_TYPES.contains(media.textValue())
                && data.isTextual()
                && OpenAiChatContent.validBase64(data.textValue(), 0);
    }

    private static boolean cacheControl(JsonNode block) {
        if (!block.has("cache_control")) return true;
        var value = block.path("cache_control");
        return textEquals(value.path("type"), "ephemeral")
                && Set.of("type", "ttl").containsAll(value.propertyNames())
                && (!value.has("ttl") || textEquals(value.path("ttl"), "5m") || textEquals(value.path("ttl"), "1h"));
    }

    private static boolean integer(JsonNode value, int min) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= min;
    }

    private static boolean probability(JsonNode value) {
        return value.isNumber() && value.doubleValue() >= 0 && value.doubleValue() <= 1;
    }

    private static boolean toolName(JsonNode value) {
        return value.isTextual() && value.textValue().matches("[A-Za-z0-9_-]{1,64}");
    }

    static boolean toolBlock(JsonNode block) {
        return textEquals(block.path("type"), "tool_use")
                && OpenAiTools.id(block.path("id"))
                && toolName(block.path("name"))
                && block.path("input").isObject();
    }

    static boolean stopReason(JsonNode value) {
        return value.isTextual() && STOP_REASONS.contains(value.textValue());
    }

    static ObjectNode message(JsonNode node, String alias) {
        if (!(node instanceof ObjectNode message)
                || message.hasNonNull("error")
                || !textEquals(message.path("type"), "message")
                || !textEquals(message.path("role"), "assistant")
                || !OpenAiTools.id(message.path("id"))
                || !nonempty(message.path("model"))
                || !message.path("content").isArray()) throw Failure.provider();
        return message.put("model", alias);
    }

    static boolean responseBlock(JsonNode block, Set<String> tools) {
        return textEquals(block.path("type"), "text") && block.path("text").isTextual()
                || toolBlock(block) && tools.contains(block.path("name").textValue());
    }

    static LlmUsageStore.Counts counts(JsonNode usage) {
        return OpenAiChatJson.reported(AnthropicChat.usage(usage));
    }

    static GatewayResponse error(GatewayResponse response) {
        var detail = OpenAiChatJson.object(response.body()).path("error");
        return OpenAiApi.json(
                        response.status(),
                        error(response.status(), detail.path("message").textValue()))
                .withHeaders(response.headers());
    }

    static ObjectNode error(int status, String message) {
        String type =
                switch (status) {
                    case 400, 415 -> "invalid_request_error";
                    case 401 -> "authentication_error";
                    case 403 -> "permission_error";
                    case 413 -> "request_too_large";
                    case 429 -> "rate_limit_error";
                    default -> "api_error";
                };
        var body = JSON.createObjectNode().put("type", "error");
        body.putObject("error").put("type", type).put("message", message);
        return body;
    }

    static byte[] frame(String type, ObjectNode data) {
        byte[] prefix = ("event: " + type + "\ndata: ").getBytes(StandardCharsets.US_ASCII);
        byte[] json = JSON.writeValueAsBytes(data);
        var frame = java.util.Arrays.copyOf(prefix, prefix.length + json.length + 2);
        System.arraycopy(json, 0, frame, prefix.length, json.length);
        frame[frame.length - 2] = frame[frame.length - 1] = '\n';
        return frame;
    }
}
