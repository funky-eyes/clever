package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;
import java.util.function.UnaryOperator;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Validates and projects items on the OpenAI Responses wire protocol. */
final class OpenAiResponses {
    static final int MAX_ITEMS = 128;
    static final int MAX_ARGUMENT_CHARS = 128 * 1024;
    static final int MAX_REASONING_CHARS = 128 * 1024;
    private static final Set<String> FIELDS = Set.of(
            "model",
            "input",
            "previous_response_id",
            "instructions",
            "stream",
            "store",
            "background",
            "max_output_tokens",
            "temperature",
            "top_p",
            "tools",
            "tool_choice",
            "parallel_tool_calls",
            "client_metadata",
            "prompt_cache_key",
            "include",
            "reasoning");
    private static final Set<String> ROLES = Set.of("developer", "system", "user", "assistant");
    private static final Set<String> MESSAGE = Set.of("id", "type", "role", "content", "status");
    private static final Set<String> FUNCTION = Set.of("id", "type", "name", "call_id", "arguments", "status");
    private static final Set<String> RESULT = Set.of("id", "type", "call_id", "output", "status");
    private static final Set<String> REASONING_ITEM = Set.of("id", "type", "status", "content", "summary");
    private static final Set<String> REASONING_PART = Set.of("type", "text");
    private static final Set<String> DEFINITION = Set.of("type", "name", "description", "parameters", "strict");
    private static final Set<String> CHOICE = Set.of("type", "name");
    private static final Set<String> CHOICES = Set.of("auto", "none", "required");
    private static final Set<String> REASONING_HINTS = Set.of("summary", "effort");
    private static final Set<String> REASONING_EFFORTS =
            Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");
    private static final Set<String> ITEM_STATUSES = Set.of("in_progress", "completed", "incomplete");
    private static final Set<String> SEARCH_CALL =
            Set.of("id", "type", "call_id", "status", "execution", "arguments", "created_by");

    private OpenAiResponses() {}

    record Request(
            ObjectNode body,
            boolean stream,
            Selection tools,
            OpenAiResponsesBridgeTools bridgeTools,
            OpenAiResponsesMedia.Input media,
            String originalEffort) {}

    record Selection(Set<String> names, int limit, boolean required) {
        private static final Selection NONE = new Selection(Set.of(), 0, false);
    }

    record Response(ObjectNode body, LlmUsageStore.Counts counts) {
        boolean hasAnswerContent() {
            for (var item : body.path("output")) {
                if (!matches(item.path("type"), "reasoning")) return true;
            }
            return false;
        }
    }

    record NativeIds(String upstreamPrevious, UnaryOperator<String> expose) {
        static final NativeIds UNCHANGED = new NativeIds(null, UnaryOperator.identity());

        void checkStatus(int status) {
            if (upstreamPrevious != null && (status == 404 || status == 410)) {
                LlmHealthAttempt.status(status);
                throw LlmResponsesAffinity.notFound();
            }
        }
    }

    static Request request(byte[] bytes) {
        var request = readRequest(bytes);
        configure(request, false);
        return request;
    }

    static Request readRequest(byte[] bytes) {
        return readRequest(bytes, (url, kind) -> false);
    }

    static Request readRequest(
            byte[] bytes,
            java.util.function.BiPredicate<String, icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind>
                    allowRemote) {
        var body = OpenAiChatJson.object(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        if (!FIELDS.containsAll(body.propertyNames()))
            throw Failure.invalid(null, "Unsupported Responses request field.");
        var effort = body.path("reasoning").path("effort").stringValue(null);
        discardClientHints(body);
        if (!text(body.path("model"), 128)) throw Failure.invalid("model", "Expected a model alias.");
        if (body.has("instructions") && !body.get("instructions").isTextual())
            throw Failure.invalid("instructions", "Expected text instructions.");
        for (String flag : new String[] {"stream", "store", "background", "parallel_tool_calls"})
            if (body.has(flag) && !body.get(flag).isBoolean()) throw Failure.invalid(flag, "Expected a boolean.");
        var previous = body.path("previous_response_id");
        if (!absent(previous) && !identifier(previous, LlmResponsesAffinity.MAX_ID_LENGTH))
            throw Failure.invalid("previous_response_id", "Expected a response ID.");
        if (body.path("background").asBoolean(false))
            throw Failure.invalid("background", "Background Responses are unsupported.");
        if (body.has("max_output_tokens")) {
            var n = body.get("max_output_tokens");
            if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 16)
                throw Failure.invalid("max_output_tokens", "Expected an integer of at least 16.");
        }
        range(body, "temperature", 2);
        range(body, "top_p", 1);
        var originalInput = body.path("input");
        if (originalInput.isArray() && !array(originalInput))
            throw Failure.invalid("input", "Expected text or up to 128 input items.");
        var bridgeTools = OpenAiResponsesBridgeTools.normalize(body, bytes);
        var media = !previous.isTextual() || body.has("input")
                ? validateInput(body.path("input"), previous.isTextual(), allowRemote)
                : OpenAiResponsesMedia.Input.EMPTY;
        var tools = selection(body);
        return new Request(body, body.path("stream").asBoolean(false), tools, bridgeTools, media, effort);
    }

