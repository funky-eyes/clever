package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;
import static icu.funkye.clever.llm.OpenAiTools.absent;

final class BedrockConverse {
    private static final Pattern TOOL_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Set<String> IMAGE_TYPES = Set.of("jpeg", "png", "webp", "gif");
    private static final int MAX_PDFS_PER_MESSAGE = 5;
    private static final long MAX_PDF_BYTES = 4_500_000L;
    private static final int MAX_BLOCKS = 512;
    private static final int MAX_ARGUMENT_CHARS = 64 * 1024;

    private BedrockConverse() {}

    static ObjectNode request(ObjectNode body) {
        return request(body, false);
    }

    static ObjectNode request(ObjectNode body, boolean pdfs) {
        return request(body, pdfs, null);
    }

    static ObjectNode request(ObjectNode body, boolean pdfs, String model) {
        if (body.hasNonNull("functions")) body = legacyRequest(body);
        if (body.has("audio")
                || body.has("modalities")
                || body.has("reasoning_effort")
                || OpenAiChatLogprobs.requested(body))
            throw Failure.invalid("model", "Unsupported Bedrock Chat option.");
        for (String key : new String[] {"presence_penalty", "frequency_penalty"})
            if (body.path(key).asDouble(0) != 0)
                throw Failure.invalid(key, "Bedrock Converse does not accept this penalty.");
        if (body.path("temperature").asDouble(0) > 1)
            throw Failure.invalid("temperature", "Bedrock Converse temperature must be from zero to one.");
        if (body.has("tools")
                && body.has("parallel_tool_calls")
                && !body.get("parallel_tool_calls").asBoolean(true))
            throw Failure.invalid("parallel_tool_calls", "Bedrock Converse cannot restrict parallel tool calls.");

        var result = JSON.createObjectNode();
        var messages = result.putArray("messages");
        ArrayNode system = null;
        var pending = new HashSet<String>();
        for (var message : LlmInstructionHistory.chatMessages(body.path("messages"))) {
            var role = message.path("role").textValue();
            var content = message.path("content");
            switch (role) {
                case "system", "developer" -> {
                    if (!pending.isEmpty()) throw invalidTurn("Return each pending tool result before the next turn.");
                    if (messages.isEmpty()) {
                        if (system == null) system = result.putArray("system");
                        appendContent(system, content, false);
                    } else {
                        var reminder = LlmInstructionHistory.reminder(content);
                        if (!reminder.isEmpty()) appendContent(messageBlocks(messages, "user"), reminder, false);
                    }
                }
                case "tool" -> {
                    var callId = message.path("tool_call_id").textValue();
                    if (!pending.remove(callId)) throw invalidTurn("A tool result must refer to a pending call.");
                    var blocks = messageBlocks(messages, "user");
                    var tool = blocks.addObject().putObject("toolResult").put("toolUseId", callId);
                    appendContent(tool.putArray("content"), content, false);
                    if (tool.path("content").isEmpty()) throw invalidTurn("A Bedrock tool result needs text.");
                }
                case "user", "assistant" -> {
                    if (!pending.isEmpty()) throw invalidTurn("Return each pending tool result before the next turn.");
                    if (messages.isEmpty() && "assistant".equals(role))
                        throw invalidTurn("A Bedrock conversation must start with a user turn.");
                    if (!absent(message.path("reasoning_content")))
                        throw invalidTurn("Bedrock cannot replay unsigned reasoning content.");
                    var blocks = messageBlocks(messages, role);
                    int before = blocks.size();
                    appendContent(blocks, content, "user".equals(role), pdfs);
                    for (var call : message.path("tool_calls")) appendCall(blocks, call, pending);
                    if (blocks.size() == before) throw invalidTurn("A Bedrock message needs content.");
                }
                default -> throw invalidTurn("Unsupported Bedrock message role.");
            }
        }
        if (messages.isEmpty() || !pending.isEmpty())
            throw invalidTurn("Expected a Bedrock conversation with all tool results.");
        if (pdfs) checkDocumentMessages(messages);
        if (system != null && system.isEmpty()) result.remove("system");
        inferenceConfig(body, result);
        tools(body, result);
        // Keep the same Bedrock media, history and tool validation on the buffered Claude wire.
        if (LlmStructuredOutput.bufferedClaude(body, model)) return LlmStructuredOutput.messages(body, model);
        LlmStructuredOutput.converse(body.get("response_format"), model, result);
        return result;
    }

