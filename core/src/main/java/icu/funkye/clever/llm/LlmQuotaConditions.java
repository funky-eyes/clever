package icu.funkye.clever.llm;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A validated, immutable predicate on the authenticated caller and the selected route. */
public final class LlmQuotaConditions {
    private static final Set<String> GROUP = Set.of("logic", "negate", "children");
    private static final Set<String> LEAF = Set.of("dimension", "operator", "negate", "value");
    private static final Set<String> IDENTITIES = Set.of("api_key", "caller", "member", "team", "model");
    private static final Set<String> OPERATORS = Set.of("==", "~=", "in", "~~", "~*");
    private static final java.util.regex.Pattern TAG =
            java.util.regex.Pattern.compile("(?:tag|model_tag|provider_key_tag):[a-z][a-z0-9_]{0,62}");
    private static final java.util.regex.Pattern REPEATS =
            java.util.regex.Pattern.compile("\\{([0-9]{1,4})(?:,([0-9]{0,4}))?}");
    private static final int MAX_DEPTH = 3;
    private static final int MAX_LEAVES = 16;
    private static final int MAX_LIST = 64;
    private static final int MAX_REFERENCES = 128;

    static final LlmQuotaConditions EMPTY = new LlmQuotaConditions(
            JsonNodeFactory.instance.arrayNode(), new Group(true, false, List.of()), new Parser());

    /** Exact resource references are checked inside the same team transaction as legacy match selectors. */
    public record Reference(String dimension, String id) {}

    private final ArrayNode source;
    private final Group root;
    private final Set<Reference> references;
    private final boolean perTarget;
    private final boolean providerCondition;

    private LlmQuotaConditions(ArrayNode source, Group root, Parser parser) {
        this.source = source.deepCopy();
        this.root = root;
        this.references = Set.copyOf(parser.references);
        this.perTarget = parser.perTarget;
        this.providerCondition = parser.providerCondition;
    }

    static LlmQuotaConditions parse(JsonNode value) {
        if (value == null) return EMPTY;
        if (!(value instanceof ArrayNode array)) throw invalid();
        if (array.isEmpty()) return EMPTY;
        var parser = new Parser();
        var root = new Group(true, false, parser.children(array, 1));
        // Keep room in the shared TEXT definition for selectors, names and up to eight schedules.
        if (array.toString().getBytes(StandardCharsets.UTF_8).length > 48 * 1024) throw invalid();
        return new LlmQuotaConditions(array, root, parser);
    }

    public Set<Reference> references() {
        return references;
    }

    boolean perTarget() {
        return perTarget;
    }

    boolean providerCondition() {
        return providerCondition;
    }

    boolean canVary(String caller, LlmRegistry.Model model) {
        return perTarget && !root.guarantees(true, caller, model);
    }

    boolean matches(String caller, LlmRegistry.Model model) {
        return root.matches(caller, model);
    }

    void write(ObjectNode policy) {
        if (!source.isEmpty()) policy.set("conditions", source.deepCopy());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof LlmQuotaConditions that && source.equals(that.source);
    }

    @Override
    public int hashCode() {
        return source.hashCode();
    }

    private interface Node {
        boolean matches(String caller, LlmRegistry.Model model);

        /** Whether this result is fixed even if a fallback changes provider, account and target tags. */
        boolean guarantees(boolean result, String caller, LlmRegistry.Model model);
    }

    private record Group(boolean and, boolean negate, List<Node> children) implements Node {
        @Override
        public boolean matches(String caller, LlmRegistry.Model model) {
            for (var child : children) {
                if (child.matches(caller, model) != and) return negate == and;
            }
            return negate != and;
        }

        @Override
        public boolean guarantees(boolean result, String caller, LlmRegistry.Model model) {
            boolean required = result != negate;
            // True AND and false OR require all children. For the opposite outcome one is enough.
            boolean all = required == and;
            for (var child : children) {
                if (child.guarantees(required, caller, model) != all) return !all;
            }
            return all;
        }
    }

    private record Leaf(String dimension, String tag, Set<String> values, Pattern pattern, boolean invert)
            implements Node {
        @Override
        public boolean matches(String caller, LlmRegistry.Model model) {
            String first =
                    switch (dimension) {
                        case "team" -> model.teamId();
                        case "caller", "api_key" -> caller;
                        case "member" -> model.selectedMemberId();
                        case "model" -> model.id();
                        case "model_name" -> model.name();
                        case "provider" -> model.providerId();
                        case "tag" -> model.budgetTags().caller().get(tag);
                        case "model_tag" -> model.budgetTags().model().get(tag);
                        case "provider_key_tag" -> model.selectedAccountTags().get(tag);
                        default -> throw new AssertionError(dimension);
                    };
            String second =
                    dimension.equals("model_tag") ? model.budgetTags().target().get(tag) : null;
            // Missing values belong to neither set. Negation applies once, after testing both tag sources.
            if (first == null && second == null) return false;
            return invert != (test(first) || test(second));
        }

        @Override
        public boolean guarantees(boolean result, String caller, LlmRegistry.Model model) {
            return switch (dimension) {
                case "provider", "provider_key_tag" -> false;
                case "model_tag" -> test(model.budgetTags().model().get(tag)) && result != invert;
                default -> matches(caller, model) == result;
            };
        }

        private boolean test(String input) {
            return input != null
                    && (pattern == null
                            ? values.contains(input)
                            : pattern.matcher(input).find());
        }
    }

