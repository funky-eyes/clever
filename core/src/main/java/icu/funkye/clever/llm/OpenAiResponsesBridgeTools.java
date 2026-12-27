package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiResponses.MAX_ITEMS;

/** The bridge's reversible mapping between Responses tools and the flat Chat tool interface. */
final class OpenAiResponsesBridgeTools {
    private static final String SEARCH = "tool_search";
    private static final Set<String> DECLARATION =
            Set.of("type", "name", "description", "parameters", "strict", "format", "execution", "defer_loading");
    private static final Set<String> NAMESPACE = Set.of("type", "name", "description", "tools");
    private static final Set<String> ADDITIONAL = Set.of("type", "role", "id", "tools");
    private static final Set<String> CALL =
            Set.of("type", "id", "status", "call_id", "name", "namespace", "input", "arguments", "execution");
    private static final Set<String> RESULT = Set.of("type", "id", "status", "call_id", "output", "execution", "tools");
    private static final Set<String> CHOICE = Set.of("type", "name", "namespace");
    private static final Set<String> ALLOWED_TOOLS = Set.of("type", "mode", "tools");

    enum Kind {
        FUNCTION,
        CUSTOM,
        SEARCH
    }

    record Tool(Kind kind, String name, String namespace, ObjectNode definition, boolean deferred) {}

    private final Map<String, Tool> tools;
    private final JsonNode originalTools;
    private final JsonNode originalChoice;
    private final JsonNode nativeInput;
    private final boolean nativeWire;

    private OpenAiResponsesBridgeTools(
            Map<String, Tool> tools,
            JsonNode originalTools,
            JsonNode originalChoice,
            JsonNode nativeInput,
            boolean nativeWire) {
        this.tools = Map.copyOf(tools);
        this.originalTools = originalTools;
        this.originalChoice = originalChoice;
        this.nativeInput = nativeInput;
        this.nativeWire = nativeWire;
    }

    static OpenAiResponsesBridgeTools normalize(ObjectNode body, byte[] source) {
        JsonNode definitions = body.get("tools");
        JsonNode choice = body.get("tool_choice");
        JsonNode input = body.path("input");
        if (!hasExtensions(definitions, choice, input)) return null;

        var direct = new LinkedHashMap<String, Tool>();
        var loaded = new LinkedHashMap<String, Tool>();
        if (definitions != null) collect(definitions, direct, false);
        for (var item : input) {
            if ("additional_tools".equals(item.path("type").stringValue(null))) {
                if (!fields(item, ADDITIONAL)
                        || (item.has("role") && !OpenAiResponses.matches(item.path("role"), "developer"))
                        || (item.has("id") && !OpenAiResponses.id(item.path("id")))) throw invalidInput();
                collect(item.path("tools"), direct, false);
            } else if ("tool_search_output".equals(item.path("type").stringValue(null))) {
                collect(item.path("tools"), loaded, true);
            }
        }
        boolean search = direct.containsKey(SEARCH) && direct.get(SEARCH).kind() == Kind.SEARCH;
        if (!search && (!loaded.isEmpty() || containsSearchHistory(input))) throw invalidInput();
        var active = new LinkedHashMap<String, Tool>();
        direct.forEach((name, tool) -> {
            if (!search || !tool.deferred()) active.put(name, tool);
        });
        loaded.forEach(active::putIfAbsent);
        if (active.size() > MAX_ITEMS) throw invalidTools();
        boolean restricted = choice != null && OpenAiResponses.matches(choice.path("type"), "allowed_tools");
        if (restricted) {
            restrictTools(choice, active);
            body.set("tool_choice", choice.get("mode"));
        }
        if (!active.isEmpty() || definitions != null) {
            var translated = body.putArray("tools");
            active.values().forEach(tool -> translated.add(tool.definition()));
        }
        if (input.isArray()) {
            var history = body.putArray("input");
            var prior = new HashMap<String, Kind>();
            JsonNode precise = null;
            for (int i = 0; i < input.size(); i++) {
                var item = input.get(i);
                if (objectResult(item)) {
                    // Re-read only requests using the new bridge shape. Retain the original parser's
                    // representation elsewhere and never round high-precision result decimals to doubles.
                    if (precise == null) {
                        var exact = OpenAiChatJson.requestObject(source);
                        if (exact == null) throw invalidInput();
                        precise = exact.path("input");
                    }
                    item = precise.path(i);
                }
                var normalized = historyItem(item, prior, restricted ? active.keySet() : null);
                if (normalized != null) history.add(normalized);
            }
        }
        if (!restricted && choice != null && choice.isObject()) {
            String type = choice.path("type").stringValue("");
            if ("any".equals(type) && choice.size() == 1) {
                body.put("tool_choice", "required");
            } else {
                if (!fields(choice, CHOICE)
                        || !Set.of("function", "custom", "tool").contains(type))
                    throw Failure.invalid("tool_choice", "Expected a supported declared tool.");
                String selected = callable(choice);
                var tool = active.get(selected);
                if (tool == null || "custom".equals(type) && tool.kind() != Kind.CUSTOM)
                    throw Failure.invalid("tool_choice", "Select a declared tool.");
                body.putObject("tool_choice").put("type", "function").put("name", selected);
            }
        }
        var nativeInput = nativeSubset(input, definitions, choice, active, search) ? input : null;
        return new OpenAiResponsesBridgeTools(active, definitions, choice, nativeInput, false);
    }