    // Codex sends these hints alongside ordinary text and function tools. Keep its local identifiers private.
    private static void discardClientHints(ObjectNode body) {
        var metadata = body.remove("client_metadata");
        if (metadata != null) {
            if (!metadata.isObject() || metadata.size() > 32)
                throw Failure.invalid("client_metadata", "Expected a bounded object of strings.");
            for (var entry : metadata.properties()) {
                var value = entry.getValue();
                if (entry.getKey().length() > 128
                        || !value.isTextual()
                        || value.textValue().length() > 8192)
                    throw Failure.invalid("client_metadata", "Expected a bounded object of strings.");
            }
        }
        var cacheKey = body.remove("prompt_cache_key");
        if (cacheKey != null && !text(cacheKey, 128))
            throw Failure.invalid("prompt_cache_key", "Expected a bounded string.");

        var include = body.remove("include");
        if (include != null
                && (!include.isArray()
                        || include.size() > 1
                        || (!include.isEmpty() && !matches(include.path(0), "reasoning.encrypted_content"))))
            throw Failure.invalid("include", "Unsupported Responses include option.");

        var reasoning = body.remove("reasoning");
        if (reasoning == null || reasoning.isNull()) return;
        var summary = reasoning.path("summary");
        var effort = reasoning.path("effort");
        boolean unset = absent(effort) || matches(effort, "");
        if (!fields(reasoning, REASONING_HINTS)
                || !(summary.isMissingNode() || matches(summary, "auto") || matches(summary, "none"))
                || !(unset || effort.isTextual() && REASONING_EFFORTS.contains(effort.textValue())))
            throw Failure.invalid("reasoning", "Unsupported Responses reasoning option.");
        // The function-only client profile uses none as a local hint. MiniMax Flash rejects it on the wire.
        if (!unset && !matches(effort, "none")) body.putObject("reasoning").set("effort", effort);
    }

    static void configure(Request request, boolean stateful) {
        var body = request.body();
        if (!stateful && body.has("previous_response_id"))
            throw Failure.invalid("previous_response_id", "The model alias does not enable stored Responses.");
        if (!stateful && body.path("store").asBoolean(false))
            throw Failure.invalid("store", "Responses must use store:false.");
        if (body.path("previous_response_id").isNull()) body.remove("previous_response_id");
        body.put("store", body.path("store").asBoolean(stateful));
    }

    private static void range(ObjectNode body, String key, int max) {
        if (!body.has(key)) return;
        var value = body.get(key);
        // Number also covers big integral literals without Jackson coercion exceptions.
        double n = value.isNumber() ? value.numberValue().doubleValue() : Double.NaN;
        if (!(n >= 0 && n <= max)) throw Failure.invalid(key, "Expected a number in range.");
    }

