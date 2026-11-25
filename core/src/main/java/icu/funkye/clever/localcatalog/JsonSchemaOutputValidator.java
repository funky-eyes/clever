package icu.funkye.clever.localcatalog;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Bounded, reflection-free JSON Schema assertion subset used for MCP Tool outputSchema enforcement.
 *
 * <p>The validator intentionally covers the assertions emitted by Clever's OpenAPI importer without
 * introducing a reflection/classpath-scanning schema runtime that would weaken Native Image closure.
 * Unsupported external references fail closed. Annotation-only keywords (for example title, format,
 * description, readOnly and writeOnly) do not affect validation.</p>
 *
 * <p>Numeric assertions and evaluated numeric values are limited to 1,000 significant digits and
 * an absolute scale of 10,000. The estimated digit width of a {@code multipleOf} remainder is
 * limited to 4,096, including the scale difference. These bounds prevent compact exponent notation
 * from forcing unbounded decimal arithmetic before an upstream Tool invocation.</p>
 */
final class JsonSchemaOutputValidator {
    static final int DEFAULT_MAX_EVALUATIONS = 20_000;
    static final int DEFAULT_MAX_DEPTH = 96;
    static final int DEFAULT_MAX_VIOLATIONS = 8;
    private static final int MAX_REGEX_LENGTH = 2_048;
    private static final int MAX_REGEX_INPUT_CODEPOINTS = 16_384;
    private static final int MAX_NUMBER_PRECISION = 1_000;
    private static final int MAX_NUMBER_ABSOLUTE_SCALE = 10_000;
    private static final int MAX_REMAINDER_DIGITS = 4_096;
    private static final Set<String> UNSUPPORTED_ASSERTION_KEYWORDS = Set.of(
            "$dynamicRef",
            "$recursiveRef",
            "patternProperties",
            "dependentRequired",
            "dependentSchemas",
            "dependencies",
            "propertyNames",
            "additionalItems",
            "unevaluatedProperties",
            "unevaluatedItems");

    private final int maxEvaluations;
    private final int maxDepth;
    private final int maxViolations;

    JsonSchemaOutputValidator() {
        this(DEFAULT_MAX_EVALUATIONS, DEFAULT_MAX_DEPTH, DEFAULT_MAX_VIOLATIONS);
    }

    JsonSchemaOutputValidator(int maxEvaluations, int maxDepth, int maxViolations) {
        if (maxEvaluations <= 0 || maxDepth <= 0 || maxViolations <= 0) {
            throw new IllegalArgumentException("JSON Schema validation limits must be positive");
        }
        this.maxEvaluations = maxEvaluations;
        this.maxDepth = maxDepth;
        this.maxViolations = maxViolations;
    }

