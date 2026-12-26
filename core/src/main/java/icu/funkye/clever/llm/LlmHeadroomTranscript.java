package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Projects only eligible text slots back into a copy of the validated caller history. */
record LlmHeadroomTranscript(ObjectNode source, Wire wire, List<Slot> slots, int frozen) {
    static final String RETRIEVE = "headroom_retrieve";
    static final String MARKER = "<<ccr:";
    // Match the complete marker, including optional offload metadata, before binding any receipt ID.
    private static final Pattern RETRIEVAL_MARKER = Pattern.compile(
            MARKER + "([a-zA-Z0-9_-]{1,128})(?:[, ][^<>\\r\\n]++)?>>|(?<![a-zA-Z0-9_-])hash=([a-zA-Z0-9_-]{1,128})\\]");
    private static final List<String> IDENTITY = List.of("role", "type", "id", "call_id", "tool_call_id", "name");
    private static final Set<String> TEXT_PARTS = Set.of("text", "input_text", "output_text");

    enum Wire {
        CHAT("messages", "messages"),
        MESSAGES("messages", "messages"),
        RESPONSES("input", "openai_responses");

        final String history;
        final String shape;

        Wire(String history, String shape) {
            this.history = history;
            this.shape = shape;
        }
    }

    static LlmHeadroomTranscript of(ObjectNode source, Wire wire, boolean preserveToolResults) {
        var rows = source.path(wire.history);
        var slots = new ArrayList<Slot>();
        if (!rows.isArray()
                || source.hasNonNull("cache_control")
                || wire == Wire.RESPONSES && (source.has("reasoning") || OpenAiResponses.hasReasoningHistory(rows)))
            return new LlmHeadroomTranscript(source, wire, slots, 0);

        int latestUser = -1;
        int frozen = 0;
        Set<String> pinned = new HashSet<>();
        boolean foundToolCalls = false;
        for (int index = rows.size() - 1; index >= 0; index--) {
            var row = rows.get(index);
            if (frozen == 0 && cacheBreakpoint(row)) frozen = index + 1;
            if (latestUser < 0 && isUser(row)) latestUser = index;
            // Keep every result belonging to the latest call group, including adjacent Responses calls.
            if (!foundToolCalls
                    && ("assistant".equals(row.path("role").stringValue(null))
                            || "function_call".equals(row.path("type").stringValue(null)))) {
                int first = index;
                if (wire == Wire.RESPONSES
                        && "function_call".equals(row.path("type").stringValue(null))) {
                    while (first > 0
                            && "function_call"
                                    .equals(rows.path(first - 1).path("type").stringValue(null))) first--;
                }
                for (int call = first; call <= index; call++) pinCalls(rows.path(call), pinned);
                foundToolCalls = !pinned.isEmpty();
            }
        }

        for (int index = 0; index < frozen; index++) pinCalls(rows.path(index), pinned);
        for (int index = frozen; index < latestUser; index++) {
            var row = rows.get(index);
            String path = "/" + index;
            String role = row.path("role").asText("");
            if ("function_call_output".equals(row.path("type").stringValue(null))) {
                if (!pinned.contains(row.path("call_id").asText("")))
                    addText(slots, row.path("output"), path + "/output");
            } else if ("user".equals(role)
                    || "tool".equals(role)
                            && !preserveToolResults
                            && !pinned.contains(row.path("tool_call_id").asText(""))) {
                var content = row.path("content");
                addText(slots, content, path + "/content");
                if (wire == Wire.MESSAGES && content.isArray()) {
                    for (int part = 0; part < content.size(); part++) {
                        var block = content.path(part);
                        if ("tool_result".equals(block.path("type").stringValue(null))
                                && !pinned.contains(block.path("tool_use_id").asText("")))
                            addText(slots, block.path("content"), path + "/content/" + part + "/content");
                    }
                }
            }
        }
        return new LlmHeadroomTranscript(source, wire, slots, frozen);
    }