    private static OpenAiResponsesMedia.Input validateInput(
            JsonNode input,
            boolean continuation,
            java.util.function.BiPredicate<String, icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind>
                    allowRemote) {
        if (text(input, Integer.MAX_VALUE)) return OpenAiResponsesMedia.Input.EMPTY;
        if (!array(input) || input.isEmpty()) throw Failure.invalid("input", "Expected text or up to 128 input items.");
        var media = new OpenAiResponsesMedia.Validation(allowRemote);
        Set<String> calls = null;
        Set<String> answered = null;
        for (var item : input) {
            var type = item.path("type");
            boolean valid;
            if (matches(type, "function_call")) {
                if (calls == null) calls = new HashSet<>();
                valid = fields(item, FUNCTION)
                        && optionalId(item.path("id"))
                        && completedOrAbsent(item.path("status"))
                        && function(item)
                        && calls.add(item.get("call_id").textValue());
            } else if (matches(type, "function_call_output")) {
                if (answered == null) answered = new HashSet<>();
                var call = item.path("call_id");
                valid = fields(item, RESULT)
                        && optionalId(item.path("id"))
                        && completedOrAbsent(item.path("status"))
                        && id(call)
                        && (continuation || (calls != null && calls.contains(call.textValue())))
                        && answered.add(call.textValue())
                        && item.path("output").isTextual();
            } else if (matches(type, "reasoning")) {
                var content = item.path("content");
                valid = fields(item, REASONING_ITEM)
                        && optionalId(item.path("id"))
                        && completedOrAbsent(item.path("status"))
                        && reasoningParts(item.path("summary"), content, true);
            } else {
                valid = inputMessage(item, media);
            }
            if (!valid)
                throw Failure.invalid("input", "Invalid message, reasoning item, function call or matching result.");
        }
        if (calls != null && (answered == null || !answered.containsAll(calls)))
            throw Failure.invalid("input", "Each function call requires one result identified by call_id.");
        return media.result();
    }

    static boolean hasReasoningHistory(JsonNode input) {
        for (var item : input) {
            if (matches(item.path("type"), "reasoning")) return true;
        }
        return false;
    }

    private static boolean inputMessage(JsonNode item, OpenAiResponsesMedia.Validation media) {
        var type = item.path("type");
        var role = item.path("role");
        if (!fields(item, MESSAGE)
                || !(type.isMissingNode() || matches(type, "message"))
                || !role.isTextual()
                || !ROLES.contains(role.textValue())
                || !optionalId(item.path("id"))
                || !completedOrAbsent(item.path("status"))) return false;
        var content = item.path("content");
        if (content.isTextual()) return true;
        if (!array(content) || content.isEmpty()) return false;
        for (var part : content) {
            if (matches(part.path("type"), "input_text")
                    && part.path("text").isTextual()
                    && fields(part, Set.of("type", "text"))) continue;
            if (matches(role, "user") && media.inputPart(part)) continue;
            if (!matches(role, "assistant") || partType(part) == null || !partValue(part)) return false;
        }
        return true;
    }

    private static Selection selection(ObjectNode body) {
        var tools = body.path("tools");
        Set<String> names = Set.of();
        if (!tools.isMissingNode()) {
            if (!array(tools)) throw Failure.invalid("tools", "Expected up to 128 function tools.");
            names = HashSet.newHashSet(tools.size());
            for (var tool : tools) {
                var name = tool.path("name");
                var parameters = tool.path("parameters");
                var strict = tool.path("strict");
                if (!fields(tool, DEFINITION)
                        || !matches(tool.path("type"), "function")
                        || !name(name)
                        || !optionalText(tool.path("description"))
                        || !(absent(parameters) || parameters.isObject())
                        || !(absent(strict) || strict.isBoolean())
                        || !names.add(name.textValue()))
                    throw Failure.invalid("tools", "Invalid or duplicate function tool.");
            }
        }
        var choice = body.path("tool_choice");
        boolean required = false;
        if (choice.isObject()) {
            var selected = choice.path("name");
            if (!fields(choice, CHOICE)
                    || !matches(choice.path("type"), "function")
                    || !name(selected)
                    || !names.contains(selected.textValue()))
                throw Failure.invalid("tool_choice", "Select a declared function.");
            names = Set.of(selected.textValue());
            required = true;
        } else if (!choice.isMissingNode()) {
            if (!choice.isTextual() || !CHOICES.contains(choice.textValue()))
                throw Failure.invalid("tool_choice", "Expected auto, none, required or a declared function.");
            if (matches(choice, "none")) return Selection.NONE;
            required = matches(choice, "required");
        }
        if (required && names.isEmpty()) throw Failure.invalid("tool_choice", "Declare a function first.");
        if (names.isEmpty()) return Selection.NONE;
        return new Selection(names, body.path("parallel_tool_calls").asBoolean(true) ? MAX_ITEMS : 1, required);
    }

