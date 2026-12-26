package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiResponses.matches;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;

/** One Responses stream. Retains bounded item identities and tool arguments across chunks. */
final class OpenAiResponseEvents {
    private static final int TOTAL_ARGUMENT_CHARS = 1024 * 1024;
    private static final int TOTAL_REASONING_CHARS = 1024 * 1024;

    private final String alias;
    private final OpenAiResponses.Request request;
    private final LlmUsageAttempt usage;
    private final OpenAiResponses.NativeIds idsProjection;
    private final List<Item> items = new ArrayList<>();
    private final Set<String> ids = new HashSet<>();
    private final Set<String> calls = new HashSet<>();
    private String responseId;
    private String publicResponseId;
    private long created;
    private int sequence = -1;
    private int publicSequence;
    private byte[] pendingBridgeFrame;
    private int argumentChars;
    private int reasoningChars;
    private boolean progress;
    private LlmStreamOutcome terminal;
    volatile LlmUsageStore.Counts counts;

    OpenAiResponseEvents(String alias, OpenAiResponses.Request request, LlmUsageAttempt usage) {
        this(alias, request, usage, OpenAiResponses.NativeIds.UNCHANGED);
    }

    OpenAiResponseEvents(
            String alias,
            OpenAiResponses.Request request,
            LlmUsageAttempt usage,
            OpenAiResponses.NativeIds idsProjection) {
        this.alias = alias;
        this.request = request;
        this.usage = usage;
        this.idsProjection = idsProjection;
    }

    void checkStatus(int status) {
        idsProjection.checkStatus(status);
    }

    LlmStreamOutcome terminal() {
        return terminal;
    }

    byte[] project(byte[] bytes) {
        return projectNode(OpenAiChatJson.object(bytes));
    }

    byte[] projectNode(ObjectNode source) {
        if (source == null || terminal != null) throw Failure.provider();
        var type = source.path("type");
        var number = source.path("sequence_number");
        if (!type.isTextual()
                || !number.isIntegralNumber()
                || !number.canConvertToInt()
                || number.intValue() <= sequence
                || number.intValue() == Integer.MAX_VALUE) throw Failure.provider();
        String event = type.textValue();
        if (!"response.failed".equals(event) && source.hasNonNull("error")) throw Failure.provider();
        if (responseId == null && !"response.created".equals(event)) throw Failure.provider();
        var result = JSON.createObjectNode().put("type", event).put("sequence_number", number.intValue());
        switch (event) {
            case "response.created",
                    "response.in_progress",
                    "response.completed",
                    "response.incomplete",
                    "response.failed" -> snapshot(source, result, event);
            case "response.output_item.added" -> addItem(source, result);
            case "response.output_item.done" -> doneItem(source, result);
            case "response.content_part.added", "response.content_part.done" -> contentPart(source, result, event);
            case "response.output_text.delta",
                    "response.output_text.done",
                    "response.refusal.delta",
                    "response.refusal.done",
                    "response.reasoning_text.delta",
                    "response.reasoning_text.done" -> text(source, result, event);
            case "response.function_call_arguments.delta",
                    "response.function_call_arguments.done",
                    "response.custom_tool_call_input.delta",
                    "response.custom_tool_call_input.done" -> arguments(source, result, event);
            default -> throw Failure.provider();
        }
        sequence = number.intValue();
        if (!bridgeFrames()) return frame(event, result);
        return bridgeFrame(event, result);
    }

    private byte[] bridgeFrame(String event, ObjectNode result) {
        var tools = request.bridgeTools();
        if (result.get("response") instanceof ObjectNode response) tools.response(response);
        if (result.get("item") instanceof ObjectNode item
                && OpenAiResponses.matches(item.path("type"), "function_call")) {
            var tool = tools.tool(item.path("name"));
            if (tool == null) throw Failure.provider();
            OpenAiResponsesBridgeTools.projectItem(item, tool);
        }
        if (event.startsWith("response.function_call_arguments.")) {
            var tool = tools.tool(items.get(result.path("output_index").intValue()).name);
            if (tool == null) throw Failure.provider();
            if (tool.kind() == OpenAiResponsesBridgeTools.Kind.SEARCH) return null;
            if (tool.kind() == OpenAiResponsesBridgeTools.Kind.CUSTOM) {
                if (event.endsWith(".delta")) return null;
                String input = OpenAiResponsesBridgeTools.customInput(
                        result.remove("arguments").textValue());
                result.remove("name");
                var delta = result.deepCopy()
                        .put("type", "response.custom_tool_call_input.delta")
                        .put("sequence_number", publicSequence++)
                        .put("delta", input);
                var done = result.put("type", "response.custom_tool_call_input.done")
                        .put("sequence_number", publicSequence++)
                        .put("input", input);
                pendingBridgeFrame = frame(done.get("type").textValue(), done);
                return frame(delta.get("type").textValue(), delta);
            }
            if (result.has("name")) result.put("name", tool.name());
        }
        return frame(event, result.put("sequence_number", publicSequence++));
    }