    Result validateSchema(JsonNode schema) {
        if (schema == null || schema.isNull())
            return new Result(
                    false, List.of(new Violation("$schema", "schema", "schema must be an object or boolean")));
        State state = new State(schema, maxEvaluations, maxDepth, maxViolations);
        boolean valid = preflightSchema(
                schema, "$schema", state, 0, java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
        return valid && state.violations.isEmpty()
                ? Result.success()
                : new Result(false, List.copyOf(state.violations));
    }

    Result validate(JsonNode schema, JsonNode value) {
        if (schema == null || schema.isNull()) return Result.success();
        JsonNode instance = value == null ? tools.jackson.databind.node.NullNode.getInstance() : value;
        State state = new State(schema, maxEvaluations, maxDepth, maxViolations);
        if (!preflightSchema(
                schema, "$schema", state, 0, java.util.Collections.newSetFromMap(new IdentityHashMap<>()))) {
            return new Result(false, List.copyOf(state.violations));
        }
        boolean valid = validateNode(schema, instance, "$", state, 0, true);
        return valid && state.violations.isEmpty()
                ? Result.success()
                : new Result(false, List.copyOf(state.violations));
    }

    private boolean preflightSchema(JsonNode schema, String schemaPath, State state, int depth, Set<JsonNode> visited) {
        if (!state.enterSchemaEvaluation(schemaPath)) return false;
        if (depth > state.maxDepth)
            return state.fail(schemaPath, "schemaDepth", "outputSchema depth limit exceeded", true);
        if (schema == null || schema.isNull() || schema.isMissingNode()) {
            return state.fail(schemaPath, "schema", "outputSchema nodes must be objects or booleans", true);
        }
        if (schema.isBoolean()) return true;
        if (!schema.isObject()) return state.fail(schemaPath, "schema", "schema must be an object or boolean", true);
        if (!visited.add(schema)) return true;
        if (!validateSchemaShape(schema, schemaPath, state, true)) return false;
        if (!preflightCollectionWork(schema, schemaPath, state)) return false;

        JsonNode ref = schema.get("$ref");
        if (ref != null) {
            JsonNode target = ref.isTextual() ? resolveLocalRef(state.rootSchema, ref.asText()) : null;
            if (target == null) {
                return state.fail(schemaPath, "$ref", "external or unresolved $ref is not allowed", true);
            }
            if (!preflightSchema(target, schemaPath + ".$ref", state, depth + 1, visited)) return false;
        }

        if (!preflightSchemaMap(schema.get("$defs"), schemaPath + ".$defs", state, depth, visited)) return false;
        if (!preflightSchemaMap(schema.get("properties"), schemaPath + ".properties", state, depth, visited))
            return false;
        for (String keyword : List.of("allOf", "anyOf", "oneOf", "prefixItems")) {
            JsonNode children = schema.get(keyword);
            if (children == null) continue;
            for (int i = 0; i < children.size(); i++) {
                if (!preflightSchema(
                        children.get(i), schemaPath + "." + keyword + "[" + i + "]", state, depth + 1, visited))
                    return false;
            }
        }
        for (String keyword : List.of("additionalProperties", "items", "contains", "not", "if", "then", "else")) {
            JsonNode child = schema.get(keyword);
            if (child != null && !preflightSchema(child, schemaPath + "." + keyword, state, depth + 1, visited))
                return false;
        }
        return true;
    }

    private boolean preflightCollectionWork(JsonNode schema, String path, State state) {
        JsonNode enumValues = schema.get("enum");
        if (enumValues != null && enumValues.isArray() && !state.reserveSchemaWork(path + ".enum", enumValues.size()))
            return false;
        JsonNode required = schema.get("required");
        return required == null || !required.isArray() || state.reserveSchemaWork(path + ".required", required.size());
    }

    private boolean preflightSchemaMap(JsonNode map, String path, State state, int depth, Set<JsonNode> visited) {
        if (map == null) return true;
        Iterator<Map.Entry<String, JsonNode>> fields = map.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!preflightSchema(entry.getValue(), childPath(path, entry.getKey()), state, depth + 1, visited))
                return false;
        }
        return true;
    }

    private boolean validateNode(
            JsonNode schema, JsonNode value, String instancePath, State state, int depth, boolean recordErrors) {
        if (!state.enterEvaluation(instancePath, recordErrors)) return false;
        if (depth > state.maxDepth)
            return state.fail(instancePath, "depth", "validation depth limit exceeded", recordErrors);
        if (value != null && value.isNumber() && !boundedNumber(value))
            return state.fail(instancePath, "numberLimit", "number exceeds validation limits", recordErrors);
        if (schema == null || schema.isNull() || schema.isMissingNode()) return true;
        if (schema.isBoolean()) {
            return schema.asBoolean()
                    || state.fail(instancePath, "falseSchema", "schema rejects every value", recordErrors);
        }
        if (!schema.isObject()) {
            return state.fail(instancePath, "schema", "schema must be an object or boolean", recordErrors);
        }
        if (!validateSchemaShape(schema, instancePath, state, recordErrors)) return false;

        if (!state.enterPair(schema, value)) return true;
        try {
            JsonNode ref = schema.get("$ref");
            if (ref != null && !ref.isNull()) {
                if (!ref.isTextual()) return state.fail(instancePath, "$ref", "$ref must be a string", recordErrors);
                JsonNode target = resolveLocalRef(state.rootSchema, ref.asText());
                if (target == null)
                    return state.fail(instancePath, "$ref", "external or unresolved $ref is not allowed", recordErrors);
                if (!validateNode(target, value, instancePath, state, depth + 1, recordErrors)) return false;
            }

            JsonNode allOf = schema.get("allOf");
            if (allOf != null && allOf.isArray()) {
                for (JsonNode child : allOf) {
                    if (!validateNode(child, value, instancePath, state, depth + 1, recordErrors)) return false;
                }
            }
            JsonNode anyOf = schema.get("anyOf");
            if (anyOf != null && anyOf.isArray() && !anyOf.isEmpty()) {
                boolean matched = false;
                for (JsonNode child : anyOf) {
                    if (validateNode(child, value, instancePath, state, depth + 1, false)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched)
                    return state.fail(instancePath, "anyOf", "value does not match any allowed schema", recordErrors);
            }
            JsonNode oneOf = schema.get("oneOf");
            if (oneOf != null && oneOf.isArray() && !oneOf.isEmpty()) {
                int matches = 0;
                for (JsonNode child : oneOf) {
                    if (validateNode(child, value, instancePath, state, depth + 1, false)) matches++;
                }
                if (matches != 1)
                    return state.fail(instancePath, "oneOf", "value must match exactly one schema", recordErrors);
            }
            JsonNode not = schema.get("not");
            if (not != null && !not.isNull() && validateNode(not, value, instancePath, state, depth + 1, false)) {
                return state.fail(instancePath, "not", "value matches a forbidden schema", recordErrors);
            }
            JsonNode ifSchema = schema.get("if");
            if (ifSchema != null && !ifSchema.isNull()) {
                boolean condition = validateNode(ifSchema, value, instancePath, state, depth + 1, false);
                JsonNode branch = condition ? schema.get("then") : schema.get("else");
                if (branch != null
                        && !branch.isNull()
                        && !validateNode(branch, value, instancePath, state, depth + 1, recordErrors)) return false;
            }

            JsonNode enumValues = schema.get("enum");
            if (enumValues != null && enumValues.isArray()) {
                boolean found = false;
                for (JsonNode allowed : enumValues) {
                    if (!state.consumeWork(instancePath)) return false;
                    if (allowed.equals(value)) {
                        found = true;
                        break;
                    }
                }
                if (!found) return state.fail(instancePath, "enum", "value is not in enum", recordErrors);
            }
            if (schema.has("const") && !schema.get("const").equals(value)) {
                return state.fail(instancePath, "const", "value does not equal const", recordErrors);
            }

            if (!matchesType(schema.get("type"), schema.path("nullable").asBoolean(false), value)) {
                return state.fail(instancePath, "type", "value has an unexpected JSON type", recordErrors);
            }

            if (value.isObject()) {
                if (!validateObject(schema, value, instancePath, state, depth, recordErrors)) return false;
            } else if (value.isArray()) {
                if (!validateArray(schema, value, instancePath, state, depth, recordErrors)) return false;
            } else if (value.isTextual()) {
                if (!validateString(schema, value.asText(), instancePath, state, recordErrors)) return false;
            } else if (value.isNumber()) {
                if (!validateNumber(schema, value.decimalValue(), instancePath, state, recordErrors)) return false;
            }
            return true;
        } finally {
            state.exitPair(schema, value);
        }
    }

    private static boolean validateSchemaShape(JsonNode schema, String path, State state, boolean recordErrors) {
        for (String keyword : UNSUPPORTED_ASSERTION_KEYWORDS) {
            if (schema.has(keyword)) {
                return state.fail(path, keyword, "outputSchema assertion keyword is not supported", recordErrors);
            }
        }
        if (schema.has("$ref") && !schema.get("$ref").isTextual()) {
            return state.fail(path, "$ref", "$ref must be a string", recordErrors);
        }
        if (schema.has("$defs") && !schema.get("$defs").isObject()) {
            return state.fail(path, "$defs", "$defs must be an object", recordErrors);
        }
        if (schema.has("nullable") && !schema.get("nullable").isBoolean()) {
            return state.fail(path, "nullable", "nullable must be boolean", recordErrors);
        }
        if (schema.has("type") && !validTypeKeyword(schema.get("type"))) {
            return state.fail(path, "type", "type must be a supported string or non-empty string array", recordErrors);
        }
        for (String keyword : List.of("allOf", "anyOf", "oneOf")) {
            if (schema.has(keyword)
                    && (!schema.get(keyword).isArray() || schema.get(keyword).isEmpty())) {
                return state.fail(path, keyword, keyword + " must be a non-empty array", recordErrors);
            }
        }
        if (schema.has("enum")
                && (!schema.get("enum").isArray() || schema.get("enum").isEmpty())) {
            return state.fail(path, "enum", "enum must be a non-empty array", recordErrors);
        }
        if (schema.has("required")) {
            JsonNode required = schema.get("required");
            if (!required.isArray()) return state.fail(path, "required", "required must be an array", recordErrors);
            if (required.size() > state.maxEvaluations) {
                return state.fail(path, "schemaBudget", "outputSchema evaluation limit exceeded", recordErrors);
            }
            Set<String> names = new HashSet<>();
            for (JsonNode name : required) {
                if (!name.isTextual() || !names.add(name.asText())) {
                    return state.fail(path, "required", "required entries must be unique strings", recordErrors);
                }
            }
        }
        if (schema.has("properties") && !schema.get("properties").isObject()) {
            return state.fail(path, "properties", "properties must be an object", recordErrors);
        }
        if (schema.has("additionalProperties") && !isSchemaNode(schema.get("additionalProperties"))) {
            return state.fail(
                    path, "additionalProperties", "additionalProperties must be a schema or boolean", recordErrors);
        }
        if (schema.has("prefixItems") && !schema.get("prefixItems").isArray()) {
            return state.fail(path, "prefixItems", "prefixItems must be an array", recordErrors);
        }
        for (String keyword : List.of("items", "contains", "not", "if", "then", "else")) {
            if (schema.has(keyword) && !isSchemaNode(schema.get(keyword))) {
                return state.fail(path, keyword, keyword + " must be a schema or boolean", recordErrors);
            }
        }
        if (schema.has("uniqueItems") && !schema.get("uniqueItems").isBoolean()) {
            return state.fail(path, "uniqueItems", "uniqueItems must be boolean", recordErrors);
        }
        for (String keyword : List.of(
                "minProperties",
                "maxProperties",
                "minItems",
                "maxItems",
                "minContains",
                "maxContains",
                "minLength",
                "maxLength")) {
            if (schema.has(keyword) && !nonNegativeInteger(schema.get(keyword))) {
                return state.fail(path, keyword, keyword + " must be a non-negative integer", recordErrors);
            }
        }
        if (schema.has("pattern")) {
            JsonNode pattern = schema.get("pattern");
            if (!pattern.isTextual()) {
                return state.fail(path, "pattern", "pattern must be a string", recordErrors);
            }
            String expression = pattern.asText();
            if (expression.length() > MAX_REGEX_LENGTH) {
                return state.fail(path, "pattern", "pattern exceeds validation limit", recordErrors);
            }
            try {
                Pattern.compile(expression);
            } catch (PatternSyntaxException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JsonSchemaOutputValidator.java:340",
                        invalid);
                return state.fail(path, "pattern", "schema contains an invalid regular expression", recordErrors);
            }
            if (!safeRegexSubset(expression)) {
                return state.fail(
                        path,
                        "pattern",
                        "pattern uses a regex construct that is not allowed by the bounded validator",
                        recordErrors);
            }
        }
        for (String keyword : List.of("minimum", "maximum")) {
            if (schema.has(keyword) && !schema.get(keyword).isNumber()) {
                return state.fail(path, keyword, keyword + " must be numeric", recordErrors);
            }
            if (schema.has(keyword) && !boundedNumber(schema.get(keyword))) {
                return state.fail(path, keyword, keyword + " exceeds numeric limits", recordErrors);
            }
        }
        if (schema.has("multipleOf")) {
            JsonNode multipleOf = schema.get("multipleOf");
            if (!multipleOf.isNumber()) {
                return state.fail(path, "multipleOf", "multipleOf must be numeric", recordErrors);
            }
            if (!boundedNumber(multipleOf)) {
                return state.fail(path, "multipleOf", "multipleOf exceeds numeric limits", recordErrors);
            }
            if (multipleOf.decimalValue().signum() <= 0) {
                return state.fail(path, "multipleOf", "multipleOf must be positive", recordErrors);
            }
        }
        for (String keyword : List.of("exclusiveMinimum", "exclusiveMaximum")) {
            if (schema.has(keyword)
                    && !(schema.get(keyword).isNumber() || schema.get(keyword).isBoolean())) {
                return state.fail(path, keyword, keyword + " must be numeric or boolean", recordErrors);
            }
            if (schema.has(keyword) && schema.get(keyword).isNumber() && !boundedNumber(schema.get(keyword))) {
                return state.fail(path, keyword, keyword + " exceeds numeric limits", recordErrors);
            }
        }
        return true;
    }

    private static boolean validTypeKeyword(JsonNode type) {
        if (type.isTextual()) return supportedType(type.asText());
        if (!type.isArray() || type.isEmpty()) return false;
        Set<String> values = new HashSet<>();
        for (JsonNode item : type) {
            if (!item.isTextual() || !supportedType(item.asText()) || !values.add(item.asText())) return false;
        }
        return true;
    }

    private static boolean supportedType(String type) {
        return Set.of("null", "object", "array", "string", "boolean", "integer", "number")
                .contains(type);
    }

    private static boolean isSchemaNode(JsonNode node) {
        return node != null && (node.isObject() || node.isBoolean());
    }

    private static boolean nonNegativeInteger(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt() && node.asInt() >= 0;
    }

    private boolean validateObject(
            JsonNode schema, JsonNode value, String path, State state, int depth, boolean recordErrors) {
        int size = value.size();
        if (!minimumCount(schema, "minProperties", size, path, state, recordErrors)) return false;
        if (!maximumCount(schema, "maxProperties", size, path, state, recordErrors)) return false;

        JsonNode required = schema.get("required");
        if (required != null && required.isArray()) {
            for (JsonNode name : required) {
                if (!state.consumeWork(path)) return false;
                if (name.isTextual() && !value.has(name.asText())) {
                    return state.fail(
                            path, "required", "missing required property '" + name.asText() + "'", recordErrors);
                }
            }
        }

        JsonNode properties = schema.get("properties");
        Set<String> declared = new HashSet<>();
        if (properties != null && properties.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields =
                    properties.properties().iterator();
            while (fields.hasNext()) {
                if (!state.consumeWork(path)) return false;
                Map.Entry<String, JsonNode> field = fields.next();
                declared.add(field.getKey());
                JsonNode child = value.get(field.getKey());
                if (child != null
                        && !validateNode(
                                field.getValue(),
                                child,
                                childPath(path, field.getKey()),
                                state,
                                depth + 1,
                                recordErrors)) return false;
            }
        }

        JsonNode additional = schema.get("additionalProperties");
        if (additional != null) {
            Iterator<String> names = value.propertyNames().iterator();
            while (names.hasNext()) {
                if (!state.consumeWork(path)) return false;
                String name = names.next();
                if (declared.contains(name)) continue;
                if (additional.isBoolean() && !additional.asBoolean()) {
                    return state.fail(
                            childPath(path, name),
                            "additionalProperties",
                            "additional property is not allowed",
                            recordErrors);
                }
                if (!additional.isBoolean()
                        && !validateNode(
                                additional, value.get(name), childPath(path, name), state, depth + 1, recordErrors))
                    return false;
            }
        }
        return true;
    }

    private boolean validateArray(
            JsonNode schema, JsonNode value, String path, State state, int depth, boolean recordErrors) {
        int size = value.size();
        if (!minimumCount(schema, "minItems", size, path, state, recordErrors)) return false;
        if (!maximumCount(schema, "maxItems", size, path, state, recordErrors)) return false;
        if (schema.path("uniqueItems").asBoolean(false)) {
            Set<JsonNode> seen = new HashSet<>();
            for (JsonNode item : value) {
                if (!state.consumeWork(path)) return false;
                if (!seen.add(item)) return state.fail(path, "uniqueItems", "array items must be unique", recordErrors);
            }
        }

        int index = 0;
        JsonNode prefix = schema.get("prefixItems");
        if (prefix != null && prefix.isArray()) {
            for (; index < Math.min(prefix.size(), size); index++) {
                if (!validateNode(
                        prefix.get(index), value.get(index), path + "[" + index + "]", state, depth + 1, recordErrors))
                    return false;
            }
        }
        JsonNode items = schema.get("items");
        if (items != null && !items.isNull()) {
            for (int i = index; i < size; i++) {
                if (!validateNode(items, value.get(i), path + "[" + i + "]", state, depth + 1, recordErrors))
                    return false;
            }
        }

        JsonNode contains = schema.get("contains");
        if (contains != null && !contains.isNull()) {
            int matches = 0;
            for (JsonNode item : value) {
                if (validateNode(contains, item, path, state, depth + 1, false)) matches++;
            }
            int min = integerKeyword(schema, "minContains", 1);
            int max = integerKeyword(schema, "maxContains", Integer.MAX_VALUE);
            if (matches < min || matches > max) {
                return state.fail(path, "contains", "array does not satisfy contains cardinality", recordErrors);
            }
        }
        return true;
    }

    private boolean validateString(JsonNode schema, String text, String path, State state, boolean recordErrors) {
        int length = text.codePointCount(0, text.length());
        if (!minimumCount(schema, "minLength", length, path, state, recordErrors)) return false;
        if (!maximumCount(schema, "maxLength", length, path, state, recordErrors)) return false;
        JsonNode patternNode = schema.get("pattern");
        if (patternNode != null && patternNode.isTextual()) {
            String expression = patternNode.asText();
            if (expression.length() > MAX_REGEX_LENGTH) {
                return state.fail(path, "pattern", "pattern exceeds validation limit", recordErrors);
            }
            if (length > MAX_REGEX_INPUT_CODEPOINTS) {
                return state.fail(path, "pattern", "pattern input exceeds validation limit", recordErrors);
            }
            final Pattern compiled;
            try {
                compiled = Pattern.compile(expression);
            } catch (PatternSyntaxException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JsonSchemaOutputValidator.java:531",
                        invalid);
                return state.fail(path, "pattern", "schema contains an invalid regular expression", recordErrors);
            }
            if (!safeRegexSubset(expression)) {
                return state.fail(
                        path,
                        "pattern",
                        "pattern uses a regex construct that is not allowed by the bounded validator",
                        recordErrors);
            }
            if (!compiled.matcher(text).find()) {
                return state.fail(path, "pattern", "string does not match pattern", recordErrors);
            }
        }
        return true;
    }

    /**
     * Conservative subset guard for Java's backtracking regex engine. JSON Schema patterns can originate from
     * imported remote OpenAPI documents, so they must not be able to create unbounded catastrophic backtracking.
     * Backreferences/lookarounds are rejected, as are quantified groups that themselves contain alternation or
     * another quantifier. This intentionally prefers fail-closed interoperability over accepting every Java regex.
     */
    private static boolean safeRegexSubset(String expression) {
        record Group(boolean hasAlternation, boolean hasQuantifier) {
            Group withAlternation() {
                return new Group(true, hasQuantifier);
            }

            Group withQuantifier() {
                return new Group(hasAlternation, true);
            }
        }
        List<Group> groups = new ArrayList<>();
        boolean escaped = false;
        boolean characterClass = false;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (escaped) {
                if ((ch >= '1' && ch <= '9') || ch == 'k') return false;
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (characterClass) {
                if (ch == ']') characterClass = false;
                continue;
            }
            if (ch == '[') {
                characterClass = true;
                continue;
            }
            if (ch == '(') {
                if (i + 1 < expression.length() && expression.charAt(i + 1) == '?') {
                    if (i + 2 >= expression.length() || expression.charAt(i + 2) != ':') return false;
                    i += 2; // Consume the non-capturing group prefix so '?' is not mistaken for a quantifier.
                }
                groups.add(new Group(false, false));
                continue;
            }
            if (ch == '|') {
                if (!groups.isEmpty())
                    groups.set(groups.size() - 1, groups.get(groups.size() - 1).withAlternation());
                continue;
            }
            if (isRegexQuantifierStart(ch)) {
                if (!groups.isEmpty())
                    groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                continue;
            }
            if (ch == ')' && !groups.isEmpty()) {
                Group closed = groups.remove(groups.size() - 1);
                int next = i + 1;
                boolean quantified = next < expression.length() && isRegexQuantifierStart(expression.charAt(next));
                if (quantified && (closed.hasAlternation() || closed.hasQuantifier())) return false;
                if (!groups.isEmpty() && closed.hasQuantifier()) {
                    groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                }
            }
        }
        return !escaped && !characterClass;
    }

    private static boolean isRegexQuantifierStart(char ch) {
        return ch == '*' || ch == '+' || ch == '?' || ch == '{';
    }

    private boolean validateNumber(JsonNode schema, BigDecimal value, String path, State state, boolean recordErrors) {
        JsonNode multiple = schema.get("multipleOf");
        if (multiple != null && multiple.isNumber()) {
            BigDecimal divisor = multiple.decimalValue();
            if (divisor.signum() <= 0)
                return state.fail(path, "multipleOf", "multipleOf must be positive", recordErrors);
            long width =
                    Math.max(value.precision(), divisor.precision()) + Math.abs((long) value.scale() - divisor.scale());
            if (width > MAX_REMAINDER_DIGITS)
                return state.fail(path, "multipleOf", "numeric calculation exceeds validation limits", recordErrors);
            if (value.remainder(divisor).compareTo(BigDecimal.ZERO) != 0) {
                return state.fail(path, "multipleOf", "number is not a multipleOf value", recordErrors);
            }
        }
        JsonNode minimum = schema.get("minimum");
        if (minimum != null && minimum.isNumber()) {
            int cmp = value.compareTo(minimum.decimalValue());
            boolean exclusive = schema.path("exclusiveMinimum").isBoolean()
                    && schema.path("exclusiveMinimum").asBoolean();
            if (cmp < 0 || (exclusive && cmp == 0))
                return state.fail(path, "minimum", "number is below minimum", recordErrors);
        }
        JsonNode maximum = schema.get("maximum");
        if (maximum != null && maximum.isNumber()) {
            int cmp = value.compareTo(maximum.decimalValue());
            boolean exclusive = schema.path("exclusiveMaximum").isBoolean()
                    && schema.path("exclusiveMaximum").asBoolean();
            if (cmp > 0 || (exclusive && cmp == 0))
                return state.fail(path, "maximum", "number is above maximum", recordErrors);
        }
        JsonNode exclusiveMinimum = schema.get("exclusiveMinimum");
        if (exclusiveMinimum != null
                && exclusiveMinimum.isNumber()
                && value.compareTo(exclusiveMinimum.decimalValue()) <= 0) {
            return state.fail(path, "exclusiveMinimum", "number must be greater than exclusiveMinimum", recordErrors);
        }
        JsonNode exclusiveMaximum = schema.get("exclusiveMaximum");
        if (exclusiveMaximum != null
                && exclusiveMaximum.isNumber()
                && value.compareTo(exclusiveMaximum.decimalValue()) >= 0) {
            return state.fail(path, "exclusiveMaximum", "number must be less than exclusiveMaximum", recordErrors);
        }
        return true;
    }

    private static boolean boundedNumber(JsonNode value) {
        try {
            BigDecimal decimal = value.decimalValue();
            return decimal.precision() <= MAX_NUMBER_PRECISION
                    && Math.abs((long) decimal.scale()) <= MAX_NUMBER_ABSOLUTE_SCALE;
        } catch (ArithmeticException | NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JsonSchemaOutputValidator.java:674", invalid);
            return false;
        }
    }

    private static boolean matchesType(JsonNode typeNode, boolean nullable, JsonNode value) {
        if (value.isNull() && nullable) return true;
        if (typeNode == null || typeNode.isNull() || typeNode.isMissingNode()) return true;
        if (typeNode.isTextual()) return matchesTypeName(typeNode.asText(), value);
        if (typeNode.isArray()) {
            for (JsonNode type : typeNode) {
                if (type.isTextual() && matchesTypeName(type.asText(), value)) return true;
            }
            return false;
        }
        return false;
    }

    private static boolean matchesTypeName(String type, JsonNode value) {
        return switch (type) {
            case "null" -> value.isNull();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "integer" ->
                value.isIntegralNumber()
                        || (value.isNumber()
                                && value.decimalValue().stripTrailingZeros().scale() <= 0);
            case "number" -> value.isNumber();
            default -> false;
        };
    }

    private static JsonNode resolveLocalRef(JsonNode root, String rawRef) {
        if (rawRef == null || !rawRef.startsWith("#")) return null;
        if ("#".equals(rawRef)) return root;
        String pointer = rawRef.substring(1);
        if (!pointer.startsWith("/") || pointer.indexOf('%') >= 0) return null;
        JsonNode target = root.at(pointer);
        return target.isMissingNode() ? null : target;
    }

    private static boolean minimumCount(
            JsonNode schema, String keyword, int actual, String path, State state, boolean recordErrors) {
        JsonNode node = schema.get(keyword);
        if (node == null || !node.canConvertToInt()) return true;
        int expected = node.asInt();
        return expected >= 0 && actual >= expected
                || state.fail(path, keyword, keyword + " constraint is not satisfied", recordErrors);
    }

    private static boolean maximumCount(
            JsonNode schema, String keyword, int actual, String path, State state, boolean recordErrors) {
        JsonNode node = schema.get(keyword);
        if (node == null || !node.canConvertToInt()) return true;
        int expected = node.asInt();
        return expected >= 0 && actual <= expected
                || state.fail(path, keyword, keyword + " constraint is not satisfied", recordErrors);
    }

    private static int integerKeyword(JsonNode schema, String keyword, int fallback) {
        JsonNode node = schema.get(keyword);
        if (node == null || !node.canConvertToInt()) return fallback;
        int value = node.asInt();
        return value < 0 ? fallback : value;
    }

    private static String childPath(String parent, String field) {
        if (field.matches("[A-Za-z_][A-Za-z0-9_]*")) return parent + "." + field;
        return parent + "['" + field.replace("'", "\\'") + "']";
    }

    record Result(boolean valid, List<Violation> violations) {
        static Result success() {
            return new Result(true, List.of());
        }

        String summary() {
            if (valid) return "valid";
            if (violations.isEmpty()) return "output does not satisfy outputSchema";
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < violations.size(); i++) {
                if (i > 0) out.append("; ");
                Violation v = violations.get(i);
                out.append(v.path())
                        .append(" [")
                        .append(v.keyword())
                        .append("]: ")
                        .append(v.message());
            }
            return out.toString();
        }
    }

    record Violation(String path, String keyword, String message) {}

    private static final class State {
        private final JsonNode rootSchema;
        private final int maxEvaluations;
        private final int maxDepth;
        private final int maxViolations;
        private final List<Violation> violations = new ArrayList<>();
        private final IdentityHashMap<JsonNode, Set<JsonNode>> activePairs = new IdentityHashMap<>();
        private int evaluations;
        private int schemaEvaluations;
        private boolean budgetReported;
        private boolean schemaBudgetReported;

        private State(JsonNode rootSchema, int maxEvaluations, int maxDepth, int maxViolations) {
            this.rootSchema = rootSchema;
            this.maxEvaluations = maxEvaluations;
            this.maxDepth = maxDepth;
            this.maxViolations = maxViolations;
        }

        private boolean enterSchemaEvaluation(String path) {
            return reserveSchemaWork(path, 1);
        }

        private boolean reserveSchemaWork(String path, int units) {
            if (units <= maxEvaluations - schemaEvaluations) {
                schemaEvaluations += units;
                return true;
            }
            if (!schemaBudgetReported) {
                schemaBudgetReported = true;
                fail(path, "schemaBudget", "outputSchema evaluation limit exceeded", true);
            }
            return false;
        }

        private boolean enterEvaluation(String path, boolean recordErrors) {
            return consumeWork(path);
        }

        private boolean consumeWork(String path) {
            if (++evaluations <= maxEvaluations) return true;
            if (!budgetReported) {
                budgetReported = true;
                fail(path, "budget", "validation evaluation limit exceeded", true);
            }
            return false;
        }

        private boolean enterPair(JsonNode schema, JsonNode value) {
            Set<JsonNode> values = activePairs.computeIfAbsent(
                    schema, ignored -> java.util.Collections.newSetFromMap(new IdentityHashMap<>()));
            return values.add(value);
        }

        private void exitPair(JsonNode schema, JsonNode value) {
            Set<JsonNode> values = activePairs.get(schema);
            if (values == null) return;
            values.remove(value);
            if (values.isEmpty()) activePairs.remove(schema);
        }

        private boolean fail(String path, String keyword, String message, boolean recordErrors) {
            if (recordErrors && violations.size() < maxViolations)
                violations.add(new Violation(path, keyword, message));
            return false;
        }
    }
}