    static Response response(byte[] bytes, String alias, Request request) {
        var source = OpenAiChatJson.object(bytes);
        if (source == null) throw Failure.provider();
        String status = terminalStatus(source.path("status"));
        if (status == null || "failed".equals(status)) throw Failure.provider();
        return envelope(source, alias, request, status);
    }

    static String terminalStatus(JsonNode status) {
        if (!status.isTextual()) return null;
        return switch (status.textValue()) {
            case "completed", "incomplete", "failed" -> status.textValue();
            default -> null;
        };
    }

    static Response envelope(JsonNode source, String alias, Request request, String status) {
        var id = source.path("id");
        var created = source.path("created_at");
        var items = source.path("output");
        boolean stored = request.body().path("store").asBoolean(false);
        // Only a failed response may carry an error, which is replaced below by a sanitized one. A non-null
        // error on any other status is a malformed success, whether from JSON or from a stream event.
        if (!"failed".equals(status) && source.hasNonNull("error")) throw Failure.provider();
        if (!id(id)
                || !whole(created)
                || !text(source.path("model"), 255)
                || !matches(source.path("object"), "response")
                || !matches(source.path("status"), status)
                || !array(items)
                || (stored
                        && source.hasNonNull("store")
                        && !(source.get("store").isBoolean()
                                && source.get("store").booleanValue()))) throw Failure.provider();
        var body = JSON.createObjectNode()
                .put("id", id.textValue())
                .put("object", "response")
                .put("created_at", created.longValue())
                .put("model", alias)
                .put("status", status)
                .put("store", stored)
                .put("background", false)
                .put(
                        "parallel_tool_calls",
                        request.body().path("parallel_tool_calls").asBoolean(true))
                .putNull("error")
                .putNull("incomplete_details");
        if (request.body().hasNonNull("previous_response_id"))
            body.set("previous_response_id", request.body().get("previous_response_id"));
        var selected = request.body().get("tool_choice");
        if (selected == null) body.put("tool_choice", "auto");
        else body.set("tool_choice", selected);
        var tools = request.body().get("tools");
        if (tools == null) body.putArray("tools");
        else body.set("tools", tools);
        var output = body.putArray("output");
        if ("in_progress".equals(status) && !items.isEmpty()) throw Failure.provider();
        Set<String> ids = items.isEmpty() ? Set.of() : HashSet.newHashSet(items.size());
        Set<String> calls = null;
        int functionCount = 0;
        for (var item : items) {
            var clean = item(item, request, "completed".equals(status) ? status : "incomplete");
            if (!ids.add(clean.get("id").textValue())) throw Failure.provider();
            if ("completed".equals(status) && !matches(clean.path("status"), "completed")) throw Failure.provider();
            if (matches(clean.path("type"), "function_call")
                    || matches(clean.path("type"), "custom_tool_call")
                    || matches(clean.path("type"), "tool_search_call")) {
                if (calls == null) calls = new HashSet<>();
                if (++functionCount > request.tools().limit()
                        || !calls.add(clean.get("call_id").textValue())) throw Failure.provider();
            }
            output.add(keepNativeCustomShape(item, clean));
        }
        if ("completed".equals(status) && request.tools().required() && functionCount == 0) throw Failure.provider();
        if ("incomplete".equals(status)) {
            var reason = source.path("incomplete_details").path("reason");
            if (!matches(reason, "max_output_tokens") && !matches(reason, "content_filter")) throw Failure.provider();
            body.putObject("incomplete_details").set("reason", reason);
        }
        if ("failed".equals(status)) {
            body.putObject("error").put("code", "server_error").put("message", "The model provider response failed.");
        }
        LlmUsageStore.Counts counts = usage(source.path("usage"), body);
        return new Response(body, counts);
    }

    static ObjectNode keepNativeCustomShape(JsonNode source, ObjectNode item) {
        if (matches(item.path("type"), "custom_tool_call") && !source.has("status")) item.remove("status");
        return item;
    }