    ObjectNode payload(String model, boolean redrive) {
        var payload = JSON.createObjectNode().put("model", model);
        var config = payload.putObject("config").put("frozen_message_count", frozen);
        if (redrive) config.put("mode", "ccr");
        payload.putObject("gateway")
                .put("can_redrive", redrive)
                .put("can_relay_response", false)
                .put("session_affinity", true);
        var original = source.path(wire.history);
        var history = compressionShape(original, redrive);
        for (var slot : slots) slot.write(history, original.at(slot.path()).asText());
        if (redrive && wire == Wire.RESPONSES) payload.set("messages", responsesAsChat(history));
        else payload.set(wire.history, history);
        if (wire == Wire.MESSAGES) payload.put("system", "");
        if (source.has("stream")) payload.set("stream", source.get("stream"));
        return payload;
    }

    // Build a separate wire view. Only slots that project() can copy back receive original text.
    private static ArrayNode compressionShape(JsonNode original, boolean redrive) {
        var rows = JSON.createArrayNode();
        for (var item : original) {
            var row = rows.addObject();
            for (String key : IDENTITY) {
                if (item.path(key).isTextual()) row.set(key, item.get(key));
            }
            switch (item.path("type").asText("")) {
                case "function_call" -> row.put("arguments", "{}");
                case "function_call_output" -> row.put("output", ".");
                default -> {
                    if (item.has("content")) row.set("content", placeholder(item.path("content"), redrive));
                    if (item.has("tool_calls")) {
                        var calls = row.putArray("tool_calls");
                        for (var call : item.path("tool_calls")) {
                            var target = calls.addObject()
                                    .put("type", "function")
                                    .put("id", call.path("id").asText());
                            target.set("function", functionPlaceholder(call.path("function")));
                        }
                    } else if (item.has("function_call")) {
                        row.set("function_call", functionPlaceholder(item.path("function_call")));
                    } else if (!item.hasNonNull("content")) {
                        row.put("content", ".");
                    }
                }
            }
        }
        return rows;
    }

    private static ObjectNode functionPlaceholder(JsonNode call) {
        return JSON.createObjectNode().put("name", call.path("name").asText()).put("arguments", "{}");
    }

    private static JsonNode placeholder(JsonNode value, boolean redrive) {
        if (!value.isArray())
            return value.isNull() ? value : JSON.getNodeFactory().stringNode(".");
        var blocks = JSON.createArrayNode();
        for (var part : value) {
            var block = blocks.addObject();
            String type = part.path("type").asText("");
            switch (type) {
                case "tool_use" ->
                    block.put("type", type)
                            .put("name", part.path("name").asText())
                            .put("id", part.path("id").asText())
                            .putObject("input");
                case "tool_result" ->
                    block.put("type", type)
                            .put("tool_use_id", part.path("tool_use_id").asText())
                            .set("content", placeholder(part.path("content"), redrive));
                case "refusal" -> {
                    if (redrive) block.put("type", "text").put("text", ".");
                    else block.put("type", type).put("refusal", ".");
                }
                case "input_text", "output_text" -> block.put("type", type).put("text", ".");
                default -> block.put("type", "text").put("text", ".");
            }
        }
        return blocks;
    }

    ObjectNode project(JsonNode offered, boolean responsesAsChat, Set<String> hashes) {
        var history = source.path(wire.history);
        var expected = responsesAsChat ? responsesAsChat(history) : history;
        if (!offered.isArray() || expected.size() != offered.size()) throw LlmHeadroom.invalid();
        for (int index = 0; index < expected.size(); index++) {
            if (!sameIdentity(expected.get(index), offered.get(index))) throw LlmHeadroom.invalid();
            if (wire == Wire.MESSAGES) checkResultBindings(expected.get(index), offered.get(index));
        }
        ObjectNode result = null;
        var unbound = new HashSet<>(hashes);
        for (var slot : slots) {
            String before = history.at(slot.path()).stringValue(null);
            String path = responsesAsChat ? slot.responsesChatPath() : slot.path();
            String after = offered.at(path).stringValue(null);
            if (after == null || !StandardCharsets.UTF_8.newEncoder().canEncode(after)) throw LlmHeadroom.invalid();
            if (after.equals(before)) continue;
            if (hashes.isEmpty() && after.contains(MARKER)) throw LlmHeadroom.invalid();
            if (!after.isBlank() && after.length() < before.length()) {
                if (result == null) result = source.deepCopy();
                slot.write(result.path(wire.history), after);
                if (!unbound.isEmpty()) bindMarkers(unbound, after);
            }
        }
        if (!unbound.isEmpty()) throw LlmHeadroom.invalid();
        return result == null || JSON.writeValueAsBytes(result).length >= JSON.writeValueAsBytes(source).length
                ? source
                : result;
    }

