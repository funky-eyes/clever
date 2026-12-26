package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.llm.OpenAiTools.absent;

/** The text and function subset of Google's v1 GenerateContent protocol. */
final class VertexGeminiWire {
    private static final Pattern FUNCTION_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_-]{0,63}");
    private static final Map<String, String> GENERATION_PARAMETERS = Map.of(
            "temperature", "temperature",
            "top_p", "topP",
            "max_tokens", "maxOutputTokens",
            "max_completion_tokens", "maxOutputTokens",
            "presence_penalty", "presencePenalty",
            "frequency_penalty", "frequencyPenalty");
    private static final Set<String> PART_FIELDS = Set.of("text", "thought", "thoughtSignature", "functionCall");
    private static final Set<String> BLOCKED =
            Set.of("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "MODEL_ARMOR");
    private static final int MAX_FUNCTIONS = 128;

    private VertexGeminiWire() {}

    static ObjectNode request(ObjectNode input, boolean functions, boolean structuredToolResults) {
        if (input == null) throw Failure.invalid("messages", "Expected a Vertex Chat request.");
        // Translate deprecated functions/function_call on a copy before any modern validation, so the caller's body
        // and the OpenAI fallback are never mutated and legacy history flows through the same tool projection.
        if (input.hasNonNull("functions")) input = OpenAiTools.legacyRequest(input.deepCopy(), false);
        if (OpenAiChatLogprobs.requested(input)) throw Failure.invalid("logprobs", "Unsupported Vertex Chat option.");
        for (var field : Set.of("audio", "reasoning_effort")) {
            if (input.has(field)) throw Failure.invalid(field, "Unsupported Vertex Chat option.");
        }
        var modalities = input.path("modalities");
        if (input.has("modalities")
                && (!modalities.isArray()
                        || modalities.size() != 1
                        || !textEquals(modalities.path(0), "text")
                        || !OpenAiChatContent.hasAudio(input.path("messages"))))
            throw Failure.invalid("modalities", "Unsupported Vertex Chat option.");
        if (!functions && input.has("tools"))
            throw Failure.invalid("tools", "This Vertex model requires native tool history.");
        if (input.has("tools")
                && !textEquals(input.path("tool_choice"), "none")
                && !input.path("parallel_tool_calls").asBoolean(true))
            throw Failure.invalid("parallel_tool_calls", "Vertex cannot enforce a single tool call.");
        var result = JSON.createObjectNode();
        var contents = result.putArray("contents");
        var system = JSON.createArrayNode();
        var pending = new LinkedHashMap<String, Pending>();
        ArrayNode reminderParts = null;
        for (var message : LlmInstructionHistory.chatMessages(input.path("messages"))) {
            String role = message.path("role").asText("");
            var content = message.path("content");
            if ("tool".equals(role)) {
                if (!functions) throw invalidHistory();
                reminderParts = null;
                toolResult(contents, pending, message, structuredToolResults);
                continue;
            }
            if (!pending.isEmpty()) throw invalidHistory();
            switch (role) {
                case "system", "developer" -> {
                    if (contents.isEmpty()) addText(system, content);
                    else {
                        var reminder = LlmInstructionHistory.reminder(content);
                        if (!reminder.isEmpty()) {
                            var last = contents.get(contents.size() - 1);
                            // Keep a Vertex functionResponse group as its own content.
                            boolean ordinaryUser = textEquals(last.path("role"), "user")
                                    && !last.path("parts").path(0).has("functionResponse");
                            reminderParts = ordinaryUser
                                    ? (ArrayNode) last.get("parts")
                                    : contents.addObject().put("role", "user").putArray("parts");
                            addText(reminderParts, reminder);
                        }
                    }
                }
                case "user" -> {
                    var parts = reminderParts != null
                            ? reminderParts
                            : contents.addObject().put("role", "user").putArray("parts");
                    addUserContent(parts, content);
                    reminderParts = null;
                }
                case "assistant" -> {
                    reminderParts = null;
                    var parts = contents.addObject().put("role", "model").putArray("parts");
                    if (!absent(content)) addText(parts, content);
                    var calls = message.path("tool_calls");
                    if (!absent(calls)) {
                        if (!functions) throw invalidHistory();
                        toolCalls(parts, calls, pending);
                    }
                    if (parts.isEmpty() || message.has("reasoning_content")) throw invalidHistory();
                }
                default -> throw invalidHistory();
            }
        }
        if (contents.isEmpty() || !pending.isEmpty()) throw invalidHistory();
        if (!system.isEmpty()) result.putObject("systemInstruction").set("parts", system);
        configure(result, input);
        addTools(result, input);
        return result;
    }

    private static Failure invalidHistory() {
        return Failure.invalid("messages", "Unsupported Vertex conversation or unresolved function call.");
    }

    private static void addText(ArrayNode parts, JsonNode content) {
        if (content.isTextual()) {
            parts.addObject().set("text", content);
            return;
        }
        if (!content.isArray() || content.isEmpty()) throw invalidHistory();
        for (var part : content) {
            if (!textEquals(part.path("type"), "text") || !part.path("text").isTextual())
                throw Failure.invalid("messages", "Vertex Chat accepts text content.");
            parts.addObject().set("text", part.get("text"));
        }
    }

    private static void addUserContent(ArrayNode parts, JsonNode content) {
        if (!content.isArray() || content.isEmpty()) {
            addText(parts, content);
            return;
        }
        for (var part : content) {
            var audio = part.path("input_audio");
            if (textEquals(part.path("type"), "input_audio") && OpenAiChatContent.validAudio(audio)) {
                String mime = textEquals(audio.path("format"), "wav") ? "audio/wav" : "audio/mpeg";
                parts.addObject().putObject("inlineData").put("mimeType", mime).set("data", audio.get("data"));
            } else if (textEquals(part.path("type"), "file")) {
                var file = part.path("file");
                String data = OpenAiResponsesMedia.inlinePdfData(
                        file.path("file_data").stringValue(null));
                if (!Set.of("file_data", "filename").containsAll(file.propertyNames()) || data == null)
                    throw Failure.invalid("messages", "Vertex Chat expects an inline PDF.");
                parts.addObject()
                        .putObject("inlineData")
                        .put("mimeType", "application/pdf")
                        .put("data", data);
            } else if (textEquals(part.path("type"), "text")
                    && part.path("text").isTextual()) {
                parts.addObject().set("text", part.get("text"));
            } else {
                throw Failure.invalid("messages", "Vertex Chat expects supported text, audio or PDF content.");
            }
        }
    }

    private static void configure(ObjectNode result, ObjectNode input) {
        var config = JSON.createObjectNode();
        LlmStructuredOutput.gemini(input.get("response_format"), config);
        for (var parameter : GENERATION_PARAMETERS.entrySet()) {
            if (input.has(parameter.getKey())) config.set(parameter.getValue(), input.get(parameter.getKey()));
        }
        var stop = input.path("stop");
        if (stop.isArray()) config.set("stopSequences", stop);
        else if (stop.isTextual()) config.putArray("stopSequences").add(stop);
        if (!config.isEmpty()) result.set("generationConfig", config);
    }

    private static void addTools(ObjectNode result, ObjectNode input) {
        if (!input.has("tools")) return;
        var definitions = result.putArray("tools").addObject().putArray("functionDeclarations");
        for (var tool : input.get("tools")) {
            var function = tool.path("function");
            if (!functionName(function.path("name")) || function.path("strict").asBoolean(false))
                throw Failure.invalid("tools", "Unsupported Vertex function declaration.");
            var declaration = definitions.addObject();
            declaration.set("name", function.get("name"));
            if (function.path("description").isTextual()) declaration.set("description", function.get("description"));
            if (function.path("parameters").isObject())
                declaration.set("parametersJsonSchema", function.get("parameters"));
        }
        var choice = input.path("tool_choice");
        if (choice.isMissingNode()) return;
        var configuration = result.putObject("toolConfig").putObject("functionCallingConfig");
        if (choice.isObject()) {
            configuration
                    .put("mode", "ANY")
                    .putArray("allowedFunctionNames")
                    .add(choice.path("function").path("name"));
        } else {
            configuration.put(
                    "mode",
                    switch (choice.asText("")) {
                        case "required" -> "ANY";
                        case "none" -> "NONE";
                        case "auto" -> "AUTO";
                        default -> throw Failure.invalid("tool_choice", "Unsupported Vertex tool choice.");
                    });
        }
    }

    private record Pending(String name, ObjectNode result) {}

    private static void toolCalls(ArrayNode parts, JsonNode calls, Map<String, Pending> pending) {
        if (!calls.isArray() || calls.isEmpty() || calls.size() > MAX_FUNCTIONS) throw invalidHistory();
        for (var call : calls) {
            var function = call.path("function");
            var args = function.path("arguments");
            if (!OpenAiTools.id(call.path("id")) || !functionName(function.path("name")) || !args.isTextual())
                throw invalidHistory();
            var arguments = OpenAiChatJson.requestObject(args.textValue().getBytes(StandardCharsets.UTF_8));
            if (arguments == null) throw invalidHistory();
            String name = function.get("name").textValue();
            if (pending.putIfAbsent(call.get("id").textValue(), new Pending(name, null)) != null)
                throw invalidHistory();
            parts.addObject().putObject("functionCall").put("name", name).set("args", arguments);
        }
    }

    private static void toolResult(
            ArrayNode contents, Map<String, Pending> pending, JsonNode message, boolean structuredToolResults) {
        String id = message.path("tool_call_id").asText("");
        var match = pending.get(id);
        if (match == null || match.result() != null) throw invalidHistory();
        var result = JSON.createObjectNode().put("name", match.name());
        var value = message.path("content");
        if (structuredToolResults) {
            if (!value.isTextual()) throw invalidHistory();
            var data = OpenAiChatJson.requestObject(value.stringValue(null).getBytes(StandardCharsets.UTF_8));
            if (data == null) throw invalidHistory();
            result.set("response", data);
        } else if (value.isTextual()) {
            result.putObject("response").set("output", value);
        } else {
            var blocks = JSON.createArrayNode();
            addText(blocks, value);
            var text = new StringBuilder();
            for (var block : blocks) text.append(block.path("text").textValue());
            result.putObject("response").put("output", text.toString());
        }
        pending.put(id, new Pending(match.name(), result));
        if (pending.values().stream().anyMatch(call -> call.result() == null)) return;
        // Vertex v1 correlates results by name and occurrence; preserve the model call order.
        var responses = contents.addObject().put("role", "user").putArray("parts");
        pending.values().forEach(call -> responses.addObject().set("functionResponse", call.result()));
        pending.clear();
    }

    static ObjectNode response(byte[] body) {
        return response(body, false);
    }

    static ObjectNode response(byte[] body, boolean legacy) {
        // Legacy callers keep fractional argument precision by parsing with the request reader.
        var root = read(body, legacy);
        var candidate = candidate(root);
        var parts = new Parts();
        String finish;
        if (candidate == null) {
            if (!promptBlocked(root)) throw Failure.provider();
            finish = "content_filter";
        } else {
            parts.read(candidate);
            finish = finish(candidate.path("finishReason"), !parts.calls.isEmpty());
            if (finish == null) throw Failure.provider();
        }
        // Legacy output has a single call per turn, emitted only as message.function_call with finish_reason
        // function_call. Validate the single-call contract and rewrite the finish before building the result.
        if (legacy && !parts.calls.isEmpty()) {
            if (parts.calls.size() != 1 || !"tool_calls".equals(finish)) throw Failure.provider();
            finish = "function_call";
        }
        String model = root.path("modelVersion").asText("");
        // The gateway replaces this marker with the authenticated alias.
        if (model.isBlank() || model.length() > 255) model = "vertex-gemini";
        var result = envelope(completionId(), Instant.now().getEpochSecond(), model, "chat.completion");
        var message = result.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", finish)
                .putObject("message")
                .put("role", "assistant");
        if ("content_filter".equals(finish) || parts.text.isEmpty() && !parts.calls.isEmpty()) {
            message.putNull("content");
        } else {
            message.put("content", parts.text.toString());
        }
        if (!"content_filter".equals(finish) && !parts.calls.isEmpty()) {
            if (legacy) message.set("function_call", parts.calls.get(0).path("function"));
            else message.set("tool_calls", parts.calls);
        }
        var usage = usage(root);
        if (usage != null) result.set("usage", usage);
        return result;
    }

    private static ObjectNode read(byte[] data, boolean legacy) {
        var root = legacy ? OpenAiChatJson.requestObject(data) : OpenAiChatJson.object(data);
        if (root == null || root.has("error")) throw Failure.provider();
        return root;
    }

    private static JsonNode candidate(ObjectNode root) {
        var candidates = root.path("candidates");
        if (candidates.isMissingNode() || candidates.isArray() && candidates.isEmpty()) return null;
        if (!candidates.isArray()
                || candidates.size() != 1
                || !candidates.get(0).isObject()) throw Failure.provider();
        var candidate = candidates.get(0);
        var index = candidate.path("index");
        if (!index.isMissingNode() && (!OpenAiChatJson.whole(index) || index.longValue() != 0))
            throw Failure.provider();
        return candidate;
    }

    private static boolean promptBlocked(ObjectNode root) {
        var reason = root.path("promptFeedback").path("blockReason");
        return reason.isTextual()
                && !"BLOCK_REASON_UNSPECIFIED".equals(reason.textValue())
                && !reason.textValue().isBlank();
    }

    private static String finish(JsonNode reason, boolean tools) {
        if (reason.isMissingNode() || textEquals(reason, "FINISH_REASON_UNSPECIFIED")) return null;
        if (!reason.isTextual()) throw Failure.provider();
        if (BLOCKED.contains(reason.textValue())) return "content_filter";
        return switch (reason.textValue()) {
            case "STOP" -> tools ? "tool_calls" : "stop";
            case "MAX_TOKENS" -> "length";
            default -> throw Failure.provider();
        };
    }

    private static boolean functionName(JsonNode name) {
        return name.isTextual() && FUNCTION_NAME.matcher(name.textValue()).matches();
    }

    private static final class Parts {
        final StringBuilder text = new StringBuilder();
        final ArrayNode calls = JSON.createArrayNode();

        void read(JsonNode candidate) {
            var content = candidate.path("content");
            if (content.isMissingNode()) return;
            if (!content.isObject()) throw Failure.provider();
            var role = content.path("role");
            if (!role.isMissingNode() && !textEquals(role, "model")) throw Failure.provider();
            var parts = content.path("parts");
            if (parts.isMissingNode()) return;
            if (!parts.isArray() || parts.size() > MAX_FUNCTIONS) throw Failure.provider();
            for (var part : parts) {
                if (!part.isObject()
                        || !PART_FIELDS.containsAll(part.propertyNames())
                        || part.has("thought") && !part.get("thought").isBoolean()
                        || part.has("thoughtSignature")
                                && !part.get("thoughtSignature").isTextual()
                        || part.has("text") && part.has("functionCall")) throw Failure.provider();
                if (part.has("text") && part.get("text").isTextual()) {
                    // Private Vertex reasoning and opaque signatures are outside the Chat wire contract.
                    if (!part.path("thought").asBoolean(false))
                        text.append(part.get("text").textValue());
                } else if (part.has("functionCall") && !part.path("thought").asBoolean(false)) {
                    readCall(part.get("functionCall"));
                } else if (part.has("text") || part.has("functionCall") || !part.has("thoughtSignature")) {
                    throw Failure.provider();
                }
            }
        }

        private void readCall(JsonNode call) {
            var args = call.path("args");
            // Only complete arguments are supported; no fragment assembly happens on this path. A call
            // carrying partialArgs is rejected, and willContinue is accepted only when absent or false.
            // Any other value (true or non-boolean) promises or implies a continuation and is rejected.
            var willContinue = call.path("willContinue");
            if (!call.isObject()
                    || !functionName(call.path("name"))
                    || call.has("partialArgs")
                    || !willContinue.isMissingNode() && (!willContinue.isBoolean() || willContinue.booleanValue())
                    || !args.isObject() && !args.isMissingNode()) throw Failure.provider();
            var target = calls.addObject().put("type", "function").put("id", "call_vertex_" + UUID.randomUUID());
            var function = target.putObject("function");
            function.set("name", call.get("name"));
            function.put("arguments", JSON.writeValueAsString(args.isObject() ? args : JSON.createObjectNode()));
        }
    }

    private static ObjectNode usage(ObjectNode root) {
        var metadata = root.path("usageMetadata");
        if (metadata.isMissingNode()) return null;
        if (!metadata.isObject()) throw Failure.provider();
        long baseInput = token(metadata, "promptTokenCount");
        long toolInput = token(metadata, "toolUsePromptTokenCount");
        long cached = token(metadata, "cachedContentTokenCount");
        long candidates = token(metadata, "candidatesTokenCount");
        long thoughts = token(metadata, "thoughtsTokenCount");
        long total = token(metadata, "totalTokenCount");
        if (!metadata.has("totalTokenCount")) return null;
        long input = baseInput + toolInput;
        long output = total - input;
        if (total < input + candidates + thoughts || cached > baseInput) throw Failure.provider();
        var usage = JSON.createObjectNode()
                .put("prompt_tokens", input)
                .put("completion_tokens", output)
                .put("total_tokens", total);
        if (cached > 0) usage.putObject("prompt_tokens_details").put("cached_tokens", cached);
        if (thoughts > 0) usage.putObject("completion_tokens_details").put("reasoning_tokens", thoughts);
        return usage;
    }

    private static long token(JsonNode metadata, String field) {
        var value = metadata.path(field);
        if (value.isMissingNode()) return 0;
        if (!OpenAiChatJson.whole(value) || !value.canConvertToInt()) throw Failure.provider();
        return value.longValue();
    }

    private static String completionId() {
        return "chatcmpl-vertex-" + UUID.randomUUID();
    }

    private static ObjectNode envelope(String id, long created, String model, String object) {
        return JSON.createObjectNode()
                .put("id", id)
                .put("created", created)
                .put("model", model)
                .put("object", object);
    }

    static final class Events implements NativeLlmProvider.Stream {
        private final OpenAiSseDecoder decoder;
        private final String id = completionId();
        private final long created = Instant.now().getEpochSecond();
        private final String model;
        private final boolean legacy;
        private int calls;
        private boolean visible;
        private String terminal;
        private ObjectNode counts;
        private JsonNode pending;

        Events(String model, int frameLimit) {
            this(model, frameLimit, false);
        }

        Events(String model, int frameLimit, boolean legacy) {
            this.decoder = new OpenAiSseDecoder(frameLimit);
            this.model = model;
            this.legacy = legacy;
        }

        @Override
        public byte[] next(ByteBuffer batch) {
            return decoder.next(batch);
        }

        @Override
        public void accept(byte[] event, Consumer<ObjectNode> emit) {
            var root = read(event, legacy);
            var usage = usage(root);
            if (usage != null) counts = usage;
            var candidate = candidate(root);
            if (candidate == null) {
                if (promptBlocked(root)) {
                    if (terminal != null || visible || pending != null) throw Failure.provider();
                    terminal = "content_filter";
                } else if (!root.has("usageMetadata")) {
                    throw Failure.provider();
                }
                return;
            }
            if (terminal != null) throw Failure.provider();
            var parts = new Parts();
            parts.read(candidate);
            // Legacy output stores the one complete native call, emitted only on the terminal frame.
            if (legacy && !parts.calls.isEmpty()) {
                if (parts.calls.size() != 1 || pending != null) throw Failure.provider();
                pending = parts.calls.get(0).path("function");
            }
            terminal = finish(candidate.path("finishReason"), calls > 0 || pending != null || !parts.calls.isEmpty());
            if (pending != null && terminal != null && !"tool_calls".equals(terminal)) throw Failure.provider();
            if ("content_filter".equals(terminal)) return;
            if (!parts.text.isEmpty() || !legacy && !parts.calls.isEmpty()) {
                var delta = JSON.createObjectNode();
                if (!visible) delta.put("role", "assistant");
                if (!parts.text.isEmpty()) delta.put("content", parts.text.toString());
                if (!legacy && !parts.calls.isEmpty()) {
                    if (parts.calls.size() > MAX_FUNCTIONS - calls) throw Failure.provider();
                    for (var call : parts.calls) ((ObjectNode) call).put("index", calls++);
                    delta.set("tool_calls", parts.calls);
                }
                emit.accept(choice(delta, null));
                visible = true;
            }
        }

        @Override
        public void end(Consumer<ObjectNode> emit) {
            if (decoder.hasIncompleteEvent() || terminal == null) throw Failure.provider();
            var delta = JSON.createObjectNode();
            if (!visible) delta.put("role", "assistant");
            String reason = terminal;
            if (pending != null) {
                // The withheld call is emitted only as one validated object on the terminal frame.
                delta.set("function_call", pending);
                reason = "function_call";
            }
            emit.accept(choice(delta, reason));
            if (counts != null) {
                var result = envelope(id, created, model, "chat.completion.chunk");
                result.putArray("choices");
                result.set("usage", counts);
                emit.accept(result);
            }
        }

        private ObjectNode choice(ObjectNode delta, String reason) {
            var result = envelope(id, created, model, "chat.completion.chunk");
            var choice = result.putArray("choices").addObject().put("index", 0);
            if (reason == null) choice.putNull("finish_reason");
            else choice.put("finish_reason", reason);
            choice.set("delta", delta);
            return result;
        }
    }
}
