package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ContextForge-compatible tool output guard. Supports MCP content/resource text and structuredContent.
 * Security budgets intentionally leave oversized/deep structures unchanged rather than recursively walking attacker input.
 */
public final class OutputLengthGuardPlugin implements CleverPlugin {
    @Override
    public String name() {
        return "OutputLengthGuardPlugin";
    }

    @Override
    public String description() {
        return "Guards tool outputs by character/token length with block or truncate strategies";
    }

    @Override
    public String author() {
        return "Clever";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.TOOL_POST_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("security", "output", "guard");
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 50;
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config.parse(config);
            return List.of();
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/OutputLengthGuardPlugin.java:68", invalid);
            return List.of(invalid.getMessage());
        }
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode configNode) {
        Config config = Config.parse(configNode);
        JsonNode source = context.result();
        if (source == null || source.isNull()) return PluginDecision.allow(source);
        Processed processed = processResult(source.deepCopy(), config);
        if (processed.violation() != null) return PluginDecision.deny(processed.violation());
        return PluginDecision.allow(processed.value());
    }

    private static Processed processResult(JsonNode source, Config config) {
        if (source.isTextual()) return processStringNode(source.textValue(), config);
        if (source.isArray()) return processArray((ArrayNode) source, config);
        if (!source.isObject()) return Processed.same(source);

        ObjectNode object = (ObjectNode) source;
        String structuredKey = object.hasNonNull("structuredContent")
                ? "structuredContent"
                : object.hasNonNull("structured_content") ? "structured_content" : null;
        if (structuredKey != null) {
            JsonNode structured = object.get(structuredKey);
            NodeBudget budget = new NodeBudget(config.maxStructureSize());
            Processed processed = processStructured(structured.deepCopy(), config, budget, 0);
            if (processed.violation() != null) return processed;
            if (processed.changed()) {
                object.set(structuredKey, processed.value());
                ArrayNode content = object.arrayNode();
                ObjectNode item = object.objectNode();
                item.put("type", "text");
                item.put("text", processed.value().toString());
                content.add(item);
                object.set("content", content);
                return Processed.changed(object);
            }
        }

        JsonNode content = object.get("content");
        if (content != null && content.isArray()) {
            Processed processed = processMcpContent((ArrayNode) content.deepCopy(), config);
            if (processed.violation() != null) return processed;
            if (processed.changed()) {
                object.set("content", processed.value());
                return Processed.changed(object);
            }
        }

        JsonNode text = object.get("text");
        if (text != null && text.isTextual()) {
            Processed processed = processStringNode(text.textValue(), config);
            if (processed.violation() != null) return processed;
            if (processed.changed()) {
                object.set("text", processed.value());
                return Processed.changed(object);
            }
        }
        return Processed.same(object);
    }

    private static Processed processArray(ArrayNode array, Config config) {
        if (array.size() > config.maxStructureSize()) return Processed.same(array);
        boolean contentLike =
                !array.isEmpty() && array.get(0).isObject() && array.get(0).has("type");
        if (contentLike) return processMcpContent(array, config);

        boolean changed = false;
        for (int i = 0; i < array.size(); i++) {
            JsonNode value = array.get(i);
            if (!value.isTextual()) continue;
            Processed processed = processStringNode(value.textValue(), config);
            if (processed.violation() != null) return processed;
            if (processed.changed()) {
                array.set(i, processed.value());
                changed = true;
            }
        }
        return changed ? Processed.changed(array) : Processed.same(array);
    }

    private static Processed processMcpContent(ArrayNode content, Config config) {
        if (content.size() > config.maxStructureSize()) return Processed.same(content);
        boolean changed = false;
        for (int i = 0; i < content.size(); i++) {
            JsonNode itemNode = content.get(i);
            if (!itemNode.isObject()) continue;
            ObjectNode item = (ObjectNode) itemNode;
            String type = item.path("type").asText("");
            if ("text".equals(type) && item.path("text").isTextual()) {
                Processed processed = processStringNode(item.get("text").textValue(), config);
                if (processed.violation() != null) return processed;
                if (processed.changed()) {
                    item.set("text", processed.value());
                    changed = true;
                }
            } else if ("resource".equals(type)
                    && item.path("resource").isObject()
                    && item.path("resource").path("text").isTextual()) {
                ObjectNode resource = (ObjectNode) item.get("resource");
                Processed processed = processStringNode(resource.get("text").textValue(), config);
                if (processed.violation() != null) return processed;
                if (processed.changed()) {
                    resource.set("text", processed.value());
                    changed = true;
                }
            }
        }
        return changed ? Processed.changed(content) : Processed.same(content);
    }

    private static Processed processStructured(JsonNode node, Config config, NodeBudget budget, int depth) {
        if (depth > config.maxRecursionDepth() || !budget.take()) return Processed.same(node);
        if (node.isTextual()) return processStringNode(node.textValue(), config);
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            if (array.size() > config.maxStructureSize()) return Processed.same(array);
            boolean changed = false;
            for (int i = 0; i < array.size(); i++) {
                Processed processed = processStructured(array.get(i).deepCopy(), config, budget, depth + 1);
                if (processed.violation() != null) return processed;
                if (processed.changed()) {
                    array.set(i, processed.value());
                    changed = true;
                }
            }
            return changed ? Processed.changed(array) : Processed.same(array);
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            if (object.size() > config.maxStructureSize()) return Processed.same(object);
            boolean changed = false;
            List<Map.Entry<String, JsonNode>> fields = new ArrayList<>();
            object.properties().iterator().forEachRemaining(fields::add);
            for (Map.Entry<String, JsonNode> entry : fields) {
                Processed processed = processStructured(entry.getValue().deepCopy(), config, budget, depth + 1);
                if (processed.violation() != null) return processed;
                if (processed.changed()) {
                    object.set(entry.getKey(), processed.value());
                    changed = true;
                }
            }
            return changed ? Processed.changed(object) : Processed.same(object);
        }
        return Processed.same(node);
    }

    private static Processed processStringNode(String text, Config config) {
        if (text == null || text.length() > config.maxTextLength() || numericString(text)) {
            return Processed.same(StringNode.valueOf(text));
        }
        int length = text.length();
        int tokens = length / config.charsPerToken();
        boolean belowMin = "token".equals(config.limitMode())
                ? config.minTokens() > 0 && tokens < config.minTokens()
                : config.minChars() > 0 && length < config.minChars();
        boolean aboveMax = "token".equals(config.limitMode())
                ? config.maxTokens() != null && config.maxTokens() > 0 && tokens > config.maxTokens()
                : config.maxChars() != null && config.maxChars() > 0 && length > config.maxChars();
        if (!belowMin && !aboveMax) return Processed.same(StringNode.valueOf(text));

        if ("block".equals(config.strategy())) {
            return Processed.violation(
                    aboveMax
                            ? ("token".equals(config.limitMode())
                                    ? "Output estimated token count out of bounds"
                                    : "Output length out of bounds")
                            : "Output length below minimum");
        }
        if (!aboveMax) return Processed.same(StringNode.valueOf(text));

        int maxChars = "token".equals(config.limitMode())
                ? Math.min(config.maxTextLength(), config.maxTokens() * config.charsPerToken())
                : config.maxChars();
        String truncated = truncate(text, maxChars, config.ellipsis(), config.wordBoundary());
        return truncated.equals(text)
                ? Processed.same(StringNode.valueOf(text))
                : Processed.changed(StringNode.valueOf(truncated));
    }

    private static String truncate(String text, int maxChars, String ellipsis, boolean wordBoundary) {
        if (maxChars <= 0 || text.length() <= maxChars) return text;
        String suffix = ellipsis == null ? "" : ellipsis;
        if (suffix.length() >= maxChars) return suffix.substring(0, maxChars);
        int limit = maxChars - suffix.length();
        int cut = limit;
        if (wordBoundary && cut > 0) {
            int candidate = -1;
            for (int i = cut; i > 0; i--) {
                if (Character.isWhitespace(text.charAt(i - 1))) {
                    candidate = i - 1;
                    break;
                }
            }
            if (candidate > 0) cut = candidate;
        }
        return text.substring(0, Math.max(0, cut)).stripTrailing() + suffix;
    }

    private static boolean numericString(String value) {
        if (value == null || value.isBlank()) return false;
        int start = value.charAt(0) == '-' || value.charAt(0) == '+' ? 1 : 0;
        boolean digit = false;
        boolean dot = false;
        for (int i = start; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isDigit(ch)) {
                digit = true;
                continue;
            }
            if (ch == '.' && !dot) {
                dot = true;
                continue;
            }
            return false;
        }
        return digit;
    }

    private record Processed(JsonNode value, boolean changed, String violation) {
        static Processed same(JsonNode value) {
            return new Processed(value, false, null);
        }

        static Processed changed(JsonNode value) {
            return new Processed(value, true, null);
        }

        static Processed violation(String reason) {
            return new Processed(null, false, reason);
        }
    }

    private static final class NodeBudget {
        private int remaining;

        private NodeBudget(int remaining) {
            this.remaining = remaining;
        }

        private boolean take() {
            return remaining-- > 0;
        }
    }

    private record Config(
            int minChars,
            Integer maxChars,
            int minTokens,
            Integer maxTokens,
            int charsPerToken,
            String limitMode,
            String strategy,
            String ellipsis,
            boolean wordBoundary,
            int maxTextLength,
            int maxStructureSize,
            int maxRecursionDepth) {
        private static Config parse(JsonNode node) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            int minChars = integer(node, "min_chars", 0, 0, Integer.MAX_VALUE);
            Integer maxChars = nullablePositive(node, "max_chars", 15_000);
            int minTokens = integer(node, "min_tokens", 0, 0, Integer.MAX_VALUE);
            Integer maxTokens = nullablePositive(node, "max_tokens", null);
            int charsPerToken = integer(node, "chars_per_token", 4, 1, 10);
            String limitMode = enumText(node, "limit_mode", "character", Set.of("character", "token"));
            String strategy = enumText(node, "strategy", "truncate", Set.of("truncate", "block"));
            String ellipsis = text(node, "ellipsis", "…", 20);
            boolean wordBoundary = bool(node, "word_boundary", false);
            int maxTextLength = integer(node, "max_text_length", 1_000_000, 1, Integer.MAX_VALUE);
            int maxStructureSize = integer(node, "max_structure_size", 10_000, 1, 1_000_000);
            int maxRecursionDepth = integer(node, "max_recursion_depth", 100, 1, 1_000);
            if (maxChars != null && maxChars > 0 && minChars > 0 && minChars >= maxChars) {
                throw new IllegalArgumentException("min_chars must be less than max_chars");
            }
            if (maxTokens != null && maxTokens > 0 && minTokens > 0 && minTokens >= maxTokens) {
                throw new IllegalArgumentException("min_tokens must be less than max_tokens");
            }
            return new Config(
                    minChars,
                    maxChars,
                    minTokens,
                    maxTokens,
                    charsPerToken,
                    limitMode,
                    strategy,
                    ellipsis,
                    wordBoundary,
                    maxTextLength,
                    maxStructureSize,
                    maxRecursionDepth);
        }
    }

    private static int integer(JsonNode node, String field, int fallback, int min, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        int parsed = value.intValue();
        if (parsed < min || parsed > max)
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        return parsed;
    }

    private static Integer nullablePositive(JsonNode node, String field, Integer fallback) {
        JsonNode value = node.get(field);
        if (value == null) return fallback;
        if (value.isNull()) return null;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer or null");
        int parsed = value.intValue();
        if (parsed < 0) throw new IllegalArgumentException(field + " must be >= 0");
        return parsed == 0 ? null : parsed;
    }

    private static String enumText(JsonNode node, String field, String fallback, Set<String> allowed) {
        String value = text(node, field, fallback, 64).toLowerCase(java.util.Locale.ROOT);
        if (!allowed.contains(value)) throw new IllegalArgumentException(field + " must be one of " + allowed);
        return value;
    }

    private static String text(JsonNode node, String field, String fallback, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String parsed = value.asText();
        if (parsed.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return parsed;
    }

    private static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.booleanValue();
    }
}
