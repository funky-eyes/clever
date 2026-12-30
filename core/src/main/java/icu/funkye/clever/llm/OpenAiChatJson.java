package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

final class OpenAiChatJson {
    static final JsonMapper JSON = JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectReader READER = JSON.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
    private static final ObjectReader REQUEST_READER = READER.with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Set<String> FIELDS = Set.of(
            "model",
            "messages",
            "modalities",
            "audio",
            "temperature",
            "top_p",
            "max_tokens",
            "max_completion_tokens",
            "stop",
            "presence_penalty",
            "frequency_penalty",
            "stream",
            "stream_options",
            "tools",
            "tool_choice",
            "parallel_tool_calls",
            "functions",
            "function_call",
            "response_format",
            "reasoning_effort",
            "logprobs",
            "top_logprobs",
            "n");
    static final int MAX_CHOICES = 4;
    private static final Set<String> REASONING_EFFORTS =
            Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    private static final String[] REASONING_FIELDS = {"reasoning_content", "reasoning", "reasoning_text"};
    private static final Set<String> RESPONSE_FORMAT_FIELDS = Set.of("type", "json_schema");
    private static final Set<String> RESPONSE_SCHEMA_FIELDS = Set.of("name", "description", "schema", "strict");
    private static final Pattern RESPONSE_SCHEMA_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final int MAX_RESPONSE_FORMAT_BYTES = 64 * 1024;
    private static final Set<String> MESSAGE_FIELDS = Set.of("role", "content");
    private static final Set<String> ASSISTANT_FIELDS = Set.of("role", "content", "tool_calls", "reasoning_content");
    private static final Set<String> LEGACY_ASSISTANT_FIELDS =
            Set.of("role", "content", "function_call", "reasoning_content");
    private static final Set<String> TOOL_RESULT_FIELDS = Set.of("role", "content", "tool_call_id");
    private static final Set<String> FUNCTION_RESULT_FIELDS = Set.of("role", "content", "name");
    static final Set<String> FINISH = Set.of("stop", "length", "content_filter", "tool_calls", "function_call");

    private OpenAiChatJson() {}

    static ObjectNode object(byte[] bytes) {
        return object(bytes, READER);
    }

