package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiChatJson.nonempty;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Validates the function-tool wire shape. Argument strings and schemas remain provider data. */
final class OpenAiTools {
    private static final int MAX_TOOLS = 128;
    private static final Set<String> DEFINITION = Set.of("name", "description", "parameters", "strict");
    private static final Set<String> TOOL = Set.of("type", "function");
    private static final Set<String> CALL = Set.of("id", "type", "function");
    private static final Set<String> DELTA = Set.of("index", "id", "type", "function");
    private static final Set<String> FUNCTION = Set.of("name", "arguments");
    private static final Set<String> CHOICES = Set.of("none", "auto", "required");

    private OpenAiTools() {}

    static void validateOptions(JsonNode body) {
        var tools = body.get("tools");
        Set<String> names = Set.of();
        if (tools != null) {
            if (!array(tools)) throw Failure.invalid("tools", "Expected one to 128 function tools.");
            names = HashSet.newHashSet(tools.size());
            for (var tool : tools) {
                var function = tool.path("function");
                if (!fields(tool, TOOL)
                        || !type(tool)
                        || !fields(function, DEFINITION)
                        || !name(function.path("name"))
                        || !optionalText(function.path("description"))
                        || (!function.path("parameters").isMissingNode()
                                && !function.get("parameters").isObject())
                        || (!absent(function.path("strict"))
                                && !function.get("strict").isBoolean())
                        || !names.add(function.get("name").textValue()))
                    throw Failure.invalid("tools", "Invalid or duplicate function tool.");
            }
        }
        var choice = body.get("tool_choice");
        if (choice != null && !validChoice(choice, names))
            throw Failure.invalid("tool_choice", "Expected a tool choice for the declared functions.");
        var parallel = body.get("parallel_tool_calls");
        if (parallel != null && !parallel.isBoolean())
            throw Failure.invalid("parallel_tool_calls", "Expected a boolean.");
    }

    private static boolean validChoice(JsonNode choice, Set<String> names) {
        if (choice.isTextual()) {
            String value = choice.textValue();
            return CHOICES.contains(value) && (!"required".equals(value) || !names.isEmpty());
        }
        var function = choice.path("function");
        var name = function.path("name");
        return fields(choice, TOOL)
                && type(choice)
                && fields(function, Set.of("name"))
                && name(name)
                && names.contains(name.textValue());
    }

    record Selection(Set<String> names, int maxCalls) {
        static final Selection NONE = new Selection(Set.of(), 0);
    }

    /** Read only a previously validated body. Text requests reuse the empty selection. */
    static Selection selection(JsonNode body) {
        var tools = body.get("tools");
        return tools == null ? Selection.NONE : declaredSelection(body, tools);
    }

    private static Selection declaredSelection(JsonNode body, JsonNode tools) {
        var choice = body.path("tool_choice");
        if (textEquals(choice, "none")) return Selection.NONE;
        int maxCalls = body.path("parallel_tool_calls").asBoolean(true) ? MAX_TOOLS : 1;
        if (choice.isObject())
            return new Selection(Set.of(choice.path("function").get("name").textValue()), maxCalls);
        var names = HashSet.<String>newHashSet(tools.size());
        for (var tool : tools) names.add(tool.path("function").get("name").textValue());
        return new Selection(names, maxCalls);
    }

    /** The input conversation can include calls from an earlier turn with a different selection. */
    static boolean calls(JsonNode calls, Selection selection) {
        if (!array(calls) || (selection != null && calls.size() > selection.maxCalls())) return false;
        var ids = HashSet.<String>newHashSet(calls.size());
        for (var call : calls) {
            var function = call.path("function");
            var name = function.path("name");
            var id = call.path("id");
            if (!fields(call, CALL)
                    || !type(call)
                    || !id(id)
                    || !fields(function, FUNCTION)
                    || !name(name)
                    || (selection != null && !selection.names().contains(name.textValue()))
                    || !function.path("arguments").isTextual()
                    || !ids.add(id.textValue())) return false;
        }
        return true;
    }

    static boolean id(JsonNode value) {
        return nonempty(value) && value.textValue().length() <= 256;
    }

    private static boolean name(JsonNode value) {
        if (!value.isTextual()) return false;
        String name = value.textValue();
        if (name.isEmpty() || name.length() > 64) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-'))
                return false;
        }
        return true;
    }

    private static boolean type(JsonNode node) {
        return textEquals(node.path("type"), "function");
    }

    private static boolean array(JsonNode node) {
        return node.isArray() && !node.isEmpty() && node.size() <= MAX_TOOLS;
    }

    private static boolean fields(JsonNode node, Set<String> fields) {
        return node.isObject() && fields.containsAll(node.propertyNames());
    }

    static boolean absent(JsonNode value) {
        return value.isMissingNode() || value.isNull();
    }

    private static boolean optionalText(JsonNode value) {
        return absent(value) || value.isTextual();
    }

    /** Bounded stream identity state. Arguments are forwarded without aggregation. */
    static final class Stream {
        private final Selection selection;
        private final Set<String> ids = new HashSet<>();
        private final BitSet arguments = new BitSet();
        private final BitSet frame = new BitSet();
        private int started;

        Stream(Selection selection) {
            this.selection = selection;
        }

        void accept(JsonNode calls) {
            if (!array(calls) || calls.size() > selection.maxCalls()) throw Failure.provider();
            frame.clear();
            for (var call : calls) {
                var index = call.path("index");
                if (!fields(call, DELTA) || !whole(index) || index.longValue() >= selection.maxCalls())
                    throw Failure.provider();
                int position = index.intValue();
                if (frame.get(position) || position > started) throw Failure.provider();
                frame.set(position);
                var function = call.path("function");
                var name = function.path("name");
                var id = call.path("id");
                var type = call.path("type");
                if (!fields(function, FUNCTION)) throw Failure.provider();
                boolean first = position == started;
                if (first) {
                    if (!id(id)
                            || !type(call)
                            || !name(name)
                            || !selection.names().contains(name.textValue())
                            || !ids.add(id.textValue())) throw Failure.provider();
                    started++;
                } else if (!absent(id) || !absent(type) || !absent(name)) {
                    // The SDK assembles the immutable identity from the first delta for each index.
                    throw Failure.provider();
                }
                var fragment = function.path("arguments");
                if (fragment.isTextual()) arguments.set(position);
                else if (!absent(fragment) || !first) throw Failure.provider();
            }
        }

        boolean complete() {
            return started != 0 && arguments.nextClearBit(0) == started;
        }
    }
}