    byte[] bridgePending() {
        var pending = pendingBridgeFrame;
        pendingBridgeFrame = null;
        return pending;
    }

    private void snapshot(JsonNode src, ObjectNode dst, String event) {
        boolean first = "response.created".equals(event);
        boolean running = first || "response.in_progress".equals(event);
        String status = running ? "in_progress" : event.substring("response.".length());
        var snapshot = OpenAiResponses.envelope(src.path("response"), alias, request, status);
        var body = snapshot.body();
        String id = body.path("id").textValue();
        long timestamp = body.path("created_at").longValue();
        if (first) {
            if (responseId != null) throw Failure.provider();
            responseId = id;
            publicResponseId = idsProjection.expose().apply(id);
            created = timestamp;
        } else {
            if (!responseId.equals(id) || created != timestamp) throw Failure.provider();
            if (running) {
                if (progress || !items.isEmpty()) throw Failure.provider();
                progress = true;
            } else {
                finish(body.path("output"), status);
                counts = snapshot.counts();
                terminal = "failed".equals(status) ? UPSTREAM_ERROR : SUCCESS;
            }
        }
        dst.set("response", body.put("id", publicResponseId));
    }

    private void finish(JsonNode output, String status) {
        boolean completed = "completed".equals(status);
        if (output.size() != items.size()) throw Failure.provider();
        for (int index = 0; index < items.size(); index++) {
            Item state = items.get(index);
            JsonNode item = output.get(index);
            if (!state.matches(item) || (completed && (!state.done || !state.completed))) throw Failure.provider();
            if (state.search()) {
                var terminalStatus = item.path("status");
                if (state.completed != matches(terminalStatus, "completed")
                        || state.done && matches(terminalStatus, "in_progress")) throw Failure.provider();
                if ((state.done || !state.searchArguments.isEmpty())
                        && !state.searchArguments.equals(item.path("arguments"))) throw Failure.provider();
                continue;
            }
            if (state.done
                    && ((state.function()
                                    && !item.path(state.argumentField())
                                            .textValue()
                                            .equals(state.finalArguments))
                            || (!state.function() && item.path("content").size() != state.parts)
                            || (state.reasoning() && !state.reasoningParts.equals(item.path("content")))))
                throw Failure.provider();
        }
    }

    private void addItem(JsonNode src, ObjectNode dst) {
        var item = OpenAiResponses.item(src.path("item"), request, "in_progress");
        if (items.size() >= OpenAiResponses.MAX_ITEMS
                || index(src, "output_index") != items.size()
                || !matches(item.path("status"), "in_progress")) throw Failure.provider();
        var state = new Item(item);
        if (!ids.add(state.id)) throw Failure.provider();
        if (state.function()) {
            if (calls.size() >= request.tools().limit() || !calls.add(state.callId)) throw Failure.provider();
            if (state.search()) collectSearchArguments(state, item.path("arguments"));
            else appendArguments(state, item.path(state.argumentField()).textValue());
            if (usage != null) usage.content();
        } else if (!item.path("content").isEmpty()) {
            throw Failure.provider();
        }
        dst.put("output_index", items.size())
                .set("item", OpenAiResponses.keepNativeCustomShape(src.path("item"), item));
        items.add(state);
    }

