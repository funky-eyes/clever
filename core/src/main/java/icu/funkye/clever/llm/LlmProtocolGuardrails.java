package icu.funkye.clever.llm;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;

/** Bounded, scan-only inspection of protocol payloads whose wire representation must be preserved. */
public final class LlmProtocolGuardrails {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_TEXT = 64 * 1024;
    private static final int MAX_NODES = 20_000;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_EVENTS = 4096;
    private static final byte[] DONE = "[DONE]".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] UTF8_BOM = "\uFEFF".getBytes(StandardCharsets.UTF_8);
    private static final Set<String> PROTOCOL_METADATA = Set.of(
            "type",
            "role",
            "id",
            "index",
            "model",
            "object",
            "status",
            "finishReason",
            "finish_reason",
            "data",
            "image_url",
            "imageUrl",
            "source",
            "inlineData",
            "fileData",
            "file_id",
            "file_uri",
            "fileUri",
            "url",
            "audio",
            "signature",
            "thoughtSignature",
            "encrypted_content");
    private static final LlmExternalChatInspector.BeforeDispatch NO_CHECK = () -> {};

    private final LlmChatGuardrails rules;
    private final LlmChatGuardrails.Scope scope;
    private final LlmGuardrailBindings.Surface surface;
    private final long deadline;
    private final RequestAbortSignal abort;
    private final LlmExternalChatInspector.BeforeDispatch check;

    LlmProtocolGuardrails(
            LlmChatGuardrails rules,
            LlmChatGuardrails.Scope scope,
            LlmGuardrailBindings.Surface surface,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {
        this.rules = rules;
        this.scope = scope;
        this.surface = surface;
        this.deadline = deadline;
        this.abort = abort;
        this.check = check;
    }

    private static final class McpRuntime {
        private static final LlmChatGuardrails RULES = new LlmChatGuardrails();
    }

    public static LlmProtocolGuardrails mcp(
            LlmGuardrailBindings bindings,
            String gateway,
            String virtualServer,
            String targetTeam,
            Principal principal) {
        return mcp(bindings, McpRuntime.RULES, gateway, virtualServer, targetTeam, principal);
    }

    static LlmProtocolGuardrails mcp(
            LlmGuardrailBindings bindings,
            LlmChatGuardrails rules,
            String gateway,
            String virtualServer,
            String targetTeam,
            Principal principal) {
        var teams = principal == null ? null : principal.teams();
        List<LlmGuardrailBindings.Context> contexts;
        if (teams == null || teams.isEmpty()) {
            contexts = List.of(
                    new LlmGuardrailBindings.Context(null, null, null, List.of(), gateway, virtualServer, null));
        } else {
            // Shared routes have no selected caller team. A policy in any verified team still applies.
            if (targetTeam != null && teams.contains(targetTeam)) teams = Set.of(targetTeam);
            contexts = teams.stream()
                    .map(team ->
                            new LlmGuardrailBindings.Context(null, team, null, List.of(), gateway, virtualServer, null))
                    .toList();
        }
        var surface = LlmGuardrailBindings.Surface.MCP;
        var definitions = bindings.resolve(surface, contexts);
        return new LlmProtocolGuardrails(
                rules,
                new LlmChatGuardrails.Scope(definitions, null, null),
                surface,
                0,
                RequestAbortSignal.NONE,
                NO_CHECK);
    }

    public void mcpInput(JsonNode arguments) throws McpServiceException {
        mcpCheck(INPUT, arguments);
    }

    public void mcpOutput(JsonNode result) throws McpServiceException {
        mcpCheck(OUTPUT, result);
    }

    private void mcpCheck(LlmChatGuardrails.Direction direction, JsonNode payload) throws McpServiceException {
        try {
            inspect(direction, () -> {
                var fields = new Text();
                if (direction == INPUT) {
                    fields.json(payload, false, true);
                } else {
                    fields.json(payload.path("structuredContent"), false, true);
                    // InputRequired text is exposed too, while its upstream requestState stays opaque.
                    fields.json(payload.path("inputRequests"), false, false);
                    for (var content : payload.path("content")) {
                        fields.value(content.path("text"));
                        fields.value(content.path("title"));
                        fields.value(content.path("description"));
                        fields.value(content.path("resource").path("text"));
                    }
                }
                return fields.values;
            });
        } catch (OpenAiApi.Failure blocked) {
            var details = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("code", blocked.code)
                    .put("phase", direction == INPUT ? "input" : "output")
                    .put("retryable", false);
            throw new McpServiceException(blocked.status == 422 ? -32003 : -32603, blocked.getMessage(), details);
        }
    }

    boolean active() {
        return scope.active();
    }

    static LlmProtocolGuardrails webSocket(
            LlmChatGuardrails rules,
            LlmGuardrailBindings.Surface surface,
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route) {
        // These surfaces accept only local policies. Never offer a socket event to an embedding backend.
        return new LlmProtocolGuardrails(
                rules, rules.modelScope(surface, caller, route, null), surface, 0, RequestAbortSignal.NONE, NO_CHECK);
    }

    boolean applies(LlmChatGuardrails.Direction direction) {
        return active() && scope.applies(direction);
    }

    void realtime(LlmChatGuardrails.Direction direction, String message) {
        inspectFrame(direction, () -> {
            // Inspect the bounded, reassembled event as received. Escapes inside a stringified tool
            // argument can have a second layer. Neither projection is written back to the socket.
            String decoded = LlmChatGuardrails.decodedJsonString(message);
            if (decoded == message) return List.of(message);
            String inner = LlmChatGuardrails.decodedJsonString(decoded);
            return inner == decoded ? List.of(message, decoded) : List.of(message, decoded, inner);
        });
    }

    void funAsr(LlmChatGuardrails.Direction direction, JsonNode event) {
        inspectFrame(direction, () -> {
            var fields = new Text();
            var transcript = event.at("/payload/output/sentence/text");
            if (direction == OUTPUT
                    && "result-generated".equals(event.at("/header/event").stringValue(null))
                    && transcript.isString()) {
                fields.value(transcript);
            } else {
                fields.json(event, false, false);
            }
            return List.of(String.join("\n", fields.values));
        });
    }

    private void inspectFrame(LlmChatGuardrails.Direction direction, java.util.function.Supplier<List<String>> texts) {
        if (!active()) return;
        try {
            inspect(direction, texts);
        } catch (OpenAiApi.Failure refusal) {
            throw new FrameRefusal(refusal.status == 422);
        }
    }

    static final class FrameRefusal extends RuntimeException {
        final String code;

        private FrameRefusal(boolean blocked) {
            super(blocked ? "Content rejected by policy" : "Content inspection unavailable", null, false, false);
            code = blocked ? "content_filtered" : "guardrail_unavailable";
        }
    }

    void audioInput(OpenAiAudioUpload.Request audio) {
        inspect(INPUT, () -> {
            var form = audio.form();
            for (var part : form.parts()) {
                if ("prompt".equals(part.name())) return List.of(form.text(part, 16_384));
            }
            return List.of();
        });
    }

    void input(JsonNode body) {
        inspect(INPUT, () -> payload(body, true));
    }

    void videoInput(String prompt) {
        inspect(INPUT, () -> {
            var fields = new Text();
            fields.add(prompt);
            return fields.values;
        });
    }

    void passthroughInput(byte[] bytes, String mediaType) {
        inspect(INPUT, () -> {
            if (bytes.length == 0) return List.of();
            var fields = new Text();
            if (bytes.length > MAX_BYTES) throw new Uninspectable();
            if (JsonContentType.matches(mediaType)) {
                var json = json(bytes);
                fields.json(json, false, true);
            } else if (JsonContentType.matches(mediaType, "text/plain")) {
                fields.add(utf8(bytes));
            } else {
                throw new Uninspectable();
            }
            return fields.values;
        });
    }

    GatewayResponse output(GatewayResponse response) throws Exception {
        if (!scope.applies(OUTPUT)
                || response.status() < 200
                || response.status() >= 300
                || response.status() == 204
                || response.status() == 205) return response;
        String type = response.headers().entrySet().stream()
                .filter(header -> header.getKey().equalsIgnoreCase("content-type"))
                .map(java.util.Map.Entry::getValue)
                .findFirst()
                .orElse("");
        if (!response.streaming()) {
            inspect(OUTPUT, () -> bufferedOutput(response.body(), type));
            if (scope.enforcesOutput()) check.run();
            return response;
        }
        if (!scope.enforcesOutput()) {
            return GatewayResponse.stream(
                    response.status(),
                    response.headers(),
                    sink -> {
                        var capture = new Capture(type);
                        response.stream().produce(new GatewayStreamSink() {
                            @Override
                            public boolean isOpen() {
                                return sink.isOpen();
                            }

                            @Override
                            public void write(byte[] bytes) throws Exception {
                                capture.append(bytes);
                                sink.write(bytes);
                            }
                        });
                        inspect(OUTPUT, capture::texts);
                    },
                    response::abortStream);
        }

        var capture = new Capture(type);
        try {
            response.stream().produce(new GatewayStreamSink() {
                @Override
                public boolean isOpen() {
                    return !abort.isAborted();
                }

                @Override
                public void write(byte[] bytes) {
                    if (!capture.append(bytes)) throw new Uninspectable();
                }
            });
            inspect(OUTPUT, capture::texts);
            check.run();
            if (abort.isAborted()) throw new IOException("Request aborted");
            return new GatewayResponse(response.status(), response.headers(), capture.bytes.toByteArray());
        } catch (Uninspectable | IOException invalid) {
            rules.protocolInspectionError(scope, OUTPUT);
            throw invalid;
        } finally {
            response.abortStream();
        }
    }

    private List<String> bufferedOutput(byte[] bytes, String type) {
        if (bytes.length > MAX_BYTES) throw new Uninspectable();
        if (bytes.length == 0 && surface == LlmGuardrailBindings.Surface.PASSTHROUGH) return List.of();
        if (JsonContentType.matches(type)) return payload(json(bytes), false);
        if (surface.transcript()
                && (JsonContentType.matches(type, "text/plain")
                        || JsonContentType.matches(type, "application/x-subrip")
                        || JsonContentType.matches(type, "text/vtt"))) return List.of(utf8(bytes));
        if (surface == LlmGuardrailBindings.Surface.PASSTHROUGH && JsonContentType.matches(type, "text/plain"))
            return List.of(utf8(bytes));
        throw new Uninspectable();
    }

    private void inspect(LlmChatGuardrails.Direction direction, java.util.function.Supplier<List<String>> texts) {
        if (!scope.applies(direction)) return;
        List<String> selected;
        try {
            selected = texts.get();
        } catch (Uninspectable invalid) {
            rules.protocolInspectionError(scope, direction);
            return;
        }
        rules.inspectProtocolText(scope, direction, selected, deadline, abort, check);
    }

    private List<String> payload(JsonNode body, boolean input) {
        var text = new Text();
        if (surface == LlmGuardrailBindings.Surface.PASSTHROUGH) {
            text.json(body, false, true);
            return text.values;
        }
        if (!body.isObject()) throw new Uninspectable();
        switch (surface) {
            case MESSAGES -> {
                if (input) text.json(body.path("system"), true, false);
                text.json(required(body, input ? "messages" : "content"), true, false);
            }
            case RESPONSES -> {
                if (input) text.json(body.path("instructions"), true, false);
                text.json(required(body, input ? "input" : "output"), true, false);
            }
            case GEMINI -> {
                if (input) text.json(body.path("systemInstruction"), true, false);
                text.json(required(body, input ? "contents" : "candidates"), true, false);
            }
            case COMPLETIONS -> {
                if (input) {
                    var prompt = required(body, "prompt");
                    if (!prompt.isString()) throw new Uninspectable();
                    text.value(prompt);
                    text.value(body.path("suffix"));
                } else {
                    text.json(required(body, "choices"), true, false);
                }
            }
            case SPEECH -> {
                text.value(required(body, "input"));
                text.value(body.path("instructions"));
            }
            case IMAGE_GENERATION, IMAGE_EDITING -> text.value(required(body, "prompt"));
            case EMBEDDINGS -> text.json(required(body, "input"), false, false);
            case BATCHES, FINE_TUNING -> text.json(body, false, true);
            case AUDIO_TRANSCRIPTION, AUDIO_TRANSLATION -> {
                if (!body.path("text").isString()) throw new Uninspectable();
                text.json(body, true, false);
            }
            case RERANK -> {
                if (input) {
                    text.json(required(body, "query"), true, false);
                    text.json(required(body, "documents"), true, false);
                } else {
                    text.json(body.has("results") ? body.path("results") : required(body, "data"), true, false);
                }
            }
            default -> throw new Uninspectable();
        }
        return text.values;
    }

    private static JsonNode required(JsonNode object, String name) {
        var field = object.path(name);
        if (field.isMissingNode() || field.isNull()) throw new Uninspectable();
        return field;
    }

    private static JsonNode json(byte[] data) {
        var value = OpenAiChatJson.requestObject(data);
        if (value == null) throw new Uninspectable();
        return value;
    }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException invalid) {
            throw new Uninspectable();
        }
    }

    private final class Capture {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final String contentType;
        private boolean exceeded;

        private Capture(String contentType) {
            this.contentType = contentType;
        }

        private boolean append(byte[] chunk) {
            if (exceeded || chunk.length > MAX_BYTES - bytes.size()) {
                exceeded = true;
                return false;
            }
            bytes.writeBytes(chunk);
            return true;
        }

        private List<String> texts() {
            if (exceeded) throw new Uninspectable();
            byte[] content = bytes.toByteArray();
            if (!JsonContentType.matches(contentType, "text/event-stream")) return bufferedOutput(content, contentType);
            var decoder = new OpenAiSseDecoder(MAX_BYTES);
            var projection = new StreamProjection();
            var input = ByteBuffer.wrap(content);
            // SSE clients ignore one leading BOM. Skip it only in the inspection view.
            if (content.length >= UTF8_BOM.length
                    && Arrays.equals(content, 0, UTF8_BOM.length, UTF8_BOM, 0, UTF8_BOM.length)) {
                input.position(UTF8_BOM.length);
            }
            int events = 0;
            try {
                for (byte[] event; (event = decoder.next(input)) != null; ) {
                    if (++events > MAX_EVENTS) throw new Uninspectable();
                    projection.add(event);
                }
            } catch (OpenAiApi.Failure invalid) {
                throw new Uninspectable();
            }
            if (decoder.hasIncompleteEvent()) throw new Uninspectable();
            return projection.complete();
        }
    }

    /** Assemble text deltas by their validated block/choice indices before matching. */
    private final class StreamProjection {
        private final LinkedHashMap<String, StringBuilder> partial = new LinkedHashMap<>();
        private final Text complete = new Text();
        private int remaining = MAX_TEXT;
        private String protocol;
        private boolean terminal;

        void add(byte[] data) {
            if (Arrays.equals(data, DONE)) {
                if ("transcript".equals(protocol) && terminal) {
                    protocol = "transcript-ended";
                    return;
                }
                if (terminal || !"choices".equals(protocol)) throw new Uninspectable();
                terminal = true;
                return;
            }
            if (terminal && !"gemini".equals(protocol)) throw new Uninspectable();
            var node = json(data);
            if (!node.isObject()) throw new Uninspectable();
            String type = node.path("type").stringValue("");
            if (surface == LlmGuardrailBindings.Surface.PASSTHROUGH
                    && "ping".equals(type)
                    && node.size() == 1
                    && (protocol == null || "messages".equals(protocol))) return;
            String identified =
                    switch (surface) {
                        case MESSAGES -> "messages";
                        case RESPONSES -> "responses";
                        case GEMINI -> "gemini";
                        case COMPLETIONS -> "choices";
                        case AUDIO_TRANSCRIPTION -> "transcript";
                        case PASSTHROUGH -> {
                            if (type.startsWith("message_") || type.startsWith("content_block_")) yield "messages";
                            if (type.startsWith("response.")) yield "responses";
                            if (node.path("candidates").isArray() || "gemini".equals(protocol)) yield "gemini";
                            if (Set.of("chat.completion.chunk", "text_completion")
                                    .contains(node.path("object").asString(""))) yield "choices";
                            throw new Uninspectable();
                        }
                        default -> throw new Uninspectable();
                    };
            if (protocol != null && !protocol.equals(identified)) throw new Uninspectable();
            protocol = identified;
            switch (identified) {
                case "messages" -> messagesEvent(type, node);
                case "responses" -> responsesEvent(type, node);
                case "gemini" -> geminiEvent(node);
                case "choices" -> choicesEvent(node);
                case "transcript" -> transcriptEvent(type, node);
                default -> throw new Uninspectable();
            }
        }

        private void transcriptEvent(String type, JsonNode node) {
            switch (type) {
                case "transcript.text.delta" -> append("delta", required(node, "delta"));
                case "transcript.text.segment" -> append("segments", required(node, "text"));
                case "transcript.text.done" -> {
                    append("final", required(node, "text"));
                    terminal = true;
                }
                default -> throw new Uninspectable();
            }
        }

        private void messagesEvent(String type, JsonNode node) {
            switch (type) {
                case "content_block_start" -> {
                    var block = required(node, "content_block");
                    String key = "block:" + index(node, "index");
                    append(key, block.path("text"));
                    append(key, block.path("thinking"));
                    complete.json(block.path("input"), false, false);
                }
                case "content_block_delta" -> {
                    var delta = required(node, "delta");
                    String key = "block:" + index(node, "index");
                    append(key, delta.path("text"));
                    append(key, delta.path("thinking"));
                    append(key, delta.path("partial_json"));
                }
                case "message_stop" -> terminal = true;
                case "message_start" -> complete.json(node.path("message").path("content"), true, false);
                case "content_block_stop", "message_delta", "ping" -> {}
                default -> throw new Uninspectable();
            }
        }

        private void responsesEvent(String type, JsonNode node) {
            if (!type.startsWith("response.")) throw new Uninspectable();
            if (type.endsWith(".delta")) {
                append(
                        type
                                + ':'
                                + node.path("output_index").asInt(0)
                                + ':'
                                + node.path("content_index").asInt(0),
                        node.path("delta"));
            }
            if (type.equals("response.output_item.done")) complete.json(node.path("item"), true, false);
            if (Set.of("response.completed", "response.incomplete", "response.failed")
                    .contains(type)) {
                complete.json(required(required(node, "response"), "output"), true, false);
                terminal = true;
            }
        }

        private void geminiEvent(JsonNode node) {
            for (var candidate : node.path("candidates")) {
                String key = "candidate:" + candidate.path("index").asInt(0);
                int partIndex = 0;
                for (var part : candidate.path("content").path("parts")) {
                    append(key + ':' + partIndex++, part.path("text"));
                    complete.json(part.path("functionCall"), true, false);
                }
                terminal |= candidate.path("finishReason").isString();
            }
            if (node.path("promptFeedback").path("blockReason").isString()) terminal = true;
        }

        private void choicesEvent(JsonNode node) {
            if (!node.path("choices").isArray()) throw new Uninspectable();
            for (var choice : node.path("choices")) {
                String key = "choice:" + index(choice, "index");
                append(key, choice.path("text"));
                var delta = choice.path("delta");
                append(key, delta.path("content"));
                append(key + ":reasoning", delta.path("reasoning_content"));
                append(key + ":refusal", delta.path("refusal"));
                append(key + ":function", delta.path("function_call").path("arguments"));
                for (var tool : delta.path("tool_calls")) {
                    append(
                            key + ":tool:" + index(tool, "index"),
                            tool.path("function").path("arguments"));
                }
            }
        }

        private void append(String key, JsonNode value) {
            if (value.isMissingNode() || value.isNull()) return;
            if (!value.isString()) throw new Uninspectable();
            String text = value.stringValue();
            if (text.length() > remaining || partial.size() >= MAX_NODES && !partial.containsKey(key))
                throw new Uninspectable();
            remaining -= text.length();
            partial.computeIfAbsent(key, ignored -> new StringBuilder()).append(text);
        }

        private List<String> complete() {
            if (!terminal) throw new Uninspectable();
            for (var value : partial.values()) complete.add(value.toString());
            return List.copyOf(new java.util.LinkedHashSet<>(complete.values));
        }
    }

    private static int index(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0) throw new Uninspectable();
        return value.asInt();
    }

    private static final class Text {
        private final List<String> values = new ArrayList<>();
        private int remaining = MAX_TEXT;
        private int nodes = MAX_NODES;

        void add(String value) {
            if (value.isEmpty()) return;
            if (value.length() > remaining || values.size() == MAX_NODES) throw new Uninspectable();
            remaining -= value.length();
            values.add(value);
        }

        void value(JsonNode value) {
            if (value.isString()) add(value.stringValue());
        }

        void json(JsonNode value, boolean protocolContent, boolean structuredKeys) {
            json(value, protocolContent, structuredKeys, 0);
        }

        private void json(JsonNode value, boolean protocolContent, boolean structuredKeys, int depth) {
            if (--nodes < 0 || depth > MAX_DEPTH) throw new Uninspectable();
            if (value.isString()) add(value.stringValue());
            else if (value.isNumber() && structuredKeys) add(value.toString());
            else if (value.isArray()) {
                for (var child : value) json(child, protocolContent, structuredKeys, depth + 1);
            } else if (value.isObject()) {
                for (var entry : value.properties()) {
                    if (protocolContent && PROTOCOL_METADATA.contains(entry.getKey())) continue;
                    if (structuredKeys) add(entry.getKey());
                    boolean toolPayload = protocolContent && isToolPayload(value, entry.getKey());
                    json(entry.getValue(), protocolContent && !toolPayload, structuredKeys, depth + 1);
                }
            }
        }
    }

    private static boolean isToolPayload(JsonNode object, String field) {
        return switch (field) {
            case "input" -> "tool_use".equals(object.path("type").asString(""));
            case "args", "response" -> object.path("name").isString();
            default -> false;
        };
    }

    private static final class Uninspectable extends RuntimeException {
        private Uninspectable() {
            super(null, null, false, false);
        }
    }
}