    /**
     * Converts deprecated Chat {@code functions} / {@code function_call} into modern {@code tools} on a copy before the
     * Converse mapping runs. Converse cannot guarantee strict arguments, so a strict declaration is refused even when
     * {@code function_call} is {@code "none"} and nothing would enforce it; the modern path handles the rest.
     */
    private static ObjectNode legacyRequest(ObjectNode body) {
        for (var function : body.path("functions"))
            if (function.path("strict").asBoolean(false))
                throw Failure.invalid("tools", "Bedrock Converse cannot guarantee strict function arguments.");
        // Synthesized call_legacy_N ids satisfy the Converse tool id rule.
        return OpenAiTools.legacyRequest(body.deepCopy(), false);
    }

    private static ArrayNode messageBlocks(ArrayNode messages, String role) {
        if (!messages.isEmpty()) {
            var last = messages.get(messages.size() - 1);
            if (textEquals(last.path("role"), role)) return (ArrayNode) last.get("content");
        }
        return messages.addObject().put("role", role).putArray("content");
    }

    private static void appendContent(ArrayNode blocks, JsonNode content, boolean user) {
        appendContent(blocks, content, user, false);
    }

    private static void appendContent(ArrayNode blocks, JsonNode content, boolean user, boolean pdfs) {
        if (content.isTextual()) appendText(blocks, content);
        else
            for (var part : content) {
                if (textEquals(part.path("type"), "text")) appendText(blocks, part.path("text"));
                else if (user && textEquals(part.path("type"), "image_url"))
                    inlineImage(blocks, part.path("image_url"));
                else if (user && pdfs && textEquals(part.path("type"), "file")) inlinePdf(blocks, part.path("file"));
                else throw invalidTurn("Unsupported Bedrock message content.");
            }
    }

    private static void inlinePdf(ArrayNode blocks, JsonNode file) {
        String encoded = file.path("file_data").stringValue(null);
        String data = OpenAiResponsesMedia.inlinePdfData(encoded);
        if (data == null || !Set.of("file_data", "filename").containsAll(file.propertyNames()))
            throw invalidTurn("Bedrock requires inline PDF data.");
        if (OpenAiResponsesMedia.pdfBytes(encoded) > MAX_PDF_BYTES)
            throw invalidTurn("A Bedrock PDF exceeds the document byte limit.");
        // Converse passes document names to the model. Never accept instructions from a filename.
        String name = "Document " + (blocks.size() + 1);
        blocks.addObject()
                .putObject("document")
                .put("format", "pdf")
                .put("name", name)
                .putObject("source")
                .put("bytes", data);
    }

    private static void checkDocumentMessages(ArrayNode messages) {
        for (var message : messages) {
            var blocks = (ArrayNode) message.path("content");
            int documents = 0;
            boolean hasText = false;
            for (var block : blocks) {
                if (block.has("document")) documents++;
                if (!block.path("text").stringValue("").isBlank()) hasText = true;
            }
            if (documents > MAX_PDFS_PER_MESSAGE)
                throw invalidTurn("A Bedrock user message can carry up to five PDFs.");
            if (documents > 0 && !hasText) blocks.addObject().put("text", ".");
        }
    }

    private static void appendText(ArrayNode blocks, JsonNode text) {
        if (!text.textValue().isEmpty()) blocks.addObject().set("text", text);
    }

    private static void inlineImage(ArrayNode blocks, JsonNode image) {
        String url = image.path("url").textValue();
        int marker = url.indexOf(";base64,");
        if (!url.startsWith("data:image/") || marker < 0) throw invalidTurn("Bedrock images must be inline data URLs.");
        var format = url.substring("data:image/".length(), marker);
        if (!IMAGE_TYPES.contains(format)) throw invalidTurn("Unsupported Bedrock image format.");
        blocks.addObject()
                .putObject("image")
                .put("format", format)
                .putObject("source")
                .put("bytes", url.substring(marker + ";base64,".length()));
    }

    private static void appendCall(ArrayNode blocks, JsonNode call, Set<String> pending) {
        var id = call.path("id");
        var function = call.path("function");
        var arguments = OpenAiChatJson.requestObject(
                function.path("arguments").textValue().getBytes(StandardCharsets.UTF_8));
        if (!toolId(id) || arguments == null || !pending.add(id.textValue()))
            throw invalidTurn("Bedrock tool calls require valid distinct IDs and object arguments.");
        var use = blocks.addObject().putObject("toolUse").put("toolUseId", id.textValue());
        use.set("name", function.path("name"));
        use.set("input", arguments);
    }

