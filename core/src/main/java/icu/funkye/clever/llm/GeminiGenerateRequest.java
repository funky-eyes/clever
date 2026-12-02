package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

final class GeminiGenerateRequest {
    private static final int MAX_FUNCTIONS = 128;
    private static final Pattern FUNCTION_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");
    private static final Set<String> REQUEST_FIELDS =
            Set.of("contents", "systemInstruction", "generationConfig", "tools", "toolConfig");
    private static final Map<String, String> GENERATION_FIELDS = Map.of(
            "temperature",
            "temperature",
            "topP",
            "top_p",
            "maxOutputTokens",
            "max_completion_tokens",
            "stopSequences",
            "stop",
            "presencePenalty",
            "presence_penalty",
            "frequencyPenalty",
            "frequency_penalty");
    private static final Set<String> GENERATION_OPTIONS = Set.of(
            "temperature",
            "topP",
            "maxOutputTokens",
            "stopSequences",
            "presencePenalty",
            "frequencyPenalty",
            "candidateCount",
            "responseMimeType");
    private static final Set<String> DECLARATION_FIELDS =
            Set.of("name", "description", "parameters", "parametersJsonSchema");

    private GeminiGenerateRequest() {}

    static byte[] translate(ObjectNode source, String model, boolean stream, int maxBytes) {
        fields(source, REQUEST_FIELDS, null);
        var body = JSON.createObjectNode().put("model", model).put("stream", stream);
        var messages = body.putArray("messages");
        var system = source.get("systemInstruction");
        if (system != null) {
            var parts = parts(system);
            String role = system.path("role").stringValue(null);
            if (system.has("role") && !"user".equals(role) && !"system".equals(role))
                throw invalid("systemInstruction");
            var text = messages.addObject().put("role", "system").putArray("content");
            for (var part : parts) textPart(text, part);
        }
        new Conversation(messages).translate(source.path("contents"));
        configure(body, source.get("generationConfig"));
        tools(body, source.get("tools"), source.get("toolConfig"));
        if (stream) body.putObject("stream_options").put("include_usage", true);
        byte[] result = JSON.writeValueAsBytes(body);
        if (result.length > maxBytes) throw Failure.tooLarge();
        return result;
    }

    private static void configure(ObjectNode body, JsonNode config) {
        if (config == null) return;
        fields(config, GENERATION_OPTIONS, "generationConfig");
        if (config.has("candidateCount")
                && (!config.get("candidateCount").isIntegralNumber()
                        || !config.get("candidateCount").canConvertToInt()
                        || config.get("candidateCount").intValue() != 1))
            throw Failure.invalid("candidateCount", "Only one Gemini candidate is supported.");
        if (config.has("responseMimeType")
                && !"text/plain".equals(config.get("responseMimeType").stringValue(null)))
            throw Failure.invalid("responseMimeType", "Only text/plain Gemini output is supported.");
        var stop = config.get("stopSequences");
        if (stop != null && (!stop.isArray() || stop.isEmpty())) throw invalid("stopSequences");
        for (var option : GENERATION_FIELDS.entrySet()) {
            if (config.has(option.getKey())) body.set(option.getValue(), config.get(option.getKey()));
        }
    }

    private static void tools(ObjectNode body, JsonNode tools, JsonNode config) {
        var names = new HashSet<String>();
        if (tools != null) {
            if (!tools.isArray() || tools.isEmpty() || tools.size() > MAX_FUNCTIONS) throw invalid("tools");
            var target = body.putArray("tools");
            for (var group : tools) {
                fields(group, Set.of("functionDeclarations"), "tools");
                var declarations = group.path("functionDeclarations");
                if (!declarations.isArray() || declarations.isEmpty() || declarations.size() > MAX_FUNCTIONS)
                    throw invalid("tools");
                for (var declaration : declarations) {
                    fields(declaration, DECLARATION_FIELDS, "tools");
                    String name = functionName(declaration.path("name"));
                    if (name == null || !names.add(name) || names.size() > MAX_FUNCTIONS) throw invalid("tools");
                    var function = target.addObject()
                            .put("type", "function")
                            .putObject("function")
                            .put("name", name);
                    if (declaration.has("description")) {
                        if (!declaration.path("description").isTextual()) throw invalid("tools");
                        function.set("description", declaration.get("description"));
                    }
                    if (declaration.has("parameters") && declaration.has("parametersJsonSchema"))
                        throw invalid("tools");
                    if (declaration.has("parameters"))
                        function.set("parameters", GeminiToolSchema.legacy(declaration.get("parameters"), 0));
                    if (declaration.has("parametersJsonSchema")) {
                        var schema = declaration.get("parametersJsonSchema");
                        GeminiToolSchema.validate(schema);
                        function.set("parameters", schema);
                    }
                }
            }
        }
        if (config == null) return;
        fields(config, Set.of("functionCallingConfig"), "toolConfig");
        var call = config.path("functionCallingConfig");
        fields(call, Set.of("mode", "allowedFunctionNames"), "toolConfig");
        String mode = call.path("mode").stringValue(null);
        if (mode == null) throw invalid("toolConfig");
        var allowed = call.path("allowedFunctionNames");
        if (!allowed.isMissingNode()) {
            if (!"ANY".equals(mode) || !allowed.isArray() || allowed.size() != 1)
                throw Failure.invalid("toolConfig", "Select one allowed function in ANY mode.");
            String name = functionName(allowed.get(0));
            if (!names.contains(name)) throw invalid("toolConfig");
            body.putObject("tool_choice")
                    .put("type", "function")
                    .putObject("function")
                    .put("name", name);
        } else {
            body.put(
                    "tool_choice",
                    switch (mode) {
                        case "AUTO" -> "auto";
                        case "NONE" -> "none";
                        case "ANY" -> {
                            if (names.isEmpty()) throw invalid("toolConfig");
                            yield "required";
                        }
                        default -> throw invalid("toolConfig");
                    });
        }
    }