    /** Small SSE events can be decoded strictly without allocating an 8 KiB stream buffer per event. */
    static ObjectNode eventObject(byte[] bytes) {
        // Bound the temporary UTF-16 storage to the same 8 KiB. Read larger transcripts incrementally.
        if (bytes.length > 4096) return object(bytes);
        try (var reader = Reader.of(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)))) {
            JsonNode node = READER.readValue(reader);
            return node instanceof ObjectNode o ? o : null;
        } catch (JacksonException | IOException e) {
            return null;
        }
    }

    static ObjectNode requestObject(byte[] bytes) {
        return object(bytes, REQUEST_READER);
    }

    // Keep a single, lazily initialized scratch array below half of a 1 MiB G1 region.
    // A concurrent request uses the streaming decoder without waiting or growing the pool.
    private static final class ConversationBuffer {
        static final int MAX_BYTES = 240 * 1024;
        static final AtomicReference<char[]> AVAILABLE = new AtomicReference<>(new char[MAX_BYTES]);
    }

    static ObjectNode messagesObject(byte[] bytes) {
        return conversationObject(bytes, READER);
    }

    private static ObjectNode conversationObject(byte[] bytes, ObjectReader reader) {
        if (bytes.length < 16 * 1024 || bytes.length > ConversationBuffer.MAX_BYTES) return object(bytes, reader);
        var chars = ConversationBuffer.AVAILABLE.getAndSet(null);
        if (chars == null) return object(bytes, reader);
        var output = CharBuffer.wrap(chars);
        try {
            // UTF-8 emits at most one UTF-16 code unit per input byte. Require a complete,
            // strictly decoded document before Jackson can see any text from this request.
            var result = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes), output, true);
            if (!result.isUnderflow()) return null;
            try (var parser = reader.createParser(chars, 0, output.position())) {
                JsonNode node = reader.readValue(parser);
                return node instanceof ObjectNode o ? o : null;
            }
        } catch (JacksonException e) {
            return null;
        } finally {
            Arrays.fill(chars, 0, output.position(), '\0');
            ConversationBuffer.AVAILABLE.set(chars);
        }
    }

    private static ObjectNode object(byte[] bytes, ObjectReader parser) {
        try (var reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder())) {
            JsonNode node = parser.readValue(reader);
            return node instanceof ObjectNode o ? o : null;
        } catch (JacksonException | IOException e) {
            return null;
        }
    }

    /** {@link #losslessJsonObject(String, ObjectReader)} for model-supplied tool arguments. */
    static boolean losslessArguments(String text) {
        return losslessJsonObject(text, READER);
    }

    /** {@link #losslessJsonObject(String, ObjectReader)} for assistant message content. */
    static boolean losslessJsonContent(String text) {
        return losslessJsonObject(text, REQUEST_READER);
    }

    /**
     * True only when {@code text} is exactly one strict JSON object for {@code parser} and is losslessly UTF-8
     * encodable, including every decoded string value and property name at any depth. Nothing is rewritten; a lone
     * surrogate anywhere is declined instead of being replaced.
     */
    private static boolean losslessJsonObject(String text, ObjectReader parser) {
        if (!wellFormedUnicode(text)) return false;
        var root = object(text.getBytes(StandardCharsets.UTF_8), parser);
        return root != null && wellFormedJsonStrings(root);
    }

    /** JSON escapes can produce unpaired surrogates even when the wire bytes are valid UTF-8. */
    static boolean wellFormedJsonStrings(ObjectNode root) {
        var pending = new ArrayDeque<JsonNode>();
        pending.push(root);
        while (!pending.isEmpty()) {
            var node = pending.pop();
            if (node.isObject()) {
                for (String name : node.propertyNames()) if (!wellFormedUnicode(name)) return false;
            } else if (node.isTextual() && !wellFormedUnicode(node.textValue())) return false;
            for (var child : node) pending.push(child);
        }
        return true;
    }

    static ObjectNode request(byte[] bytes) {
        return request(bytes, false);
    }

    static ObjectNode request(byte[] bytes, boolean continuousUsage) {
        ObjectNode body = conversationObject(bytes, REQUEST_READER);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        if (body.path("functions").isNull()) body.remove("functions");
        if (body.path("function_call").isNull()) body.remove("function_call");
        if (!FIELDS.containsAll(body.propertyNames())) throw Failure.invalid(null, "Unsupported chat request field.");
        JsonNode model = body.path("model");
        if (!model.isTextual()
                || model.textValue().isBlank()
                || model.textValue().length() > 128) throw Failure.invalid("model", "Expected a model alias.");
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty())
            throw Failure.invalid("messages", "Expected a nonempty messages array.");
        OpenAiTools.validateLegacy(body);
        var legacy = OpenAiTools.legacyHistory(body);
        String pendingFunction = null;
        for (JsonNode message : messages) {
            if (message instanceof ObjectNode object
                    && textEquals(object.path("role"), "assistant")
                    && object.path("function_call").isNull()) object.remove("function_call");
            if (!message.isObject() || !validMessage(message, legacy))
                throw Failure.invalid("messages", "Invalid message content, assistant tool call or tool result.");
            if (legacy == null) continue;
            var role = message.path("role").textValue();
            if (pendingFunction != null) {
                if (!"function".equals(role)
                        || !pendingFunction.equals(message.path("name").textValue()))
                    throw Failure.invalid("messages", "A function result must follow its assistant function_call.");
                pendingFunction = null;
            } else if ("function".equals(role)) {
                throw Failure.invalid("messages", "A function result must follow its assistant function_call.");
            }
            if ("tool".equals(role) || !OpenAiTools.absent(message.path("tool_calls")))
                throw Failure.invalid("messages", "Legacy function calling cannot be mixed with tool history.");
            if ("assistant".equals(role) && !OpenAiTools.absent(message.path("function_call")))
                pendingFunction = message.path("function_call").path("name").textValue();
        }
        if (pendingFunction != null)
            throw Failure.invalid("messages", "An assistant function_call requires a matching function result.");
        var effort = body.path("reasoning_effort");
        if (effort.isNull() || textEquals(effort, "")) body.remove("reasoning_effort");
        else if (!effort.isMissingNode() && (!effort.isTextual() || !REASONING_EFFORTS.contains(effort.textValue())))
            throw Failure.invalid("reasoning_effort", "Unsupported reasoning effort.");
        OpenAiChatAudio.validateRequest(body);
        OpenAiTools.validateOptions(body);
        validateResponseFormat(body.get("response_format"));
        OpenAiChatLogprobs.validate(body);
        if (body.has("stream") && !body.get("stream").isBoolean())
            throw Failure.invalid("stream", "Expected a boolean.");
        if (body.has("stream_options")) {
            JsonNode options = body.get("stream_options");
            if (!body.path("stream").asBoolean(false)
                    || !options.isObject()
                    || !Set.of("include_usage", "continuous_usage_stats").containsAll(options.propertyNames())
                    || (options.has("include_usage")
                            && !options.get("include_usage").isBoolean()))
                throw Failure.invalid(
                        "stream_options", "Expected streaming options with an optional boolean include_usage.");
            if (options.has("continuous_usage_stats")
                    && (!continuousUsage
                            || !options.get("continuous_usage_stats").isBoolean()
                            || !supportsProgress(body)))
                throw Failure.invalid(
                        "stream_options",
                        "Continuous usage requires an enabled, single-choice Chat stream without tools or audio.");
        }
        if (body.has("n")) {
            var n = body.get("n");
            if (!whole(n) || n.longValue() < 1 || n.longValue() > MAX_CHOICES)
                throw Failure.invalid("n", "Expected one to four choices.");
            if (n.longValue() > 1 && (body.has("audio") || OpenAiChatContent.hasAudio(body.path("messages"))))
                throw Failure.invalid("n", "Multiple choices require a Chat request without audio.");
        }
        if (body.has("max_tokens") && body.has("max_completion_tokens"))
            throw Failure.invalid("max_tokens", "Specify one token limit.");
        tokens(body, "max_tokens");
        tokens(body, "max_completion_tokens");
        range(body, "temperature", 0, 2);
        range(body, "top_p", 0, 1);
        range(body, "frequency_penalty", -2, 2);
        range(body, "presence_penalty", -2, 2);
        if (body.has("stop")) validateStop(body.get("stop"));
        return body;
    }

    private static boolean supportsProgress(ObjectNode body) {
        if (body.path("n").asInt(1) != 1
                || !java.util.Collections.disjoint(
                        body.propertyNames(),
                        Set.of("tools", "tool_choice", "parallel_tool_calls", "functions", "function_call", "audio"))
                || OpenAiChatContent.hasAudio(body.path("messages"))) return false;
        for (var message : body.path("messages")) {
            if (!java.util.Collections.disjoint(message.propertyNames(), Set.of("tool_calls", "function_call"))
                    || Set.of("tool", "function").contains(message.path("role").textValue())) return false;
        }
        return true;
    }

    private static void validateResponseFormat(JsonNode format) {
        if (format == null) return;
        var type = format.path("type");
        if (!format.isObject() || !type.isTextual() || !RESPONSE_FORMAT_FIELDS.containsAll(format.propertyNames()))
            throw Failure.invalid("response_format", "Expected a text, json_object or json_schema response format.");
        switch (type.textValue()) {
            case "text", "json_object" -> {
                if (format.has("json_schema"))
                    throw Failure.invalid("response_format", "Only the json_schema format accepts a schema.");
            }
            case "json_schema" -> {
                var definition = format.path("json_schema");
                var name = definition.path("name");
                var description = definition.path("description");
                var strict = definition.path("strict");
                if (!definition.isObject()
                        || !RESPONSE_SCHEMA_FIELDS.containsAll(definition.propertyNames())
                        || !name.isTextual()
                        || !RESPONSE_SCHEMA_NAME.matcher(name.textValue()).matches()
                        || !definition.path("schema").isObject()
                        || (!description.isMissingNode() && !description.isTextual())
                        || (!strict.isMissingNode() && !strict.isNull() && !strict.isBoolean()))
                    throw Failure.invalid("response_format", "Invalid json_schema response format.");
                if (JSON.writeValueAsBytes(format).length > MAX_RESPONSE_FORMAT_BYTES)
                    throw Failure.invalid("response_format", "The response format exceeds 64 KiB.");
            }
            default ->
                throw Failure.invalid(
                        "response_format", "Expected a text, json_object or json_schema response format.");
        }
    }

    private static boolean validMessage(JsonNode message, OpenAiTools.Selection legacy) {
        var role = message.path("role");
        var content = message.path("content");
        if (!role.isTextual()) return false;
        return switch (role.textValue()) {
            case "developer", "system" ->
                MESSAGE_FIELDS.containsAll(message.propertyNames()) && OpenAiChatContent.valid(content, false);
            case "user" ->
                MESSAGE_FIELDS.containsAll(message.propertyNames()) && OpenAiChatContent.valid(content, true);
            case "tool" ->
                TOOL_RESULT_FIELDS.containsAll(message.propertyNames())
                        && OpenAiChatContent.valid(content, false)
                        && OpenAiTools.id(message.path("tool_call_id"));
            case "function" ->
                legacy != null
                        && FUNCTION_RESULT_FIELDS.containsAll(message.propertyNames())
                        && content.isTextual()
                        && wellFormedUnicode(content.textValue())
                        && legacyMessageName(message, legacy);
            case "assistant" -> {
                var calls = message.path("tool_calls");
                var functionCall = message.path("function_call");
                var reasoning = message.path("reasoning_content");
                if (legacy != null && !OpenAiTools.absent(functionCall))
                    yield LEGACY_ASSISTANT_FIELDS.containsAll(message.propertyNames())
                            && (reasoning.isMissingNode() || reasoning.isTextual())
                            && (OpenAiTools.absent(content) || OpenAiChatContent.valid(content, false))
                            && OpenAiTools.legacyCalls(functionCall, legacy);
                yield ASSISTANT_FIELDS.containsAll(message.propertyNames())
                        && (reasoning.isMissingNode() || reasoning.isTextual())
                        && (OpenAiTools.absent(calls)
                                ? OpenAiChatContent.valid(content, false)
                                        || (OpenAiTools.absent(content) && nonemptyText(reasoning))
                                : (OpenAiTools.absent(content) || OpenAiChatContent.valid(content, false))
                                        && OpenAiTools.calls(calls, null));
            }
            default -> false;
        };
    }

    private static boolean legacyMessageName(JsonNode message, OpenAiTools.Selection legacy) {
        var name = message.path("name");
        return name.isTextual() && legacy.names().contains(name.textValue());
    }

    /** A surrogate returned by codePointAt is unpaired. Valid pairs yield a supplementary code point. */
    static boolean wellFormedUnicode(String text) {
        for (int i = 0; i < text.length(); ) {
            int point = text.codePointAt(i);
            if (point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE) return false;
            i += Character.charCount(point);
        }
        return true;
    }

    static void validateStop(JsonNode value) {
        if (value.isArray() && !value.isEmpty() && value.size() <= 4) {
            for (var stop : value) checkStop(stop);
        } else checkStop(value);
    }

    private static void checkStop(JsonNode text) {
        if (!text.isTextual() || text.textValue().isEmpty())
            throw Failure.invalid("stop", "Expected one to four nonempty stop strings.");
    }

    static boolean whole(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToLong() && n.longValue() >= 0;
    }

    /** True when an optional count is absent or is a nonnegative integer equal to {@code expected}. */
    static boolean sameCountOrMissing(JsonNode value, long expected) {
        return value.isMissingNode() || whole(value) && value.longValue() == expected;
    }

    private static void tokens(ObjectNode body, String key) {
        var n = body.get(key);
        if (n != null && !(whole(n) && n.canConvertToInt() && n.intValue() > 0))
            throw Failure.invalid(key, "Expected a positive token limit.");
    }

    static void range(ObjectNode body, String key, long min, long max) {
        var n = body.get(key);
        if (n == null) return;
        if (!n.isNumber()) throw Failure.invalid(key, "Expected a numeric generation parameter.");
        var value = n.decimalValue();
        if (value.compareTo(BigDecimal.valueOf(min)) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0)
            throw Failure.invalid(key, "Generation parameter outside its supported range.");
    }

    static ObjectNode response(byte[] bytes, String alias, OpenAiTools.Selection tools) {
        return response(object(bytes), alias, tools);
    }

    static ObjectNode response(ObjectNode src, String alias, OpenAiTools.Selection tools) {
        return response(src, alias, tools, null);
    }

    static ObjectNode response(ObjectNode src, String alias, OpenAiTools.Selection tools, String audioFormat) {
        return response(src, alias, tools, audioFormat, false);
    }

    static ObjectNode response(
            ObjectNode src, String alias, OpenAiTools.Selection tools, String audioFormat, boolean logprobs) {
        return response(src, alias, tools, audioFormat, logprobs, 1);
    }

    static ObjectNode response(
            ObjectNode src,
            String alias,
            OpenAiTools.Selection tools,
            String audioFormat,
            boolean logprobs,
            int expectedChoices) {
        // A completion that also carries a top-level error member is not a successful reply.
        if (src == null
                || src.has("error")
                || !textEquals(src.path("object"), "chat.completion")
                || !nonempty(src.path("id"))
                || !nonempty(src.path("model"))
                || !whole(src.path("created"))) throw Failure.provider();
        var choices = src.path("choices");
        if (!choices.isArray()
                || choices.size() != expectedChoices
                || expectedChoices < 1
                || expectedChoices > MAX_CHOICES) throw Failure.provider();
        var result = JSON.createObjectNode()
                .put("id", src.get("id").textValue())
                .put("object", "chat.completion")
                .put("created", src.get("created").longValue())
                .put("model", alias);
        var ordered = new ObjectNode[expectedChoices];
        for (var choice : choices) {
            var index = choice.path("index");
            if (!whole(index) || index.longValue() >= expectedChoices || ordered[index.intValue()] != null)
                throw Failure.provider();
            ordered[index.intValue()] = projectChoice(choice, index.intValue(), tools, audioFormat, logprobs);
        }
        var output = result.putArray("choices");
        for (var item : ordered) output.add(item);
        var usage = src.get("usage");
        if (usage != null && !usage.isNull()) {
            copyUsage(usage, result, audioFormat != null);
            if (expectedChoices > 1 || (tools != null && tools.legacy()))
                checkChoiceTotal(reported(result.get("usage")));
        }
        return result;
    }

    static void checkChoiceTotal(LlmUsageStore.Counts counts) {
        // The provider reports one aggregate after all alternatives. Avoid overflowing a sum.
        if (counts.total() - counts.input() != counts.output()) throw Failure.provider();
    }

    private static ObjectNode projectChoice(
            JsonNode choice, int index, OpenAiTools.Selection tools, String audioFormat, boolean logprobs) {
        var msg = choice.path("message");
        var finish = choice.path("finish_reason");
        if (!finish.isTextual() || !FINISH.contains(finish.textValue()) || !textEquals(msg.path("role"), "assistant"))
            throw Failure.provider();
        var functionCall = msg.path("function_call");
        JsonNode refusal = msg.path("refusal");
        if (!OpenAiTools.absent(refusal) && !refusal.isTextual()) throw Failure.provider();
        if (!OpenAiTools.absent(functionCall)) {
            if (tools == null
                    || !tools.legacy()
                    || !textEquals(finish, "function_call")
                    || !OpenAiTools.absent(msg.path("tool_calls"))
                    || !OpenAiTools.legacyCalls(functionCall, tools)) throw Failure.provider();
            var content = msg.path("content");
            var reasoning = reasoningText(msg);
            if (!OpenAiTools.absent(content) && (!content.isTextual() || !wellFormedUnicode(content.textValue())))
                throw Failure.provider();
            if (reasoning != null && !wellFormedUnicode(reasoning.textValue())) throw Failure.provider();
            if (refusal.isTextual() && !wellFormedUnicode(refusal.textValue())) throw Failure.provider();
            var item = JSON.createObjectNode().put("index", index).put("finish_reason", "function_call");
            if (logprobs) OpenAiChatLogprobs.copy(choice, item);
            var message = item.putObject("message").put("role", "assistant");
            if (OpenAiTools.absent(content)) message.putNull("content");
            else message.set("content", content);
            message.set("function_call", functionCall);
            if (reasoning != null) message.set("reasoning_content", reasoning);
            if (refusal.isTextual()) message.set("refusal", refusal);
            return item;
        }
        if ("function_call".equals(finish.textValue())) throw Failure.provider();
        var calls = msg.path("tool_calls");
        boolean hasCalls = !OpenAiTools.absent(calls);
        if (hasCalls && (!OpenAiTools.calls(calls, tools) || tools != null && tools.legacy())
                || "tool_calls".equals(finish.textValue()) && !hasCalls
                || "stop".equals(finish.textValue()) && hasCalls) throw Failure.provider();
        JsonNode content = msg.path("content");
        JsonNode reasoning = reasoningText(msg);
        var audio = audioFormat == null
                ? null
                : OpenAiChatAudio.buffered(
                        msg.path("audio"), audioFormat, nonemptyText(refusal) || textEquals(finish, "content_filter"));
        if (!content.isTextual()
                && !(audio != null && OpenAiTools.absent(content))
                && !(hasCalls && OpenAiTools.absent(content))
                && !(reasoning != null && OpenAiTools.absent(content) && textEquals(finish, "length"))
                && !(content.isNull() && (refusal.isTextual() || "content_filter".equals(finish.textValue()))))
            throw Failure.provider();
        var item = JSON.createObjectNode().put("index", index).put("finish_reason", finish.textValue());
        if (logprobs) OpenAiChatLogprobs.copy(choice, item);
        var message = item.putObject("message").put("role", "assistant");
        if (content.isMissingNode()) message.putNull("content");
        else message.set("content", content);
        if (hasCalls) message.set("tool_calls", calls);
        if (audio != null) message.set("audio", audio);
        if (refusal.isTextual()) message.set("refusal", refusal);
        if (reasoning != null) message.set("reasoning_content", reasoning);
        return item;
    }

    static void copyUsage(JsonNode usage, ObjectNode result) {
        copyUsage(usage, result, false);
    }

    static void copyUsage(JsonNode usage, ObjectNode result, boolean audio) {
        var counts = result.putObject("usage");
        for (String name : USAGE_FIELDS) {
            var count = usage.path(name);
            if (!whole(count)) throw Failure.provider();
            counts.put(name, count.longValue());
        }
        // A total below prompt + completion undercounts the request. Both counts are nonnegative, so the
        // difference cannot overflow.
        if (counts.get("total_tokens").longValue() - counts.get("prompt_tokens").longValue()
                < counts.get("completion_tokens").longValue()) throw Failure.provider();
        var cached = usage.path("prompt_tokens_details").get("cached_tokens");
        if (cached != null && !cached.isNull()) {
            if (!whole(cached)
                    || cached.longValue() > counts.get("prompt_tokens").longValue()) throw Failure.provider();
            counts.putObject("prompt_tokens_details").put("cached_tokens", cached.longValue());
        }
        var written = usage.path("prompt_tokens_details").path("cache_write_tokens");
        long cacheRead = cached == null || cached.isNull() ? 0 : cached.longValue();
        if (whole(written) && written.longValue() <= counts.get("prompt_tokens").longValue() - cacheRead)
            counts.withObjectProperty("prompt_tokens_details").put("cache_write_tokens", written.longValue());
        var reasoning = usage.path("completion_tokens_details").path("reasoning_tokens");
        if (whole(reasoning) && reasoning.longValue() <= meteredOutput(usage))
            counts.putObject("completion_tokens_details").put("reasoning_tokens", reasoning.longValue());
        if (audio) {
            copyAudioTokens(usage, counts, "prompt_tokens");
            copyAudioTokens(usage, counts, "completion_tokens");
        }
    }

    private static void copyAudioTokens(JsonNode usage, ObjectNode counts, String parent) {
        String details = parent + "_details";
        var tokens = usage.path(details).path("audio_tokens");
        if (OpenAiTools.absent(tokens)) return;
        if (!whole(tokens) || tokens.longValue() > counts.path(parent).longValue()) throw Failure.provider();
        counts.withObjectProperty(details).set("audio_tokens", tokens);
    }

    static LlmUsageStore.Counts reported(JsonNode usage) {
        if (usage == null) return null;
        var cached = usage.path("prompt_tokens_details").get("cached_tokens");
        var written = usage.path("prompt_tokens_details").get("cache_write_tokens");
        return new LlmUsageStore.Counts(
                usage.get("prompt_tokens").longValue(),
                meteredOutput(usage),
                cached == null ? null : cached.longValue(),
                usage.get("total_tokens").longValue(),
                written == null ? null : written.longValue());
    }

    private static long meteredOutput(JsonNode usage) {
        return meteredOutput(
                usage.get("prompt_tokens").longValue(),
                usage.get("completion_tokens").longValue(),
                usage.get("total_tokens").longValue(),
                usage.path("completion_tokens_details").path("reasoning_tokens"));
    }

    /** Only fold in separate reasoning when the reported total proves it. Subtract to avoid overflow. */
    static long meteredOutput(long input, long output, long total, JsonNode reasoning) {
        long generated = total - input;
        return generated > output && whole(reasoning) && generated - output == reasoning.longValue()
                ? generated
                : output;
    }

    static boolean hasContent(JsonNode msg) {
        return nonemptyText(msg.path("content"))
                || nonemptyText(msg.path("refusal"))
                || nonemptyText(msg.path("audio").path("data"))
                || msg.has("tool_calls")
                || !OpenAiTools.absent(msg.path("function_call"));
    }

    static JsonNode reasoningText(JsonNode source) {
        for (String field : REASONING_FIELDS) {
            var text = source.path(field);
            if (nonemptyText(text)) return text;
        }
        return null;
    }

    private static boolean nonemptyText(JsonNode value) {
        return value.isTextual() && !value.textValue().isEmpty();
    }

    private static final Set<String> USAGE_FIELDS = Set.of("prompt_tokens", "completion_tokens", "total_tokens");

    static boolean textEquals(JsonNode node, String expected) {
        return node.isTextual() && expected.equals(node.textValue());
    }

    static boolean nonempty(JsonNode node) {
        return node.isTextual() && !node.textValue().isBlank();
    }
}