    // Chat has no equivalent subset selector. Narrow both the wire declarations and output validation.
    private static void restrictTools(JsonNode choice, Map<String, Tool> active) {
        var mode = choice.path("mode");
        var selected = choice.path("tools");
        if (!fields(choice, ALLOWED_TOOLS)
                || !(OpenAiResponses.matches(mode, "auto") || OpenAiResponses.matches(mode, "required"))
                || !selected.isArray()
                || selected.isEmpty()
                || selected.size() > MAX_ITEMS) throw invalidChoice();
        var allowed = HashSet.<String>newHashSet(selected.size());
        for (var ref : selected) {
            if (!fields(ref, CHOICE)
                    || !OpenAiResponses.name(ref.path("name"))
                    || ref.has("namespace") && !OpenAiResponses.name(ref.path("namespace"))) throw invalidChoice();
            var kind =
                    switch (ref.path("type").stringValue("")) {
                        case "function" -> Kind.FUNCTION;
                        case "custom" -> Kind.CUSTOM;
                        default -> throw invalidChoice();
                    };
            var flat = callable(ref);
            var tool = active.get(flat);
            if (tool == null
                    || tool.kind() != kind
                    || !tool.name().equals(ref.path("name").textValue())
                    || !Objects.equals(tool.namespace(), ref.path("namespace").stringValue(null))
                    || !allowed.add(flat)) throw invalidChoice();
        }
        active.keySet().retainAll(allowed);
    }

    private static Failure invalidChoice() {
        return Failure.invalid("tool_choice", "Select a nonempty subset of active tools using auto or required.");
    }

    private static boolean objectResult(JsonNode item) {
        return OpenAiResponses.matches(item.path("type"), "function_call_output")
                && item.path("output").isObject();
    }

    private static boolean nativeSubset(
            JsonNode input, JsonNode definitions, JsonNode choice, Map<String, Tool> active, boolean search) {
        if (!input.isArray() && !(search && input.isTextual())) return false;
        if (choice != null && choice.isObject()) {
            String kind = choice.path("type").stringValue("");
            if (!Set.of("function", "custom").contains(kind)) return false;
            var selected = active.get(callable(choice));
            if (selected == null
                    || selected.kind() != ("custom".equals(kind) ? Kind.CUSTOM : Kind.FUNCTION)
                    || !selected.name().equals(choice.path("name").textValue())
                    || !Objects.equals(
                            selected.namespace(), choice.path("namespace").stringValue(null))) return false;
        }
        var names = new HashMap<String, JsonNode>();
        if (definitions != null && !nativeDeclarations(definitions, null, names, search)) return false;
        boolean additional = false;
        for (var item : input) {
            switch (item.path("type").stringValue("message")) {
                case "additional_tools" -> {
                    int previous = names.size();
                    if (!nativeDeclarations(item.path("tools"), null, names, search)) return false;
                    additional |= names.size() > previous;
                }
                case "tool_search_call" -> {
                    if (!search
                            || !OpenAiResponses.name(item.path("call_id"))
                            || OpenAiResponses.searchArgumentBytes(item.path("arguments")) < 0) return false;
                }
                case "tool_search_output" -> {
                    if (!search
                            || !OpenAiResponses.name(item.path("call_id"))
                            || !nativeDeclarations(item.path("tools"), null, names, false)) return false;
                }
                case "custom_tool_call", "custom_tool_call_output" -> {
                    if (item.has("status")
                            || OpenAiResponses.matches(item.path("type"), "custom_tool_call_output")
                                    && !item.path("output").isTextual()) return false;
                }
                case "message" -> {
                    // Native Lite reuses the validated input. Media can require a target-specific projection.
                    for (var part : item.path("content"))
                        if (!Set.of("input_text", "output_text", "refusal")
                                .contains(part.path("type").stringValue(""))) return false;
                }
                case "function_call_output" -> {
                    if (!item.path("output").isTextual()) return false;
                }
                case "function_call", "reasoning" -> {}
                default -> {
                    return false;
                }
            }
        }
        return additional || search;
    }