    private static JsonNode parts(JsonNode content) {
        fields(content, Set.of("role", "parts"), "contents");
        var parts = content.path("parts");
        if (!parts.isArray() || parts.isEmpty()) throw invalid("contents");
        return parts;
    }

    private static void textPart(ArrayNode target, JsonNode part) {
        fields(part, Set.of("text"), "contents");
        if (!part.path("text").isTextual()) throw invalid("contents");
        target.addObject().put("type", "text").set("text", part.get("text"));
    }

    private static String functionName(JsonNode name) {
        String value = name.stringValue(null);
        return value != null && FUNCTION_NAME.matcher(value).matches() ? value : null;
    }

    private static void fields(JsonNode node, Set<String> allowed, String field) {
        if (node == null || !node.isObject() || !allowed.containsAll(node.propertyNames())) throw invalid(field);
    }

    private static Failure invalid(String field) {
        return Failure.invalid(field, "Invalid or unsupported Gemini request field.");
    }

    static boolean validId(JsonNode id) {
        return OpenAiTools.id(id) && id.stringValue(null).chars().noneMatch(Character::isISOControl);
    }

    private static final class Conversation {
        private record Pending(String name, boolean explicitId) {}

        private final ArrayNode messages;
        private final Map<String, Pending> pending = new LinkedHashMap<>();
        private final Set<String> usedIds = new HashSet<>();
        private int sequence;

        Conversation(ArrayNode messages) {
            this.messages = messages;
        }

        void translate(JsonNode contents) {
            if (!contents.isArray() || contents.isEmpty()) throw invalid("contents");
            for (var content : contents) {
                var parts = parts(content);
                String role = content.path("role").stringValue("user");
                if (content.has("role") && !content.get("role").isTextual()) throw invalid("contents");
                if ("model".equals(role)) model(parts);
                else if ("user".equals(role) || "tool".equals(role)) user(role, parts);
                else throw invalid("contents");
            }
            if (!pending.isEmpty()) throw invalid("contents");
        }

        private void model(JsonNode parts) {
            if (!pending.isEmpty()) throw invalid("contents");
            var message = messages.addObject().put("role", "assistant");
            var text = JSON.createArrayNode();
            var calls = JSON.createArrayNode();
            for (var part : parts) {
                if (part.has("functionCall")) {
                    fields(part, Set.of("functionCall"), "contents");
                    call(calls, part.get("functionCall"));
                } else {
                    if (!calls.isEmpty()) throw invalid("contents");
                    textPart(text, part);
                }
            }
            if (!text.isEmpty()) message.set("content", text);
            if (!calls.isEmpty()) message.set("tool_calls", calls);
        }

        private void call(ArrayNode calls, JsonNode function) {
            fields(function, Set.of("name", "id", "args"), "contents");
            String name = functionName(function.path("name"));
            boolean explicit = function.has("id");
            var args = function.path("args");
            if (name == null
                    || (!args.isMissingNode() && !args.isObject())
                    || pending.size() >= MAX_FUNCTIONS
                    || (explicit && !validId(function.path("id")))) throw invalid("contents");
            String id = explicit ? function.get("id").stringValue(null) : "gemini_history_" + sequence++;
            if (!usedIds.add(id)) throw invalid("contents");
            pending.put(id, new Pending(name, explicit));
            var call = calls.addObject()
                    .put("id", id)
                    .put("type", "function")
                    .putObject("function")
                    .put("name", name);
            call.put("arguments", args.isMissingNode() ? "{}" : args.toString());
        }

        private void user(String role, JsonNode parts) {
            if ("tool".equals(role) || !pending.isEmpty()) {
                for (var part : parts) {
                    fields(part, Set.of("functionResponse"), "contents");
                    toolResult(part.path("functionResponse"));
                }
            } else {
                var text = messages.addObject().put("role", "user").putArray("content");
                for (var part : parts) textPart(text, part);
            }
        }

        private void toolResult(JsonNode function) {
            fields(function, Set.of("name", "id", "response"), "contents");
            String name = functionName(function.path("name"));
            var reply = function.path("response");
            if (name == null || !reply.isObject()) throw invalid("contents");
            String id = function.path("id").stringValue(null);
            if (function.has("id")) {
                if (!validId(function.path("id"))
                        || !pending.containsKey(id)
                        || !pending.get(id).name.equals(name)) throw invalid("contents");
            } else {
                for (var item : pending.entrySet()) {
                    var candidate = item.getValue();
                    if (!candidate.explicitId && candidate.name.equals(name)) {
                        if (id != null) throw invalid("contents");
                        id = item.getKey();
                    }
                }
                if (id == null) throw invalid("contents");
            }
            pending.remove(id);
            messages.addObject().put("role", "tool").put("tool_call_id", id).put("content", reply.toString());
        }
    }
}