    static ObjectNode item(JsonNode item, Request request, String defaultStatus) {
        var tools = request.bridgeTools();
        if (tools == null || !tools.nativeWire()) return item(item, request.tools());
        boolean search = matches(item.path("type"), "tool_search_call");
        if (!search && !matches(item.path("type"), "function_call") && !matches(item.path("type"), "custom_tool_call"))
            return item(item, request.tools());
        tools.checkNewCall(item);
        if (search) return nativeSearchCall(item, request);
        var declared = tools.nativeTool(item, request.tools());
        String type = item.path("type").textValue();
        String field = "custom_tool_call".equals(type) ? "input" : "arguments";
        var payload = item.path(field);
        var statusField = item.path("status");
        String status = statusField.isMissingNode() ? defaultStatus : statusField.stringValue(null);
        if (!id(item.path("id"))
                || !id(item.path("call_id"))
                || status == null
                || !ITEM_STATUSES.contains(status)
                || !payload.isTextual()
                || payload.textValue().length() > MAX_ARGUMENT_CHARS) throw Failure.provider();
        var result = JSON.createObjectNode()
                .put("type", type)
                .put("id", item.path("id").textValue())
                .put("call_id", item.path("call_id").textValue())
                .put("status", status)
                .put("name", declared.name())
                .put(field, payload.textValue());
        if (declared.namespace() != null) result.put("namespace", declared.namespace());
        return result;
    }

    private static ObjectNode nativeSearchCall(JsonNode item, Request request) {
        var status = item.path("status").stringValue(null);
        var arguments = item.path("arguments");
        if (!request.bridgeTools().allowsSearch(request.tools())
                || !fields(item, SEARCH_CALL)
                || !matches(item.path("execution"), "client")
                || !id(item.path("id"))
                || !name(item.path("call_id"))
                || status == null
                || !ITEM_STATUSES.contains(status)
                || searchArgumentBytes(arguments) < 0) throw Failure.provider();
        return JSON.createObjectNode()
                .put("type", "tool_search_call")
                .put("id", item.get("id").textValue())
                .put("call_id", item.get("call_id").textValue())
                .put("status", status)
                .put("execution", "client")
                .set("arguments", arguments);
    }

    static int searchArgumentBytes(JsonNode arguments) {
        if (!arguments.isObject()) return -1;
        int length = JSON.writeValueAsBytes(arguments).length;
        return length <= MAX_ARGUMENT_CHARS ? length : -1;
    }

    static ObjectNode item(JsonNode item, Selection selection) {
        var id = item.path("id");
        var type = item.path("type");
        var status = item.path("status");
        if (!id(id) || !status.isTextual() || !ITEM_STATUSES.contains(status.textValue())) throw Failure.provider();
        var body = JSON.createObjectNode().put("id", id.textValue()).put("status", status.textValue());
        if (matches(type, "function_call")) {
            if (!function(item) || !selection.names().contains(item.get("name").textValue())) throw Failure.provider();
            body.put("type", "function_call");
            for (String field : new String[] {"call_id", "name", "arguments"}) body.set(field, item.get(field));
            return body;
        }
        var content = item.path("content");
        if (matches(type, "reasoning")) {
            var summary = item.path("summary");
            if (!reasoningParts(summary, content, false)) throw Failure.provider();
            body.put("type", "reasoning").set("summary", summary);
            body.set("content", content);
            return body;
        }
        if (!matches(type, "message") || !matches(item.path("role"), "assistant") || !array(content))
            throw Failure.provider();
        body.put("type", "message").put("role", "assistant");
        var parts = body.putArray("content");
        for (var part : content) parts.add(part(part));
        return body;
    }

    private static boolean reasoningParts(JsonNode summary, JsonNode content, boolean history) {
        if (history && summary.isMissingNode() && content.isMissingNode()) return false;
        int summaryLength = history && summary.isMissingNode() ? 0 : reasoningLength(summary, "summary_text");
        int contentLength = history && content.isMissingNode() ? 0 : reasoningLength(content, "reasoning_text");
        return summaryLength >= 0 && contentLength >= 0 && summaryLength + contentLength <= MAX_REASONING_CHARS;
    }

    private static int reasoningLength(JsonNode parts, String type) {
        if (!array(parts)) return -1;
        int length = 0;
        for (var part : parts) {
            if (!validReasoningPart(part, type)) return -1;
            int chars = part.get("text").textValue().length();
            if (chars > MAX_REASONING_CHARS - length) return -1;
            length += chars;
        }
        return length;
    }

    private static boolean validReasoningPart(JsonNode part, String type) {
        return fields(part, REASONING_PART)
                && matches(part.path("type"), type)
                && part.path("text").isTextual();
    }

    static JsonNode reasoningPart(JsonNode source) {
        if (!validReasoningPart(source, "reasoning_text")
                || source.get("text").textValue().length() > MAX_REASONING_CHARS) throw Failure.provider();
        return source;
    }