    private static boolean nativeDeclarations(
            JsonNode declarations, String namespace, Map<String, JsonNode> names, boolean allowDeferred) {
        for (var tool : declarations) {
            if (OpenAiResponses.matches(tool.path("type"), "namespace")) {
                if (!nativeDeclarations(tool.path("tools"), tool.path("name").textValue(), names, allowDeferred))
                    return false;
            } else {
                var format = tool.path("format");
                if (OpenAiResponses.matches(format.path("type"), "grammar")
                        && !Set.of("lark", "regex")
                                .contains(format.path("syntax").stringValue(""))) return false;
                if (!allowDeferred && tool.path("defer_loading").asBoolean(false)) return false;
                String name = OpenAiResponses.matches(tool.path("type"), SEARCH)
                        ? SEARCH
                        : tool.path("name").textValue();
                var previous = names.put(flatName(namespace, name), tool);
                if (names.size() > MAX_ITEMS) return false;
                // Only a matched search result may activate a deferred declaration, once.
                if (previous != null && (allowDeferred || !loadsDeferred(previous, tool))) return false;
            }
        }
        return true;
    }

    private static boolean loadsDeferred(JsonNode declaration, JsonNode loaded) {
        if (!declaration.path("defer_loading").asBoolean(false)) return false;
        var expected = JSON.createObjectNode().setAll((ObjectNode) declaration);
        var actual = JSON.createObjectNode().setAll((ObjectNode) loaded);
        expected.remove("defer_loading");
        actual.remove("defer_loading");
        return expected.equals(actual);
    }

    boolean canUseNative() {
        return nativeInput != null;
    }

    boolean nativeWire() {
        return nativeWire;
    }

    void checkNewCall(JsonNode item) {
        // A reused ID would make the next stateless replay ambiguous.
        var id = item.path("id");
        var callId = item.path("call_id");
        if (!id.isTextual() || !callId.isTextual()) throw Failure.provider();
        for (var prior : nativeInput) {
            if (id.equals(prior.path("id")) || callId.equals(prior.path("call_id"))) throw Failure.provider();
        }
    }

    boolean allowsSearch(OpenAiResponses.Selection selection) {
        var search = tools.get(SEARCH);
        return nativeWire
                && search != null
                && search.kind() == Kind.SEARCH
                && selection.names().contains(SEARCH);
    }

    OpenAiResponses.Request nativeRequest(OpenAiResponses.Request request) {
        if (!canUseNative()) throw invalidInput();
        var body = JSON.createObjectNode().setAll(request.body());
        body.set("input", nativeInput);
        restore(body, "tools", originalTools);
        restore(body, "tool_choice", originalChoice);
        return new OpenAiResponses.Request(
                body,
                request.stream(),
                request.tools(),
                new OpenAiResponsesBridgeTools(tools, originalTools, originalChoice, nativeInput, true),
                request.media(),
                request.originalEffort());
    }

    private static void restore(ObjectNode body, String key, JsonNode value) {
        if (value == null) body.remove(key);
        else body.set(key, value);
    }