    private static void inferenceConfig(ObjectNode body, ObjectNode result) {
        var config = JSON.createObjectNode();
        var max = body.has("max_completion_tokens") ? body.get("max_completion_tokens") : body.get("max_tokens");
        if (max != null) config.set("maxTokens", max);
        if (body.has("temperature")) config.set("temperature", body.get("temperature"));
        if (body.has("top_p")) config.set("topP", body.get("top_p"));
        var stop = body.path("stop");
        if (stop.isArray()) {
            if (stop.size() > 4) throw Failure.invalid("stop", "Bedrock supports up to four stop sequences.");
            if (!stop.isEmpty()) config.set("stopSequences", stop);
        } else if (stop.isTextual()) config.putArray("stopSequences").add(stop);
        if (!config.isEmpty()) result.set("inferenceConfig", config);
    }

    private static void tools(ObjectNode body, ObjectNode result) {
        var choice = body.path("tool_choice");
        if (!body.has("tools") || textEquals(choice, "none")) return;
        var config = result.putObject("toolConfig");
        var tools = config.putArray("tools");
        for (var tool : body.path("tools")) {
            var function = tool.path("function");
            if (function.path("strict").asBoolean(false))
                throw Failure.invalid("tools", "Bedrock Converse cannot guarantee strict function arguments.");
            var spec = tools.addObject().putObject("toolSpec").set("name", function.path("name"));
            if (function.path("description").isTextual()
                    && !function.path("description").textValue().isEmpty())
                spec.set("description", function.path("description"));
            var parameters = function.path("parameters");
            if (!parameters.isObject()) parameters = JSON.createObjectNode().put("type", "object");
            spec.putObject("inputSchema").set("json", parameters);
        }
        if (textEquals(choice, "required")) config.putObject("toolChoice").putObject("any");
        else if (choice.isObject())
            config.putObject("toolChoice")
                    .putObject("tool")
                    .set("name", choice.path("function").path("name"));
        else if (textEquals(choice, "auto")) config.putObject("toolChoice").putObject("auto");
    }

    /**
     * Translates a buffered Converse reply. Legacy Chat {@code functions} requests carry at most one call, surfaced as
     * {@code message.function_call} with a {@code function_call} finish; a {@code tool_use} stop without a call, a
     * second call, or a mismatched stop reason is refused rather than reshaped.
     */
    static ObjectNode response(byte[] body, boolean legacy) {
        // Legacy exact decimals must survive translation; plain requests keep the lenient parser.
        var src = legacy ? OpenAiChatJson.requestObject(body) : OpenAiChatJson.object(body);
        if (src == null || src.hasNonNull("error")) throw Failure.provider();
        var message = src.path("output").path("message");
        if (!textEquals(message.path("role"), "assistant")
                || !message.path("content").isArray()) throw Failure.provider();
        var result = envelope("chat.completion", id(), Instant.now().getEpochSecond(), "bedrock");
        String finish = finishReason(src.path("stopReason"));
        var choice = result.putArray("choices").addObject().put("index", 0).put("finish_reason", finish);
        var out = choice.putObject("message").put("role", "assistant");
        var text = new StringBuilder();
        var reasoning = new StringBuilder();
        var calls = JSON.createArrayNode();
        for (var block : message.path("content")) {
            if (!block.isObject() || block.size() != 1) throw Failure.provider();
            if (block.path("text").isTextual()) text.append(block.path("text").textValue());
            else if (block.path("toolUse").isObject()) responseCall(calls, block.path("toolUse"));
            else if (block.path("reasoningContent").isObject())
                appendReasoning(reasoning, block.path("reasoningContent"));
            else throw Failure.provider();
        }
        if (legacy && (!calls.isEmpty() || "tool_calls".equals(finish))) {
            // Exactly one call with a native tool_use stop; plain replies keep their own stop reason.
            if (calls.size() != 1 || !"tool_calls".equals(finish)) throw Failure.provider();
            out.set("function_call", calls.get(0).path("function"));
            choice.put("finish_reason", "function_call");
        } else if (!calls.isEmpty()) out.set("tool_calls", calls);

        if (text.isEmpty()
                && (!calls.isEmpty()
                        || "content_filter".equals(finish)
                        || !reasoning.isEmpty() && "length".equals(finish))) out.putNull("content");
        else out.put("content", text.toString());
        if (!reasoning.isEmpty()) out.put("reasoning_content", reasoning.toString());
        addUsage(result, src.path("usage"));
        return result;
    }