    static ObjectNode part(JsonNode source) {
        String type = partType(source);
        if (type == null || !partValue(source)) throw Failure.provider();
        String key = "output_text".equals(type) ? "text" : "refusal";
        var result = JSON.createObjectNode()
                .put("type", type)
                .put(key, source.path(key).textValue());
        if ("output_text".equals(type)) result.putArray("annotations");
        return result;
    }

    private static String partType(JsonNode part) {
        var type = part.path("type");
        return matches(type, "output_text") || matches(type, "refusal") ? type.textValue() : null;
    }

    private static boolean partValue(JsonNode part) {
        var annotations = part.path("annotations");
        if (matches(part.path("type"), "output_text"))
            return part.path("text").isTextual()
                    && (annotations.isMissingNode() || (annotations.isArray() && annotations.isEmpty()));
        return part.path("refusal").isTextual();
    }

    static LlmUsageStore.Counts usage(JsonNode source, ObjectNode body) {
        if (absent(source)) return null;
        var input = source.path("input_tokens");
        var output = source.path("output_tokens");
        var total = source.path("total_tokens");
        var cached = source.path("input_tokens_details").path("cached_tokens");
        var written = source.path("input_tokens_details").path("cache_write_tokens");
        var reasoning = source.path("output_tokens_details").path("reasoning_tokens");
        if (!whole(input) || !whole(output) || !whole(total)) throw Failure.provider();
        long meteredOutput =
                OpenAiChatJson.meteredOutput(input.longValue(), output.longValue(), total.longValue(), reasoning);
        if (total.longValue() - input.longValue() != meteredOutput
                || (!absent(cached) && (!whole(cached) || cached.longValue() > input.longValue()))
                || (!absent(reasoning) && (!whole(reasoning) || reasoning.longValue() > meteredOutput)))
            throw Failure.provider();
        var usage = body.putObject("usage")
                .put("input_tokens", input.longValue())
                .put("output_tokens", output.longValue())
                .put("total_tokens", total.longValue());
        long cacheRead = absent(cached) ? 0 : cached.longValue();
        boolean knownWrites = whole(written) && written.longValue() <= input.longValue() - cacheRead;
        if (!absent(cached)) usage.withObjectProperty("input_tokens_details").set("cached_tokens", cached);
        if (knownWrites) usage.withObjectProperty("input_tokens_details").set("cache_write_tokens", written);
        if (!absent(reasoning)) usage.putObject("output_tokens_details").set("reasoning_tokens", reasoning);
        return new LlmUsageStore.Counts(
                input.longValue(),
                meteredOutput,
                absent(cached) ? null : cacheRead,
                total.longValue(),
                knownWrites ? written.longValue() : null);
    }

    private static boolean function(JsonNode item) {
        var args = item.path("arguments");
        return name(item.path("name"))
                && id(item.path("call_id"))
                && args.isTextual()
                && args.textValue().length() <= MAX_ARGUMENT_CHARS;
    }

    static boolean matches(JsonNode node, String value) {
        return node.isTextual() && value.equals(node.textValue());
    }

    static boolean id(JsonNode value) {
        return identifier(value, 256);
    }

    static boolean name(JsonNode value) {
        return identifier(value, 64);
    }

    private static boolean identifier(JsonNode value, int max) {
        if (!value.isTextual()) return false;
        String text = value.textValue();
        if (text.isEmpty() || text.length() > max) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-'))
                return false;
        }
        return true;
    }

    private static boolean completedOrAbsent(JsonNode value) {
        return value.isMissingNode() || matches(value, "completed");
    }

    private static boolean optionalId(JsonNode value) {
        return value.isMissingNode() || id(value);
    }

    private static boolean optionalText(JsonNode value) {
        return absent(value) || value.isTextual();
    }

    private static boolean absent(JsonNode value) {
        return value.isMissingNode() || value.isNull();
    }

    private static boolean fields(JsonNode object, Set<String> fields) {
        return object.isObject() && fields.containsAll(object.propertyNames());
    }

    private static boolean text(JsonNode value, int max) {
        return value.isTextual()
                && value.textValue().length() <= max
                && !value.textValue().isBlank();
    }

    private static boolean array(JsonNode value) {
        return value.isArray() && value.size() <= MAX_ITEMS;
    }
}