    Tool nativeTool(JsonNode item, OpenAiResponses.Selection selection) {
        var name = item.path("name");
        var namespace = item.path("namespace");
        var async = item.path("async");
        var caller = item.path("caller");
        if (!OpenAiResponses.name(name)
                || !absent(namespace) && !OpenAiResponses.name(namespace)
                || !async.isMissingNode() && (!async.isBoolean() || async.booleanValue())
                || !absent(caller)
                        && (!fields(caller, Set.of("type")) || !OpenAiResponses.matches(caller.path("type"), "direct")))
            throw Failure.provider();
        String scope = namespace.stringValue(null);
        String wireName = scope == null ? name.textValue() : scope + "__" + name.textValue();
        var declared = tools.get(wireName);
        if (declared == null
                || !selection.names().contains(wireName)
                || !name.textValue().equals(declared.name())
                || !Objects.equals(scope, declared.namespace())
                || declared.kind()
                        != (OpenAiResponses.matches(item.path("type"), "function_call") ? Kind.FUNCTION : Kind.CUSTOM))
            throw Failure.provider();
        return declared;
    }

    private static boolean hasExtensions(JsonNode definitions, JsonNode choice, JsonNode input) {
        if (definitions != null)
            for (var tool : definitions) {
                if (!OpenAiResponses.matches(tool.path("type"), "function") || tool.has("defer_loading")) return true;
            }
        if (choice != null
                && choice.isObject()
                && (!OpenAiResponses.matches(choice.path("type"), "function") || choice.has("namespace"))) return true;
        for (var item : input) {
            if (item.has("namespace") || objectResult(item)) return true;
            switch (item.path("type").stringValue("")) {
                case "additional_tools",
                        "custom_tool_call",
                        "custom_tool_call_output",
                        "tool_search_call",
                        "tool_search_output" -> {
                    return true;
                }
                default -> {}
            }
        }
        return false;
    }

    private static boolean containsSearchHistory(JsonNode input) {
        for (var item : input) {
            if (OpenAiResponses.matches(item.path("type"), "tool_search_call")
                    || OpenAiResponses.matches(item.path("type"), "tool_search_output")) return true;
        }
        return false;
    }

    private static void collect(JsonNode declarations, LinkedHashMap<String, Tool> catalog, boolean loaded) {
        if (!declarations.isArray() || declarations.size() > MAX_ITEMS) throw invalidTools();
        for (var tool : declarations) {
            if (OpenAiResponses.matches(tool.path("type"), "namespace")) {
                if (!fields(tool, NAMESPACE)
                        || !tool.path("tools").isArray()
                        || tool.path("tools").size() > MAX_ITEMS) throw invalidTools();
                String namespace = name(tool.path("name"));
                String description = optionalText(tool.path("description"));
                for (var member : tool.path("tools")) {
                    register(member, catalog, namespace, description, loaded);
                }
            } else {
                register(tool, catalog, null, "", loaded);
            }
        }
    }

    private static void register(
            JsonNode spec, LinkedHashMap<String, Tool> catalog, String namespace, String group, boolean loaded) {
        if (!fields(spec, DECLARATION)) throw invalidTools();
        Kind kind =
                switch (spec.path("type").stringValue("")) {
                    case "function" -> Kind.FUNCTION;
                    case "custom" -> Kind.CUSTOM;
                    case SEARCH -> Kind.SEARCH;
                    default -> throw invalidTools();
                };
        var parameters = spec.path("parameters");
        var strict = spec.path("strict");
        var deferred = spec.path("defer_loading");
        if ((!absent(parameters) && !parameters.isObject())
                || (!absent(strict) && !strict.isBoolean())
                || (!absent(deferred) && !deferred.isBoolean())) throw invalidTools();
        if (kind == Kind.SEARCH
                && (namespace != null
                        || loaded
                        || spec.has("name")
                        || !OpenAiResponses.matches(spec.path("execution"), "client")
                        || spec.has("format")
                        || spec.has("strict")
                        || spec.has("defer_loading"))) throw invalidTools();
        if (kind != Kind.SEARCH && spec.has("execution")) throw invalidTools();
        if (kind == Kind.CUSTOM && (spec.has("parameters") || spec.has("strict"))) throw invalidTools();
        if (kind == Kind.FUNCTION && spec.has("format")) throw invalidTools();

        String name = kind == Kind.SEARCH ? SEARCH : name(spec.path("name"));
        String flat = flatName(namespace, name);
        var definition = JSON.createObjectNode().put("type", "function").put("name", flat);
        String description = optionalText(spec.path("description"));
        if (!group.isEmpty()) description = description.isEmpty() ? group : group + "\n\n" + description;
        if (kind == Kind.CUSTOM) {
            description += grammar(spec.path("format"));
            var schema = definition.putObject("parameters").put("type", "object");
            schema.putObject("properties").putObject("content").put("type", "string");
            schema.putArray("required").add("content");
        } else {
            if (!absent(parameters)) definition.set("parameters", parameters);
            if (!absent(strict)) definition.set("strict", strict);
            if (kind == Kind.SEARCH) {
                if (description.isEmpty()) description = "Find and load deferred tools by keyword.";
                if (absent(parameters)) {
                    var schema = definition.putObject("parameters").put("type", "object");
                    var properties = schema.putObject("properties");
                    properties.putObject("query").put("type", "string");
                    properties.putObject("limit").put("type", "integer");
                    schema.putArray("required").add("query");
                    schema.put("additionalProperties", false);
                }
            }
        }
        if (!description.isEmpty()) definition.put("description", description);
        var prior = catalog.get(flat);
        if (prior != null) {
            if ((kind == Kind.SEARCH) != (prior.kind() == Kind.SEARCH)) throw invalidTools();
            if (loaded || namespace != null && prior.namespace() == null) return;
            if (namespace != null && !namespace.equals(prior.namespace())) throw invalidTools();
        }
        catalog.put(flat, new Tool(kind, name, namespace, definition, deferred.asBoolean(false)));
        if (catalog.size() > MAX_ITEMS) throw invalidTools();
    }