    private static void responseCall(ArrayNode calls, JsonNode use) {
        var id = use.path("toolUseId");
        var name = use.path("name");
        var input = use.path("input");
        if (!toolId(id) || !name.isTextual() || !input.isObject()) throw Failure.provider();
        calls.addObject()
                .put("id", id.textValue())
                .put("type", "function")
                .putObject("function")
                .put("name", name.textValue())
                .put("arguments", JSON.writeValueAsString(input));
    }

    private static void addUsage(ObjectNode result, JsonNode usage) {
        if (absent(usage)) return;
        var input = usage.path("inputTokens");
        var output = usage.path("outputTokens");
        var total = usage.path("totalTokens");
        if (!whole(input)
                || !whole(output)
                || !whole(total)
                || output.longValue() > total.longValue()
                || input.longValue() > total.longValue() - output.longValue()) throw Failure.provider();
        result.putObject("usage")
                .put("prompt_tokens", input.longValue())
                .put("completion_tokens", output.longValue())
                .put("total_tokens", total.longValue());
    }

    private static String finishReason(JsonNode reason) {
        if (!reason.isTextual()) throw Failure.provider();
        return switch (reason.textValue()) {
            case "end_turn", "stop_sequence" -> "stop";
            case "max_tokens", "model_context_window_exceeded" -> "length";
            case "tool_use" -> "tool_calls";
            case "guardrail_intervened", "content_filtered" -> "content_filter";
            default -> throw Failure.provider();
        };
    }

    private static boolean toolId(JsonNode id) {
        return id.isTextual() && TOOL_ID.matcher(id.textValue()).matches();
    }

    private static void appendReasoning(StringBuilder out, JsonNode reasoning) {
        var text = reasoning.path("reasoningText").path("text");
        if (text.isTextual()) out.append(text.textValue());
        else if (!reasoning.path("redactedContent").isTextual()
                && !reasoning.path("reasoningText").isObject()) throw Failure.provider();
    }

    private static ObjectNode envelope(String object, String id, long created, String model) {
        return JSON.createObjectNode()
                .put("object", object)
                .put("id", id)
                .put("created", created)
                .put("model", model);
    }

    private static String id() {
        return "chatcmpl-" + UUID.randomUUID();
    }

    private static Failure invalidTurn(String message) {
        return Failure.invalid("messages", message);
    }

    static final class Stream implements NativeLlmProvider.Stream {
        private final BedrockEventStream wire;
        private final String model;
        private final String id = BedrockConverse.id();
        private final long created = Instant.now().getEpochSecond();
        private final boolean legacy;
        private int nextBlock;
        private boolean blockOpen;
        private int toolIndex = -1;
        private int tools;
        private StringBuilder toolArguments;
        private boolean started;
        private boolean stopped;
        private boolean metadata;
        /** Legacy: the single pending call ({@code name}, then {@code arguments} at block stop), withheld until a valid end(). */
        private ObjectNode pendingCall;

        private ObjectNode heldUsage;

        Stream(String model, int frameLimit, boolean legacy) {
            this.model = model;
            this.legacy = legacy;
            wire = new BedrockEventStream(frameLimit);
        }

        @Override
        public byte[] next(ByteBuffer batch) {
            return wire.next(batch);
        }

        @Override
        public void accept(byte[] event, Consumer<ObjectNode> emit) {
            var decoded = BedrockEventStream.event(event);
            var body = decoded.body();
            switch (decoded.type()) {
                case "messageStart" -> {
                    if (started || !textEquals(body.path("role"), "assistant")) throw Failure.provider();
                    started = true;
                    emit.accept(chunk(JSON.createObjectNode().put("role", "assistant"), null));
                }
                case "contentBlockStart" -> start(body, emit);
                case "contentBlockDelta" -> delta(body, emit);
                case "contentBlockStop" -> stop(body);
                case "messageStop" -> {
                    if (!started || stopped || blockOpen) throw Failure.provider();
                    var finish = finishReason(body.path("stopReason"));
                    // Legacy: a call must end in tool_use, and tool_use must have produced exactly one complete call.
                    if (legacy && (pendingCall != null) != "tool_calls".equals(finish)) throw Failure.provider();
                    stopped = true;
                    // A legacy pending call emits its finish in end() with the single function_call delta.
                    if (pendingCall == null) emit.accept(chunk(JSON.createObjectNode(), finish));
                }
                case "metadata" -> {
                    if (!stopped || metadata) throw Failure.provider();
                    metadata = true;
                    var info = envelope("chat.completion.chunk", id, created, model);
                    info.putArray("choices");
                    addUsage(info, body.path("usage"));
                    if (info.has("usage")) {
                        if (pendingCall != null) heldUsage = info;
                        else emit.accept(info);
                    }
                }
                default -> throw Failure.provider();
            }
        }