    private void doneItem(JsonNode src, ObjectNode dst) {
        int index = index(src, "output_index");
        Item state = current(index);
        var item = OpenAiResponses.item(src.path("item"), request, "completed");
        if (!state.matches(item) || matches(item.path("status"), "in_progress")) throw Failure.provider();
        state.completed = matches(item.path("status"), "completed");
        if (state.search()) {
            collectSearchArguments(state, item.path("arguments"));
        } else if (state.function()) {
            String args = item.path(state.argumentField()).textValue();
            if (state.completed && state.finalArguments == null) throw Failure.provider();
            if (state.finalArguments == null) completeArguments(state, args);
            if (!state.finalArguments.equals(args)) throw Failure.provider();
        } else if (state.partType != null
                || state.parts != item.path("content").size()
                || (state.reasoning() && !state.reasoningParts.equals(item.path("content")))) {
            throw Failure.provider();
        }
        state.done = true;
        dst.put("output_index", index).set("item", OpenAiResponses.keepNativeCustomShape(src.path("item"), item));
    }

    private void contentPart(JsonNode src, ObjectNode dst, String event) {
        Item state = activeItem(src, dst);
        int index = index(src, "content_index");
        if (state.function() || index != state.parts || index >= OpenAiResponses.MAX_ITEMS) throw Failure.provider();
        var part = state.reasoning()
                ? OpenAiResponses.reasoningPart(src.path("part"))
                : OpenAiResponses.part(src.path("part"));
        String type = part.path("type").textValue();
        String value = part.path("refusal".equals(type) ? "refusal" : "text").textValue();
        if ("response.content_part.added".equals(event)) {
            if (state.partType != null || !value.isEmpty()) throw Failure.provider();
            state.partType = type;
        } else {
            if (!type.equals(state.partType) || !state.valueDone) throw Failure.provider();
            if (state.reasoning()) {
                if (!matchesReasoningText(state, value)) throw Failure.provider();
                state.reasoningParts.add(part);
                state.reasoningText = null;
            }
            state.partType = null;
            state.valueDone = false;
            state.parts++;
        }
        dst.put("content_index", index).set("part", part);
    }

    private void text(JsonNode src, ObjectNode dst, String event) {
        Item state = activeItem(src, dst);
        int index = index(src, "content_index");
        String type = event.substring("response.".length(), event.lastIndexOf('.'));
        if (!type.equals(state.partType) || index != state.parts || state.valueDone) throw Failure.provider();
        boolean delta = event.endsWith(".delta");
        String key = delta ? "delta" : "refusal".equals(type) ? "refusal" : "text";
        var value = src.path(key);
        if (!value.isTextual()) throw Failure.provider();
        if (state.reasoning()) {
            if (delta) appendReasoningText(state, value.textValue());
            else if (!matchesReasoningText(state, value.textValue())) throw Failure.provider();
        } else if (usage != null && !value.textValue().isEmpty()) {
            usage.content();
        }
        if (!delta) state.valueDone = true;
        dst.put("content_index", index).set(key, value);
        if ("output_text".equals(type)) dst.putArray("logprobs");
    }

    private void appendReasoningText(Item state, String value) {
        int length = value.length();
        if (length > OpenAiResponses.MAX_REASONING_CHARS - state.reasoningChars
                || length > TOTAL_REASONING_CHARS - reasoningChars) throw Failure.provider();
        if (value.isEmpty()) return;
        if (state.reasoningText == null) state.reasoningText = new StringBuilder();
        state.reasoningText.append(value);
        state.reasoningChars += length;
        reasoningChars += length;
    }

    private static boolean matchesReasoningText(Item state, String value) {
        return state.reasoningText == null ? value.isEmpty() : value.contentEquals(state.reasoningText);
    }

    private void arguments(JsonNode src, ObjectNode dst, String event) {
        Item state = activeItem(src, dst);
        boolean custom = event.startsWith("response.custom_tool_call_input.");
        if (!state.function() || state.search() || state.custom() != custom || state.finalArguments != null)
            throw Failure.provider();
        boolean delta = event.endsWith(".delta");
        String key = delta ? "delta" : state.argumentField();
        var value = src.path(key);
        if (!value.isTextual()) throw Failure.provider();
        if (delta) {
            appendArguments(state, value.textValue());
        } else {
            var name = src.path("name");
            if (!name.isMissingNode() && !matches(name, state.name)) throw Failure.provider();
            var namespace = src.path("namespace");
            if (!namespace.isMissingNode()
                    && (!namespace.isTextual() || !java.util.Objects.equals(state.namespace, namespace.textValue())))
                throw Failure.provider();
            completeArguments(state, value.textValue());
            if (!custom) dst.put("name", state.name);
        }
        dst.set(key, value);
    }

