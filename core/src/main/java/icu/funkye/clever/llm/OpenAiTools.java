package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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

    private static final int MAX_LEGACY_ARGUMENTS = 64 * 1024;

    private OpenAiTools() {}

    static void validateOptions(JsonNode body) {
        var tools = body.get("tools");
        Set<String> names = Set.of();
        if (tools != null) {
            if (!array(tools)) throw Failure.invalid("tools", "Expected one to 128 function tools.");
            names = HashSet.newHashSet(tools.size());
            for (var tool : tools) {
                var function = tool.path("function");
                if (!fields(tool, TOOL) || !type(tool) || !definition(function, names))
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

    /**
     * Validate the deprecated {@code functions} / {@code function_call} request fields. A non-null legacy declaration
     * may not be mixed with a non-null modern {@code tools} / {@code tool_choice}, so a request is either legacy or
     * modern and is never silently coerced between the two.
     */
    static void validateLegacy(JsonNode body) {
        var functions = body.path("functions");
        boolean hasFunctions = !absent(functions);
        if (!hasFunctions) {
            if (!absent(body.path("function_call")))
                throw Failure.invalid("function_call", "function_call requires declared functions.");
            return;
        }
        if (!absent(body.path("tools"))
                || !absent(body.path("tool_choice"))
                || !absent(body.path("parallel_tool_calls")))
            throw Failure.invalid(
                    "functions",
                    "Legacy function calling cannot be combined with tools, tool_choice or parallel_tool_calls.");
        if (!array(functions)) throw Failure.invalid("functions", "Expected one to 128 function definitions.");
        Set<String> names = HashSet.newHashSet(functions.size());
        for (var function : functions)
            if (!definition(function, names))
                throw Failure.invalid("functions", "Invalid or duplicate function definition.");
        if (!absent(body.path("function_call"))) legacyChoice(body.path("function_call"), names);
    }

    /**
     * Translate a deprecated {@code functions} / {@code function_call} body into modern {@code tools} on the supplied
     * copy. The caller passes a {@link tools.jackson.databind.node.ObjectNode#deepCopy()} of its input, so the caller's
     * body and any OpenAI fallback are never mutated. Legacy history is rewritten pairwise: an assistant
     * {@code function_call} becomes {@code tool_calls} and the following {@code role:"function"} result becomes a
     * {@code role:"tool"} message sharing the synthesized {@code call_legacy_N} ID. When {@code singleCall} is set the
     * copy opts into {@code parallel_tool_calls:false} so the provider enforces the single-call legacy contract;
     * providers that cannot enforce it must pass {@code false} and reject extra calls on the response path instead.
     */
    static ObjectNode legacyRequest(ObjectNode copy, boolean singleCall) {
        var tools = copy.putArray("tools");
        for (var function : copy.remove("functions"))
            tools.addObject().put("type", "function").set("function", function);
        if (singleCall) copy.put("parallel_tool_calls", false);
        var choice = copy.remove("function_call");
        if (choice != null) {
            if (choice.isObject())
                copy.putObject("tool_choice").put("type", "function").set("function", choice);
            else copy.set("tool_choice", choice);
        }
        int index = 0;
        for (var node : copy.path("messages")) {
            var message = (ObjectNode) node;
            var call = message.remove("function_call");
            if (call != null) {
                message.putArray("tool_calls")
                        .addObject()
                        .put("id", "call_legacy_" + (++index))
                        .put("type", "function")
                        .set("function", call);
            } else if (textEquals(message.path("role"), "function")) {
                message.remove("name");
                message.put("role", "tool").put("tool_call_id", "call_legacy_" + index);
            }
        }
        return copy;
    }

    /** Shared {@code {name, description, parameters, strict}} definition check for modern tools and legacy functions. */
    private static boolean definition(JsonNode function, Set<String> names) {
        if (!fields(function, DEFINITION)
                || !name(function.path("name"))
                || !optionalText(function.path("description"))
                || (!function.path("parameters").isMissingNode()
                        && !function.get("parameters").isObject())
                || (!absent(function.path("strict")) && !function.get("strict").isBoolean())) return false;
        return names.add(function.get("name").textValue());
    }

    private static void legacyChoice(JsonNode choice, Set<String> names) {
        if (choice.isTextual()) {
            if ("none".equals(choice.textValue()) || "auto".equals(choice.textValue())) return;
            throw Failure.invalid("function_call", "Expected \"none\", \"auto\" or {\"name\": \"...\"}.");
        }
        var name = choice.path("name");
        if (!fields(choice, Set.of("name")) || !name(name) || names.isEmpty() || !names.contains(name.textValue()))
            throw Failure.invalid("function_call", "Expected a declared function name.");
    }

    /**
     * A legacy assistant-history {@code function_call} is authorized against the function names a request declared, and
     * must carry bounded textual arguments. Legacy output has a single call per turn.
     */
    static boolean legacyCalls(JsonNode call, Selection selection) {
        if (!fields(call, FUNCTION)) return false;
        var name = call.path("name");
        var arguments = call.path("arguments");
        if (!name(name) || (selection != null && !selection.names().contains(name.textValue()))) return false;
        if (!arguments.isTextual()) return false;
        return argumentsStrictJson(arguments.textValue());
    }

    /** Whole arguments must be one bounded, strict JSON object with no lone surrogate at any depth. */
    static boolean argumentsStrictJson(String arguments) {
        if (arguments.length() > MAX_LEGACY_ARGUMENTS) return false;
        return OpenAiChatJson.losslessArguments(arguments);
    }

    /** {@link #selection} for a legacy request: the declared {@code functions} and their single-call output contract. */
    static Selection legacySelection(JsonNode body) {
        var functions = body.path("functions");
        if (absent(functions)) return null;
        var choice = body.path("function_call");
        if (textEquals(choice, "none")) return new Selection(Set.of(), 0, true);
        if (choice.isObject() && choice.has("name"))
            return new Selection(Set.of(choice.path("name").textValue()), 1, true);
        return legacyHistory(body);
    }

    /** History is authorized against every declared function name, regardless of the current output choice. */
    static Selection legacyHistory(JsonNode body) {
        var functions = body.path("functions");
        if (absent(functions)) return null;
        var names = HashSet.<String>newHashSet(functions.size());
        for (var function : functions) names.add(function.path("name").textValue());
        return new Selection(names, 1, true);
    }

    record Selection(Set<String> names, int maxCalls, boolean legacy, boolean completeDeltas) {
        static final Selection NONE = new Selection(Set.of(), 0, false);

        Selection(Set<String> names, int maxCalls, boolean legacy) {
            this(names, maxCalls, legacy, false);
        }

        Selection(Set<String> names, int maxCalls) {
            this(names, maxCalls, false);
        }

        Selection withCompleteDeltas() {
            return legacy || maxCalls == 0 ? this : new Selection(names, maxCalls, false, true);
        }
    }

    /** Read only a previously validated body. Text requests reuse the empty selection. */
    static Selection selection(JsonNode body) {
        var legacy = legacySelection(body);
        if (legacy != null) return legacy;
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
        private boolean inferredIndices;

        Stream(Selection selection) {
            this.selection = selection;
        }

        JsonNode accept(JsonNode calls) {
            if (!array(calls) || calls.size() > selection.maxCalls()) throw Failure.provider();
            boolean omitted = !calls.get(0).has("index");
            if (started != 0 && omitted != inferredIndices) throw Failure.provider();
            if (omitted) return wholeCalls(calls);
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
            return calls;
        }

        // Some OpenAI-compatible streams omit indices for independent, fully formed calls. Never
        // guess which earlier call an unindexed fragment belongs to, or mix the modes in a choice.
        private JsonNode wholeCalls(JsonNode calls) {
            if (!selection.completeDeltas()
                    || started + calls.size() > selection.maxCalls()
                    || !OpenAiTools.calls(calls, selection)) throw Failure.provider();
            inferredIndices = true;
            var projected = OpenAiChatJson.JSON.createArrayNode();
            for (var call : calls) {
                var id = call.get("id").textValue();
                if (!OpenAiChatJson.wellFormedUnicode(id)
                        || !ids.add(id)
                        || !argumentsStrictJson(
                                call.get("function").get("arguments").textValue())) throw Failure.provider();
                projected.addObject().setAll((ObjectNode) call).put("index", started);
                arguments.set(started++);
            }
            return projected;
        }

        boolean inferredIndices() {
            return inferredIndices;
        }

        boolean complete() {
            return started != 0 && arguments.nextClearBit(0) == started;
        }
    }

    /**
     * Bounded per-choice state for one legacy {@code delta.function_call} fragment. The first fragment carries the name
     * and every fragment contributes arguments, which are accumulated and held until a validated
     * {@code function_call} finish emits the single complete object; fragments are never forwarded as they arrive.
     * A legacy stream exposes a single call, so it is authorized against the request's declared function names before
     * anything is emitted, and a name never changes once present.
     */
    static final class LegacyStream {
        private final Selection selection;
        private final StringBuilder buffer = new StringBuilder();
        private String name;

        LegacyStream(Selection selection) {
            this.selection = selection;
        }

        void accept(JsonNode functionCall) {
            if (!(functionCall instanceof tools.jackson.databind.node.ObjectNode node)
                    || !FUNCTION.containsAll(node.propertyNames())) throw Failure.provider();
            boolean hasName = node.has("name");
            boolean hasArguments = node.has("arguments");
            // An empty fragment and any post-start fragment without arguments are refused.
            if (!hasName && !hasArguments) throw Failure.provider();
            if (hasName) {
                if (this.name != null
                        || !name(node.path("name"))
                        || !selection.names().contains(node.get("name").textValue())) throw Failure.provider();
                this.name = node.get("name").textValue();
            } else if (this.name == null) {
                throw Failure.provider();
            }
            if (hasArguments) {
                var arguments = node.get("arguments");
                if (!arguments.isTextual()) throw Failure.provider();
                if (buffer.length() + arguments.textValue().length() > MAX_LEGACY_ARGUMENTS) throw Failure.provider();
                buffer.append(arguments.textValue());
            }
        }

        /**
         * A completed legacy call: the declared name and the exact buffered arguments, which must be one bounded
         * strict JSON object. Returns nothing usable unless every fragment validated.
         */
        tools.jackson.databind.node.ObjectNode complete() {
            if (name == null || !argumentsStrictJson(buffer.toString())) throw Failure.provider();
            return OpenAiChatJson.JSON.createObjectNode().put("name", name).put("arguments", buffer.toString());
        }
    }
}