    private static String grammar(JsonNode format) {
        if (absent(format)) return "";
        if (!fields(format, Set.of("type", "syntax", "definition"))) throw invalidTools();
        if (OpenAiResponses.matches(format.path("type"), "text") && format.size() == 1) return "";
        if (!OpenAiResponses.matches(format.path("type"), "grammar")
                || !format.path("syntax").isTextual()
                || !format.path("definition").isTextual()) throw invalidTools();
        return "\n\nFormat:\n```" + format.get("syntax").textValue() + "\n"
                + format.get("definition").textValue() + "\n```";
    }

    private static JsonNode historyItem(JsonNode item, Map<String, Kind> prior, Set<String> allowed) {
        String type = item.path("type").stringValue("");
        if ("additional_tools".equals(type)) return null;
        if (Set.of("function_call", "custom_tool_call", "tool_search_call").contains(type)) {
            if (!fields(item, CALL)) throw invalidInput();
            var kind = "function_call".equals(type)
                    ? Kind.FUNCTION
                    : "custom_tool_call".equals(type) ? Kind.CUSTOM : Kind.SEARCH;
            var id = item.path("call_id");
            if (!OpenAiResponses.id(id) || prior.putIfAbsent(id.textValue(), kind) != null) throw invalidInput();
            var normalized = shell(item, "function_call");
            if (kind == Kind.SEARCH) {
                if (!OpenAiResponses.matches(item.path("execution"), "client")
                        || item.has("namespace")
                        || item.has("name")
                        || item.has("input")) throw invalidInput();
                var args = item.path("arguments");
                if (!(absent(args) || args.isObject() || args.isTextual())) throw invalidInput();
                normalized
                        .put("name", SEARCH)
                        .put("arguments", absent(args) ? "{}" : args.isTextual() ? args.textValue() : json(args));
            } else {
                if (item.has("execution")) throw invalidInput();
                normalized.put("name", callable(item));
                if (kind == Kind.CUSTOM) {
                    if (!item.path("input").isTextual() || item.has("arguments")) throw invalidInput();
                    normalized.put("arguments", json(JSON.createObjectNode().set("content", item.get("input"))));
                } else {
                    if (!item.path("arguments").isTextual() || item.has("input")) throw invalidInput();
                    normalized.set("arguments", item.get("arguments"));
                }
            }
            return normalized;
        }
        if (Set.of("function_call_output", "custom_tool_call_output", "tool_search_output")
                .contains(type)) {
            if (!fields(item, RESULT)) throw invalidInput();
            var kind = "function_call_output".equals(type)
                    ? Kind.FUNCTION
                    : "custom_tool_call_output".equals(type) ? Kind.CUSTOM : Kind.SEARCH;
            var id = item.path("call_id");
            if (!OpenAiResponses.id(id) || prior.get(id.textValue()) != kind) throw invalidInput();
            var normalized = shell(item, "function_call_output");
            if (kind == Kind.SEARCH) {
                if (!OpenAiResponses.matches(item.path("execution"), "client") || item.has("output"))
                    throw invalidInput();
                var matches = new LinkedHashMap<String, Tool>();
                collect(item.path("tools"), matches, true);
                if (allowed != null) matches.keySet().retainAll(allowed);
                normalized.put(
                        "output",
                        matches.isEmpty()
                                ? "No tools matched the search."
                                : "These tools are now loaded and can be called: "
                                        + String.join(", ", matches.keySet()));
            } else {
                if (item.has("execution") || item.has("tools")) throw invalidInput();
                var output = item.path("output");
                if (kind == Kind.FUNCTION
                        && !output.isTextual()
                        && (!(output instanceof ObjectNode result) || !OpenAiChatJson.wellFormedJsonStrings(result)))
                    throw invalidInput();
                normalized.put("output", absent(output) ? "" : output.isTextual() ? output.textValue() : json(output));
            }
            return normalized;
        }
        return item;
    }