    private static void bindMarkers(Set<String> unbound, String text) {
        var matches = RETRIEVAL_MARKER.matcher(text);
        while (matches.find()) {
            String id = matches.group(1);
            unbound.remove(id == null ? matches.group(2) : id);
            if (unbound.isEmpty()) return;
        }
    }

    static ArrayNode responsesAsChat(JsonNode history) {
        var messages = JSON.createArrayNode();
        for (var item : history) {
            switch (item.path("type").asText("")) {
                case "function_call" -> {
                    var row = messages.addObject().put("role", "assistant").putNull("content");
                    var call = row.putArray("tool_calls").addObject().put("type", "function");
                    call.set("id", item.get("call_id"));
                    var function = call.putObject("function");
                    function.set("name", item.get("name"));
                    function.set("arguments", item.get("arguments"));
                }
                case "function_call_output" -> {
                    var row = messages.addObject().put("role", "tool");
                    row.set("tool_call_id", item.get("call_id"));
                    row.set("content", item.get("output"));
                }
                case "reasoning" -> {
                    // Native reasoning history stays on the provider wire.
                }
                default -> {
                    var row = messages.addObject();
                    row.set("role", item.get("role"));
                    if (!item.path("content").isArray()) {
                        row.set("content", item.get("content"));
                        continue;
                    }
                    var parts = row.putArray("content");
                    for (var part : item.path("content")) {
                        if (part.path("text").isTextual())
                            parts.addObject().put("type", "text").set("text", part.get("text"));
                        else parts.add(part);
                    }
                }
            }
        }
        return messages;
    }

    // Messages can carry several parallel results in one user row. Never project text across calls.
    private static void checkResultBindings(JsonNode original, JsonNode offered) {
        var blocks = original.path("content");
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.path(i);
            if (!"tool_result".equals(block.path("type").stringValue(null))) continue;
            var candidate = offered.path("content").path(i);
            if (!block.path("type").equals(candidate.path("type"))
                    || !block.path("tool_use_id").equals(candidate.path("tool_use_id"))) throw LlmHeadroom.invalid();
        }
    }

    static boolean sameIdentity(JsonNode left, JsonNode right) {
        if (!left.isObject() || !right.isObject()) return false;
        for (String key : IDENTITY) if (!Objects.equals(left.get(key), right.get(key))) return false;
        return true;
    }

    private static boolean cacheBreakpoint(JsonNode row) {
        if (row.hasNonNull("cache_control")) return true;
        var content = row.path("content");
        if (content.isArray()) for (var part : content) if (part.hasNonNull("cache_control")) return true;
        return false;
    }

    private static boolean isUser(JsonNode row) {
        if (!"user".equals(row.path("role").stringValue(null))) return false;
        var content = row.path("content");
        if (content.isTextual()) return true;
        for (var part : content) if (!"tool_result".equals(part.path("type").stringValue(null))) return true;
        return false;
    }

    private static void pinCalls(JsonNode row, Set<String> pinned) {
        if ("function_call".equals(row.path("type").stringValue(null)))
            pinned.add(row.path("call_id").asText(""));
        for (var call : row.path("tool_calls")) pinned.add(call.path("id").asText(""));
        var content = row.path("content");
        if (content.isArray())
            for (var part : content)
                if ("tool_use".equals(part.path("type").stringValue(null)))
                    pinned.add(part.path("id").asText(""));
    }

    private static void addText(List<Slot> slots, JsonNode value, String path) {
        if (value.isTextual()) slots.add(new Slot(path));
        if (value.isArray()) {
            for (int index = 0; index < value.size(); index++) {
                var part = value.path(index);
                if (TEXT_PARTS.contains(part.path("type").asText(""))
                        && part.path("text").isTextual()) slots.add(new Slot(path + "/" + index + "/text"));
            }
        }
    }

    private record Slot(String path) {
        String responsesChatPath() {
            return path.endsWith("/output") ? path.substring(0, path.length() - 7) + "/content" : path;
        }

        void write(JsonNode history, String text) {
            int separator = path.lastIndexOf('/');
            ((ObjectNode) history.at(path.substring(0, separator))).put(path.substring(separator + 1), text);
        }
    }
}