    private static final class Parser {
        private int leaves;
        private boolean perTarget;
        private boolean providerCondition;
        private final Set<Reference> references = new HashSet<>();

        List<Node> children(JsonNode nodes, int depth) {
            if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > MAX_LEAVES || depth > MAX_DEPTH) throw invalid();
            var result = new ArrayList<Node>(nodes.size());
            for (var raw : nodes) {
                if (!(raw instanceof ObjectNode node)) throw invalid();
                var flag = node.get("negate");
                if (flag != null && !flag.isBoolean()) throw invalid();
                boolean negate = flag != null && flag.booleanValue();
                if (node.has("logic")) {
                    if (!GROUP.containsAll(node.propertyNames())) throw invalid();
                    var logic = text(node.path("logic"));
                    if (!logic.equals("and") && !logic.equals("or")) throw invalid();
                    result.add(new Group(logic.equals("and"), negate, children(node.path("children"), depth + 1)));
                } else {
                    result.add(leaf(node, negate));
                }
            }
            return List.copyOf(result);
        }

        private Leaf leaf(ObjectNode node, boolean negate) {
            if (++leaves > MAX_LEAVES || !LEAF.containsAll(node.propertyNames())) throw invalid();
            var dimension = text(node.path("dimension"));
            var operator = text(node.path("operator"));
            if (!OPERATORS.contains(operator)) throw invalid();
            boolean identity = IDENTITIES.contains(dimension);
            if (!identity
                    && !dimension.equals("model_name")
                    && !dimension.equals("provider")
                    && !TAG.matcher(dimension).matches()) throw invalid();
            var raw = node.path("value");
            var values = new HashSet<String>();
            if (operator.equals("in")) {
                if (!raw.isArray() || raw.isEmpty() || raw.size() > MAX_LIST) throw invalid();
                for (var item : raw) values.add(text(item));
            } else {
                values.add(text(raw));
            }
            Pattern pattern = null;
            if (operator.equals("~~") || operator.equals("~*")) {
                if (identity) throw invalid();
                pattern = compile(text(raw), operator.equals("~*"));
            } else if (identity || dimension.equals("provider")) {
                String resource = dimension.equals("api_key") ? "caller" : dimension;
                for (var id : values) {
                    if (!resource.equals("team") || !id.equals(LlmRegistry.PLATFORM))
                        LlmQuotaPolicy.validateId(id, resource.equals("caller") ? 64 : 36);
                    references.add(new Reference(resource, id));
                }
                if (references.size() > MAX_REFERENCES) throw invalid();
            }
            int colon = dimension.indexOf(':');
            String key = colon < 0 ? dimension : dimension.substring(0, colon);
            providerCondition |= key.equals("provider") || key.equals("provider_key_tag");
            perTarget |= providerCondition || key.equals("model_tag");
            return new Leaf(
                    key, dimension.substring(colon + 1), Set.copyOf(values), pattern, negate != operator.equals("~="));
        }
    }

    private static String text(JsonNode value) {
        if (!value.isTextual()) throw invalid();
        var text = value.textValue();
        if (text.isEmpty()
                || text.length() > 512
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
                || text.getBytes(StandardCharsets.UTF_8).length > 512) throw invalid();
        return text;
    }

    private static Pattern compile(String expression, boolean insensitive) {
        if (expression.getBytes(StandardCharsets.UTF_8).length > 256) throw invalid();
        // Count even escaped repetitions conservatively before asking RE2/J to expand them.
        var counts = REPEATS.matcher(expression);
        int expansion = 1;
        while (counts.find()) {
            String upper = counts.group(2);
            String bound = upper == null || upper.isEmpty() ? counts.group(1) : upper;
            expansion *= Math.max(1, Integer.parseInt(bound));
            if (expansion > 128) throw invalid();
        }
        try {
            var pattern = Pattern.compile(expression, insensitive ? Pattern.CASE_INSENSITIVE : 0);
            if (pattern.programSize() > 512) throw invalid();
            return pattern;
        } catch (PatternSyntaxException invalid) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid quota conditions");
    }
}
