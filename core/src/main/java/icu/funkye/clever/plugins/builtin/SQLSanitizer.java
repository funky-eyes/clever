package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Detects dangerous SQL in configured tool argument fields and optionally strips comments. */
public final class SQLSanitizer implements CleverPlugin {
    private static final List<String> DEFAULT_BLOCKED =
            List.of("\\bDROP\\b", "\\bTRUNCATE\\b", "\\bALTER\\b", "\\bGRANT\\b", "\\bREVOKE\\b");
    private static final Set<String> DEFAULT_FIELDS = Set.of("sql", "query", "statement");

    @Override
    public String name() {
        return "SQLSanitizer";
    }

    @Override
    public String description() {
        return "Detects dangerous SQL patterns and unsafe UPDATE/DELETE statements in tool inputs";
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
        return Set.of(PluginHook.TOOL_PRE_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("security", "sql", "input");
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 45;
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config.parse(config);
            return List.of();
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/SQLSanitizer.java:69", invalid);
            return List.of(invalid.getMessage());
        }
    }

    @Override
    public PluginDecision onToolPreInvoke(ToolPreInvokeContext context, JsonNode configNode) {
        Config config = Config.parse(configNode);
        JsonNode arguments = context.arguments();
        if (arguments == null || !arguments.isObject()) return PluginDecision.allow(arguments);
        ObjectNode output = (ObjectNode) arguments.deepCopy();
        List<String> violations = new ArrayList<>();

        for (String field : config.fields()) {
            JsonNode value = output.get(field);
            if (value == null || !value.isTextual()) continue;
            String original = value.asText();
            if (original.length() > 1_000_000) {
                violations.add(field + ": SQL input exceeds safe inspection size");
                continue;
            }
            String inspected = config.stripComments() ? stripComments(original) : original;
            String upper = inspected.toUpperCase(Locale.ROOT);

            for (Pattern blocked : config.blockedStatements()) {
                if (blocked.matcher(inspected).find()) {
                    violations.add(field + ": blocked SQL statement detected");
                    break;
                }
            }
            if (config.blockDeleteWithoutWhere() && beginsStatement(upper, "DELETE") && !containsWord(upper, "WHERE")) {
                violations.add(field + ": DELETE without WHERE is not allowed");
            }
            if (config.blockUpdateWithoutWhere() && beginsStatement(upper, "UPDATE") && !containsWord(upper, "WHERE")) {
                violations.add(field + ": UPDATE without WHERE is not allowed");
            }
            if (config.requireParameterization()
                    && appearsToContainLiteralValue(inspected)
                    && !containsParameterMarker(inspected)) {
                violations.add(field + ": SQL statement must use parameter markers");
            }
            if (config.stripComments() && !inspected.equals(original)) output.put(field, inspected);
        }

        if (!violations.isEmpty() && config.blockOnViolation()) {
            return PluginDecision.deny(violations.getFirst());
        }
        return PluginDecision.allow(output);
    }