    private static ObjectNode shell(JsonNode item, String type) {
        var result = JSON.createObjectNode().put("type", type);
        result.set("call_id", item.get("call_id"));
        for (String field : new String[] {"id", "status"}) {
            if (item.has(field)) result.set(field, item.get(field));
        }
        return result;
    }

    private static String callable(JsonNode value) {
        var namespace = value.path("namespace");
        return flatName(absent(namespace) ? null : name(namespace), name(value.path("name")));
    }

    private static String flatName(String namespace, String name) {
        String flat = namespace == null ? name : namespace + "__" + name;
        if (flat.length() > 64) throw invalidTools();
        return flat;
    }

    private static String name(JsonNode value) {
        if (!OpenAiResponses.name(value)) throw invalidTools();
        return value.textValue();
    }

    private static String optionalText(JsonNode value) {
        if (absent(value)) return "";
        if (!value.isTextual()) throw invalidTools();
        return value.textValue();
    }

    private static boolean absent(JsonNode value) {
        return value.isNull() || value.isMissingNode();
    }

    private static boolean fields(JsonNode object, Set<String> fields) {
        return object.isObject() && fields.containsAll(object.propertyNames());
    }

    private static Failure invalidInput() {
        return Failure.invalid("input", "Invalid client tool declaration or call history.");
    }

    private static Failure invalidTools() {
        return Failure.invalid("tools", "Invalid or unsupported bridge tool declaration.");
    }

    private static String json(JsonNode node) {
        return JSON.writeValueAsString(node);
    }

    Tool tool(JsonNode name) {
        return name.isTextual() ? tool(name.textValue()) : null;
    }

    Tool tool(String name) {
        return tools.get(name);
    }

    void response(ObjectNode response) {
        if (originalTools == null) response.putArray("tools");
        else response.set("tools", originalTools);
        if (originalChoice == null) response.put("tool_choice", "auto");
        else response.set("tool_choice", originalChoice);
        for (var item : response.path("output")) {
            var tool = tool(item.path("name"));
            if (tool != null && OpenAiResponses.matches(item.path("type"), "function_call"))
                projectItem((ObjectNode) item, tool);
        }
    }

    static String customInput(String arguments) {
        var body = OpenAiChatJson.object(arguments.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return body != null && body.path("content").isTextual()
                ? body.get("content").textValue()
                : arguments;
    }

    static void projectItem(ObjectNode item, Tool tool) {
        if (tool.kind() == Kind.SEARCH) {
            item.put("type", "tool_search_call").put("execution", "client").remove("name");
            String argument = item.remove("arguments").textValue();
            var searchArgs = argument.isBlank()
                    ? JSON.createObjectNode()
                    : OpenAiChatJson.object(argument.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (searchArgs == null) {
                item.put("status", "incomplete");
                searchArgs = JSON.createObjectNode();
            }
            item.set("arguments", searchArgs);
            return;
        }
        item.put("name", tool.name());
        if (tool.namespace() != null) item.put("namespace", tool.namespace());
        if (tool.kind() == Kind.CUSTOM) {
            String arguments = item.remove("arguments").textValue();
            item.put("type", "custom_tool_call").put("input", customInput(arguments));
        }
    }
}