    private void appendArguments(Item state, String chunk) {
        int length = state.arguments == null ? 0 : state.arguments.length();
        if (chunk.length() > OpenAiResponses.MAX_ARGUMENT_CHARS - length
                || chunk.length() > TOTAL_ARGUMENT_CHARS - argumentChars) throw Failure.provider();
        argumentChars += chunk.length();
        if (chunk.isEmpty()) return;
        if (state.arguments == null) state.arguments = new StringBuilder();
        state.arguments.append(chunk);
    }

    private void collectSearchArguments(Item state, JsonNode arguments) {
        var previous = state.searchArguments;
        if (arguments.equals(previous)) return;
        int length = OpenAiResponses.searchArgumentBytes(arguments);
        if (length < 0 || length > TOTAL_ARGUMENT_CHARS - argumentChars || previous != null && !previous.isEmpty())
            throw Failure.provider();
        argumentChars += length;
        state.searchArguments = arguments;
    }

    private static void completeArguments(Item state, String value) {
        if (state.arguments == null ? !value.isEmpty() : !value.contentEquals(state.arguments))
            throw Failure.provider();
        state.arguments = null;
        state.finalArguments = value;
    }

    private Item activeItem(JsonNode src, ObjectNode dst) {
        int index = index(src, "output_index");
        Item state = current(index);
        if (!matches(src.path("item_id"), state.id)) throw Failure.provider();
        dst.put("output_index", index).put("item_id", state.id);
        return state;
    }

    private Item current(int index) {
        if (index >= items.size() || items.get(index).done) throw Failure.provider();
        return items.get(index);
    }

    private static int index(JsonNode source, String name) {
        var value = source.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) throw Failure.provider();
        return value.intValue();
    }

    byte[] error(boolean timeout) {
        return frame(
                "error",
                JSON.createObjectNode()
                        .put("type", "error")
                        .put("sequence_number", bridgeFrames() ? publicSequence : sequence + 1)
                        .putNull("param")
                        .put("code", timeout ? "upstream_timeout" : "upstream_error")
                        .put(
                                "message",
                                timeout
                                        ? "The model provider timed out."
                                        : "The model provider stream was interrupted."));
    }

    private boolean bridgeFrames() {
        return request.bridgeTools() != null && !request.bridgeTools().nativeWire();
    }

    private static byte[] frame(String event, ObjectNode body) {
        byte[] prefix = ("event: " + event + "\ndata: ").getBytes(StandardCharsets.US_ASCII);
        byte[] data = JSON.writeValueAsBytes(body);
        byte[] frame = java.util.Arrays.copyOf(prefix, prefix.length + data.length + 2);
        System.arraycopy(data, 0, frame, prefix.length, data.length);
        frame[frame.length - 2] = frame[frame.length - 1] = '\n';
        return frame;
    }

    private static final class Item {
        final String id;
        final String type;
        final String name;
        final String namespace;
        final String callId;
        final ArrayNode reasoningParts;
        StringBuilder reasoningText;
        int reasoningChars;
        boolean done;
        boolean completed;
        String partType;
        boolean valueDone;
        int parts;
        StringBuilder arguments;
        String finalArguments;
        JsonNode searchArguments;

        Item(ObjectNode source) {
            id = source.path("id").textValue();
            type = source.path("type").textValue();
            reasoningParts = "reasoning".equals(type) ? JSON.createArrayNode() : null;
            name = source.has("name") ? source.path("name").textValue() : null;
            namespace = source.path("namespace").stringValue(null);
            callId = source.has("call_id") ? source.path("call_id").textValue() : null;
        }

        boolean function() {
            return callId != null;
        }

        boolean custom() {
            return "custom_tool_call".equals(type);
        }

        boolean search() {
            return "tool_search_call".equals(type);
        }

        String argumentField() {
            return custom() ? "input" : "arguments";
        }

        boolean reasoning() {
            return reasoningParts != null;
        }

        boolean matches(JsonNode item) {
            return OpenAiResponses.matches(item.path("id"), id)
                    && OpenAiResponses.matches(item.path("type"), type)
                    && (!function()
                            || OpenAiResponses.matches(item.path("call_id"), callId)
                                    && (search()
                                            || OpenAiResponses.matches(item.path("name"), name)
                                                    && java.util.Objects.equals(
                                                            namespace,
                                                            item.path("namespace")
                                                                    .stringValue(null))));
        }
    }
}
