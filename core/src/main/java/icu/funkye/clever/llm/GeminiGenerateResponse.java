package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

final class GeminiGenerateResponse {
    private static final int MAX_EVENT_BYTES = 256 * 1024;
    private static final int MAX_FUNCTIONS = 128;
    private static final byte[] DONE = "[DONE]".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);

    private GeminiGenerateResponse() {}

    static ObjectNode buffered(ObjectNode chat) {
        if (chat == null
                || !chat.path("choices").isArray()
                || chat.path("choices").size() != 1) throw Failure.provider();
        var result = envelope(chat);
        var choice = chat.path("choices").get(0);
        var output = result.putArray("candidates").addObject().put("index", 0);
        var message = choice.path("message");
        var parts = output.putObject("content").put("role", "model").putArray("parts");
        text(parts, message);
        for (var tool : message.path("tool_calls")) {
            var function = tool.path("function");
            call(
                    parts,
                    callId(tool.path("id")),
                    requiredText(function.path("name")),
                    function.path("arguments").stringValue(null));
        }
        output.put("finishReason", finish(choice.path("finish_reason"), message));
        usage(result, chat.path("usage"));
        return result;
    }

    static GatewayResponse stream(GatewayResponse chat, int maxResponseBytes) {
        return GatewayResponse.stream(
                chat.status(),
                chat.headers(),
                sink -> {
                    var projector = new Stream(sink, Math.min(MAX_EVENT_BYTES, maxResponseBytes));
                    try {
                        chat.stream().produce(projector);
                        if (sink.isOpen() && !projector.ended) projector.error(502);
                    } catch (Failure invalid) {
                        chat.abortStream();
                        if (sink.isOpen() && !projector.ended) projector.error(502);
                    }
                },
                chat::abortStream);
    }

    private static ObjectNode envelope(ObjectNode chat) {
        return JSON.createObjectNode()
                .put("modelVersion", requiredText(chat.path("model")))
                .put("responseId", requiredText(chat.path("id")));
    }

    private static String requiredText(JsonNode node) {
        if (!OpenAiChatJson.nonempty(node)) throw Failure.provider();
        return node.stringValue(null);
    }

    private static String callId(JsonNode node) {
        if (!GeminiGenerateRequest.validId(node)) throw Failure.provider();
        return node.stringValue(null);
    }

    private static void text(ArrayNode parts, JsonNode message) {
        String text = message.path("content").stringValue(null);
        if (text != null && !text.isEmpty()) parts.addObject().put("text", text);
    }

    private static void call(ArrayNode parts, String id, String name, String args) {
        if (args == null) throw Failure.provider();
        var object = OpenAiChatJson.requestObject(args.getBytes(StandardCharsets.UTF_8));
        if (object == null) throw Failure.provider();
        parts.addObject()
                .putObject("functionCall")
                .put("id", id)
                .put("name", name)
                .set("args", object);
    }

    private static String finish(JsonNode reason, JsonNode message) {
        if (OpenAiChatJson.nonempty(message.path("refusal"))) return "SAFETY";
        return switch (requiredText(reason)) {
            case "stop", "tool_calls" -> "STOP";
            case "length" -> "MAX_TOKENS";
            case "content_filter" -> "SAFETY";
            default -> throw Failure.provider();
        };
    }

    private static void usage(ObjectNode result, JsonNode usage) {
        if (OpenAiTools.absent(usage)) return;
        var counts = result.putObject("usageMetadata");
        int prompt = count(usage.path("prompt_tokens"));
        int completion = count(usage.path("completion_tokens"));
        int total = count(usage.path("total_tokens"));
        var reasoning = usage.path("completion_tokens_details").path("reasoning_tokens");
        var cached = usage.path("prompt_tokens_details").path("cached_tokens");
        int thoughts = reasoning.isMissingNode() ? 0 : count(reasoning);
        int generated = Math.toIntExact(OpenAiChatJson.meteredOutput(prompt, completion, total, reasoning));
        if (thoughts > generated) throw Failure.provider();
        counts.put("promptTokenCount", prompt)
                .put("candidatesTokenCount", generated - thoughts)
                .put("totalTokenCount", total);
        if (!reasoning.isMissingNode()) counts.put("thoughtsTokenCount", thoughts);
        if (!cached.isMissingNode()) counts.put("cachedContentTokenCount", count(cached));
    }

    private static int count(JsonNode value) {
        if (!OpenAiChatJson.whole(value) || !value.canConvertToInt()) throw Failure.provider();
        return value.intValue();
    }

    private static final class Stream implements GatewayStreamSink {
        private record Function(String id, String name, StringBuilder arguments) {}

        private final GatewayStreamSink sink;
        private final int maxFrameBytes;
        private final OpenAiSseDecoder decoder;
        private final Map<Integer, Function> calls = new LinkedHashMap<>();
        private int argumentChars;
        private boolean refusal;
        private boolean ended;

        Stream(GatewayStreamSink sink, int maxFrameBytes) {
            this.sink = sink;
            this.maxFrameBytes = maxFrameBytes;
            decoder = new OpenAiSseDecoder(maxFrameBytes);
        }

        @Override
        public void write(byte[] bytes) throws Exception {
            if (ended) return;
            if (Arrays.equals(bytes, HEARTBEAT)) {
                sink.write(bytes);
                return;
            }
            ByteBuffer input = ByteBuffer.wrap(bytes);
            while (input.hasRemaining() && !ended) {
                byte[] item = decoder.next(input);
                if (item != null) project(item);
            }
        }

        @Override
        public boolean isOpen() {
            return sink.isOpen();
        }

        private void project(byte[] item) throws Exception {
            if (Arrays.equals(item, DONE)) {
                ended = true;
                return;
            }
            var chat = OpenAiChatJson.object(item);
            if (chat == null) throw Failure.provider();
            if (chat.has("error")) {
                error("upstream_timeout".equals(chat.path("error").path("code").stringValue(null)) ? 504 : 502);
                return;
            }
            if (!chat.path("choices").isArray() || chat.path("choices").size() > 1) throw Failure.provider();
            var result = envelope(chat);
            usage(result, chat.path("usage"));
            var choice = chat.path("choices").path(0);
            if (!choice.isMissingNode()) {
                var candidate = candidate(choice);
                if (candidate != null) result.putArray("candidates").add(candidate);
            }
            if (result.has("candidates") || result.has("usageMetadata")) writeFrame(result);
        }

        private ObjectNode candidate(JsonNode choice) {
            var delta = choice.path("delta");
            var item = JSON.createObjectNode().put("index", 0);
            var parts = item.putObject("content").put("role", "model").putArray("parts");
            text(parts, delta);
            refusal |= OpenAiChatJson.nonempty(delta.path("refusal"));
            for (var tool : delta.path("tool_calls")) collect(tool);
            var reason = choice.path("finish_reason");
            if (!OpenAiTools.absent(reason)) {
                if ("tool_calls".equals(reason.stringValue(null))) {
                    for (var tool : calls.values())
                        call(parts, tool.id(), tool.name(), tool.arguments().toString());
                }
                calls.clear();
                item.put("finishReason", refusal ? "SAFETY" : finish(reason, delta));
            }
            return parts.isEmpty() && !item.has("finishReason") ? null : item;
        }

        private void collect(JsonNode tool) {
            var index = tool.path("index");
            if (!OpenAiChatJson.whole(index) || !index.canConvertToInt() || index.intValue() >= MAX_FUNCTIONS)
                throw Failure.provider();
            var function = tool.path("function");
            var output = calls.computeIfAbsent(
                    index.intValue(),
                    ignored -> new Function(
                            callId(tool.path("id")), requiredText(function.path("name")), new StringBuilder()));
            String delta = function.path("arguments").stringValue(null);
            if (delta != null) {
                if (delta.length() > maxFrameBytes - argumentChars) throw Failure.provider();
                argumentChars += delta.length();
                output.arguments().append(delta);
            }
        }

        void error(int code) throws Exception {
            writeFrame(GeminiGenerateContent.error(code, null));
            ended = true;
        }

        private void writeFrame(ObjectNode data) throws Exception {
            byte[] frame = OpenAiStreamChunks.frame(JSON.writeValueAsBytes(data));
            if (frame.length > maxFrameBytes) throw Failure.provider();
            sink.write(frame);
        }
    }
}