    /** Strip -- and slash-star comments while preserving quoted SQL string/identifier contents. */
    static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        boolean single = false;
        boolean quoted = false;
        boolean backtick = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (single) {
                out.append(ch);
                if (ch == '\'' && next == '\'') {
                    out.append(next);
                    i++;
                } else if (ch == '\'') single = false;
                continue;
            }
            if (quoted) {
                out.append(ch);
                if (ch == '"' && next == '"') {
                    out.append(next);
                    i++;
                } else if (ch == '"') quoted = false;
                continue;
            }
            if (backtick) {
                out.append(ch);
                if (ch == '`') backtick = false;
                continue;
            }
            if (ch == '\'') {
                single = true;
                out.append(ch);
                continue;
            }
            if (ch == '"') {
                quoted = true;
                out.append(ch);
                continue;
            }
            if (ch == '`') {
                backtick = true;
                out.append(ch);
                continue;
            }
            if (ch == '-' && next == '-') {
                i += 2;
                while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                if (i < sql.length()) out.append(sql.charAt(i));
                continue;
            }
            if (ch == '/' && next == '*') {
                i += 2;
                while (i + 1 < sql.length() && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                if (i + 1 < sql.length()) i++;
                out.append(' ');
                continue;
            }
            out.append(ch);
        }
        return out.toString().trim();
    }

    private static boolean beginsStatement(String upper, String statement) {
        return Pattern.compile("^\\s*" + statement + "\\b", Pattern.CASE_INSENSITIVE)
                .matcher(upper)
                .find();
    }

    private static boolean containsWord(String upper, String word) {
        return Pattern.compile("\\b" + word + "\\b", Pattern.CASE_INSENSITIVE)
                .matcher(upper)
                .find();
    }

    private static boolean containsParameterMarker(String sql) {
        return Pattern.compile("(?:\\?|:[A-Za-z_][A-Za-z0-9_]*|\\$[1-9][0-9]*)")
                .matcher(sql)
                .find();
    }

    private static boolean appearsToContainLiteralValue(String sql) {
        String withoutQuotedIdentifiers = sql.replaceAll("\"(?:\"\"|[^\"])*\"", "");
        return Pattern.compile("'(?:''|[^'])*'|(?<![A-Za-z_])[-+]?[0-9]+(?:\\.[0-9]+)?(?![A-Za-z_])")
                .matcher(withoutQuotedIdentifiers)
                .find();
    }

    private record Config(
            Set<String> fields,
            List<Pattern> blockedStatements,
            boolean blockDeleteWithoutWhere,
            boolean blockUpdateWithoutWhere,
            boolean stripComments,
            boolean requireParameterization,
            boolean blockOnViolation) {
        private static Config parse(JsonNode node) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            Set<String> fields = stringSet(node.get("fields"), DEFAULT_FIELDS, "fields", 64, 128);
            List<String> rawPatterns =
                    stringList(node.get("blocked_statements"), DEFAULT_BLOCKED, "blocked_statements", 128, 512);
            List<Pattern> patterns = new ArrayList<>(rawPatterns.size());
            for (String raw : rawPatterns) {
                try {
                    patterns.add(Pattern.compile(raw, Pattern.CASE_INSENSITIVE));
                } catch (PatternSyntaxException invalid) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/plugins/builtin/SQLSanitizer.java:226", invalid);
                    throw new IllegalArgumentException("invalid blocked_statements regex");
                }
            }
            return new Config(
                    fields,
                    List.copyOf(patterns),
                    bool(node, "block_delete_without_where", true),
                    bool(node, "block_update_without_where", true),
                    bool(node, "strip_comments", true),
                    bool(node, "require_parameterization", false),
                    bool(node, "block_on_violation", true));
        }
    }

    private static Set<String> stringSet(
            JsonNode node, Set<String> fallback, String field, int maxItems, int maxLength) {
        return Set.copyOf(stringList(node, List.copyOf(fallback), field, maxItems, maxLength));
    }

    private static List<String> stringList(
            JsonNode node, List<String> fallback, String field, int maxItems, int maxLength) {
        if (node == null || node.isNull()) return fallback;
        if (!node.isArray()) throw new IllegalArgumentException(field + " must be an array of strings");
        if (node.size() == 0 || node.size() > maxItems)
            throw new IllegalArgumentException(field + " must contain between 1 and " + maxItems + " values");
        List<String> values = new ArrayList<>(node.size());
        for (JsonNode value : node) {
            if (!value.isTextual() || value.asText().isBlank())
                throw new IllegalArgumentException(field + " values must be non-empty strings");
            String text = value.asText().trim();
            if (text.length() > maxLength)
                throw new IllegalArgumentException(field + " value exceeds " + maxLength + " characters");
            values.add(text);
        }
        return List.copyOf(values);
    }

    private static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.booleanValue();
    }
}