        private void start(ObjectNode body, Consumer<ObjectNode> emit) {
            int index = block(body);
            if (blockOpen || index != nextBlock) throw Failure.provider();
            blockOpen = true;
            var start = body.path("start");
            var tool = start.path("toolUse");
            if (start.isObject() && start.isEmpty()) return;
            if (!start.isObject()
                    || start.size() != 1
                    || !tool.isObject()
                    || !toolId(tool.path("toolUseId"))
                    || !tool.path("name").isTextual()) throw Failure.provider();
            toolArguments = new StringBuilder();
            toolIndex = tools++;
            if (legacy) {
                // Legacy exposes a single call; a second tool block, even after a complete one, is refused.
                if (pendingCall != null) throw Failure.provider();
                pendingCall = JSON.createObjectNode().set("name", tool.path("name"));
                return;
            }
            var delta = JSON.createObjectNode();
            delta.putArray("tool_calls")
                    .addObject()
                    .put("index", toolIndex)
                    .put("id", tool.path("toolUseId").textValue())
                    .put("type", "function")
                    .putObject("function")
                    .set("name", tool.path("name"));
            emit.accept(chunk(delta, null));
        }

        private void delta(ObjectNode body, Consumer<ObjectNode> emit) {
            if (block(body) != nextBlock) throw Failure.provider();
            var input = body.path("delta");
            if (!input.isObject() || input.size() != 1) throw Failure.provider();
            blockOpen = true;
            var delta = JSON.createObjectNode();
            if (toolIndex >= 0) {
                var arguments = input.path("toolUse").path("input");
                if (!arguments.isTextual()
                        || toolArguments.length()
                                > MAX_ARGUMENT_CHARS - arguments.textValue().length()) throw Failure.provider();
                toolArguments.append(arguments.textValue());
                // Legacy tool fragments are withheld entirely at the native layer.
                if (legacy) return;
                delta.putArray("tool_calls")
                        .addObject()
                        .put("index", toolIndex)
                        .putObject("function")
                        .set("arguments", arguments);
            } else if (input.path("text").isTextual()) delta.set("content", input.path("text"));
            else if (input.path("reasoningContent").isObject()) {
                var reasoning = input.path("reasoningContent");
                if (reasoning.path("text").isTextual()) delta.set("reasoning_content", reasoning.path("text"));
                else if (!reasoning.path("signature").isTextual()
                        && !reasoning.path("redactedContent").isTextual()) throw Failure.provider();
            } else throw Failure.provider();
            if (!delta.isEmpty()) emit.accept(chunk(delta, null));
        }

        private void stop(ObjectNode body) {
            if (block(body) != nextBlock || !blockOpen) throw Failure.provider();
            if (toolArguments != null) {
                String arguments = toolArguments.toString();
                if (OpenAiChatJson.object(arguments.getBytes(StandardCharsets.UTF_8)) == null) throw Failure.provider();
                if (legacy) pendingCall.put("arguments", arguments);
            }
            toolIndex = -1;
            toolArguments = null;
            blockOpen = false;
            nextBlock++;
        }

        private int block(ObjectNode body) {
            var index = body.path("contentBlockIndex");
            if (!started || stopped || !whole(index) || index.longValue() >= MAX_BLOCKS) throw Failure.provider();
            return index.intValue();
        }

        private ObjectNode chunk(ObjectNode delta, String finish) {
            var result = envelope("chat.completion.chunk", id, created, model);
            var choice = result.putArray("choices").addObject().put("index", 0);
            choice.set("delta", delta);
            if (finish == null) choice.putNull("finish_reason");
            else choice.put("finish_reason", finish);
            return result;
        }

        @Override
        public void end(Consumer<ObjectNode> emit) {
            if (!wire.ended() || !stopped) throw Failure.provider();
            if (pendingCall == null) return;
            // Only after binary framing and the native terminal: one complete delta, then deferred usage.
            var function = pendingCall;
            pendingCall = null;
            var delta = JSON.createObjectNode();
            delta.set("function_call", function);
            emit.accept(chunk(delta, "function_call"));
            if (heldUsage != null) emit.accept(heldUsage);
        }
    }
}
