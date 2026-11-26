package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** SEP-2243 x-mcp-header validation and request-header/body consistency checks. */
public final class McpHeaderCodec {
    private static final String BASE64_PREFIX = "=?base64?";
    private static final String BASE64_SUFFIX = "?=";
    private static final BigInteger MAX_SAFE_INTEGER = BigInteger.valueOf(9_007_199_254_740_991L);
    private static final BigInteger MIN_SAFE_INTEGER = MAX_SAFE_INTEGER.negate();
    // The registered upstream schema is not necessarily trusted. Match the bounded
    // JSON Schema engine's structural budget and independently bound mirrored headers.
    private static final int MAX_HEADER_SCHEMA_DEPTH = 96;
    private static final int MAX_HEADER_SCHEMA_NODES = 20_000;
    private static final int MAX_HEADER_BINDINGS = 128;

    private McpHeaderCodec() {}

    public static boolean validToolDefinition(JsonNode tool) {
        try {
            headerBindings(tool.path("inputSchema"));
            return true;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:38", e);
            return false;
        }
    }

    public static void validateToolCall(JsonNode tool, JsonNode arguments, GatewayRequest request)
            throws McpServiceException {
        List<Binding> bindings;
        try {
            bindings = headerBindings(tool.path("inputSchema"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:50", e);
            throw new McpServiceException(-32602, "Invalid tool x-mcp-header schema: " + e.getMessage());
        }
        if (arguments == null || !arguments.isObject()) {
            throw new McpServiceException(-32602, "tools/call arguments must be an object");
        }
        for (Binding binding : bindings) {
            JsonNode value = valueAt(arguments, binding.path());
            String headerName = "mcp-param-" + binding.headerName();
            List<String> actualValues = request.headerValues(headerName);
            if (actualValues.size() > 1) {
                throw new McpServiceException(
                        McpRequestValidator.HEADER_MISMATCH,
                        "Mcp-Param-" + binding.headerName() + " must appear at most once");
            }
            String rawActual = actualValues.isEmpty() ? null : actualValues.getFirst();
            if (value == null || value.isNull()) {
                if (rawActual != null) {
                    throw new McpServiceException(
                            McpRequestValidator.HEADER_MISMATCH,
                            "Mcp-Param-" + binding.headerName() + " is present but the annotated argument is absent");
                }
                continue;
            }
            if (rawActual == null) {
                throw new McpServiceException(
                        McpRequestValidator.HEADER_MISMATCH, "Missing required Mcp-Param-" + binding.headerName());
            }
            String actual;
            try {
                actual = decodeHeaderValue(rawActual);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:83", e);
                throw new McpServiceException(
                        McpRequestValidator.HEADER_MISMATCH, "Malformed Mcp-Param-" + binding.headerName());
            }
            if (!matchesPrimitive(value, binding.type(), actual)) {
                throw new McpServiceException(
                        McpRequestValidator.HEADER_MISMATCH,
                        "Mcp-Param-" + binding.headerName() + " does not match the annotated argument");
            }
        }
    }

    /**
     * Build the trusted transport view for an AppBridge-originated tool call.
     *
     * <p>The View sends JSON-RPC arguments to the Host; it is not the MCP HTTP transport peer and therefore must
     * not be trusted to provide SEP-2243 {@code Mcp-Param-*} headers. Strip every caller-supplied parameter header,
     * derive only schema-declared headers from the final effective arguments, then run the normal header/body
     * consistency validator. The returned immutable request can safely be passed to the normal upstream path.</p>
     */
    public static GatewayRequest prepareAppToolCall(JsonNode tool, JsonNode arguments, GatewayRequest request)
            throws McpServiceException {
        List<Binding> bindings;
        try {
            bindings = headerBindings(tool.path("inputSchema"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:110", e);
            throw new McpServiceException(-32602, "Invalid tool x-mcp-header schema: " + e.getMessage());
        }
        if (arguments == null || !arguments.isObject()) {
            throw new McpServiceException(-32602, "tools/call arguments must be an object");
        }
        if (request == null) throw new McpServiceException(-32603, "App tool request context is unavailable");

        LinkedHashMap<String, List<String>> headers = new LinkedHashMap<>();
        request.headers().forEach((name, values) -> {
            if (!name.toLowerCase(Locale.ROOT).startsWith("mcp-param-")) headers.put(name, values);
        });
        for (Binding binding : bindings) {
            JsonNode value = valueAt(arguments, binding.path());
            if (value == null || value.isNull()) continue;
            String plain = primitiveHeaderValue(value, binding.type());
            headers.put(
                    "mcp-param-" + binding.headerName().toLowerCase(Locale.ROOT), List.of(encodeHeaderValue(plain)));
        }

        GatewayRequest prepared = request.withHeaders(headers);
        validateToolCall(tool, arguments, prepared);
        return prepared;
    }

    /**
     * Rebuild schema-declared parameter headers after MODEL-side policy transforms while preserving unknown
     * {@code Mcp-Param-*} fields for SEP-2243 intermediary forward compatibility.
     *
     * <p>The caller must validate the original client arguments/header pair before applying policy. This method then
     * replaces only bindings declared by the selected Tool schema with values derived from the final effective
     * arguments. Unknown parameter headers and unrelated transport metadata are left untouched.</p>
     */
    public static GatewayRequest prepareModelToolCall(JsonNode tool, JsonNode arguments, GatewayRequest request)
            throws McpServiceException {
        List<Binding> bindings;
        try {
            bindings = headerBindings(tool.path("inputSchema"));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:150", e);
            throw new McpServiceException(-32602, "Invalid tool x-mcp-header schema: " + e.getMessage());
        }
        if (arguments == null || !arguments.isObject()) {
            throw new McpServiceException(-32602, "tools/call arguments must be an object");
        }
        if (request == null) throw new McpServiceException(-32603, "Tool request context is unavailable");

        // The bounded scan has already validated the schema. With no declared
        // bindings, model calls preserve all existing headers and require no rewrite.
        if (bindings.isEmpty()) return request;

        LinkedHashMap<String, List<String>> headers = new LinkedHashMap<>(request.headers());
        for (Binding binding : bindings) {
            String headerName = "mcp-param-" + binding.headerName().toLowerCase(Locale.ROOT);
            headers.remove(headerName);
            JsonNode value = valueAt(arguments, binding.path());
            if (value == null || value.isNull()) continue;
            String plain = primitiveHeaderValue(value, binding.type());
            headers.put(headerName, List.of(encodeHeaderValue(plain)));
        }

        GatewayRequest prepared = request.withHeaders(headers);
        validateToolCall(tool, arguments, prepared);
        return prepared;
    }

    /** Encode a body value for an SEP-2243 mirrored HTTP header. */
    public static String encodeHeaderValue(String value) {
        if (value == null) return null;
        if (requiresBase64(value)) {
            return BASE64_PREFIX
                    + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))
                    + BASE64_SUFFIX;
        }
        return value;
    }

    /** Decode SEP-2243's optional Base64 sentinel representation into the body-comparable string. */
    public static String decodeHeaderValue(String value) {
        if (value == null) return null;
        if (value.startsWith(BASE64_PREFIX) && value.endsWith(BASE64_SUFFIX)) {
            String encoded = value.substring(BASE64_PREFIX.length(), value.length() - BASE64_SUFFIX.length());
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:198", e);
                throw new IllegalArgumentException("invalid Base64 sentinel", e);
            }
            // java.util.Base64.Decoder intentionally accepts omitted padding and non-zero discarded trailing bits.
            // SEP-2243 conformance requires canonical RFC 4648 encoding, so round-trip before trusting the payload.
            if (!Base64.getEncoder().encodeToString(bytes).equals(encoded)) {
                throw new IllegalArgumentException("non-canonical Base64 sentinel");
            }
            try {
                return StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
            } catch (CharacterCodingException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:215", e);
                throw new IllegalArgumentException("Base64 sentinel is not valid UTF-8", e);
            }
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 0x20 && c <= 0x7E) || c == '\t')) {
                throw new IllegalArgumentException("header contains a non-ASCII/control character");
            }
        }
        // A literal string matching the sentinel pattern is required to be Base64 encoded. A malformed
        // half-sentinel is ordinary ASCII and is compared literally.
        return value;
    }

    private static boolean requiresBase64(String value) {
        if (!value.equals(value.strip())) return true;
        if (value.startsWith(BASE64_PREFIX) && value.endsWith(BASE64_SUFFIX)) return true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= 0x20 && c <= 0x7E) || c == '\t')) return true;
        }
        return false;
    }

    private static List<Binding> headerBindings(JsonNode inputSchema) {
        if (inputSchema == null || inputSchema.isMissingNode() || inputSchema.isNull()) return List.of();
        if (!inputSchema.isObject()) throw new IllegalArgumentException("inputSchema must be an object");
        List<Binding> result = new ArrayList<>();
        Map<String, String> seenHeaders = new HashMap<>();
        walkSchema(inputSchema, true, false, List.of(), result, seenHeaders, new TraversalBudget(), 0);
        return List.copyOf(result);
    }

    private static void walkSchema(
            JsonNode node,
            boolean reachable,
            boolean propertyNode,
            List<String> path,
            List<Binding> result,
            Map<String, String> seenHeaders,
            TraversalBudget budget,
            int depth) {
        if (node == null) return;
        budget.visit(depth);
        if (node.isArray()) {
            for (JsonNode child : node) {
                walkSchema(child, false, false, path, result, seenHeaders, budget, depth + 1);
            }
            return;
        }
        if (!node.isObject()) return;

        JsonNode annotation = node.get("x-mcp-header");
        if (annotation != null) {
            if (!reachable || !propertyNode || path.isEmpty()) {
                throw new IllegalArgumentException(
                        "x-mcp-header is only valid on properties statically reachable from the schema root");
            }
            if (!annotation.isTextual()) throw new IllegalArgumentException("x-mcp-header must be a string");
            String header = annotation.asText();
            validateHeaderName(header);
            JsonNode typeNode = node.get("type");
            if (typeNode == null || !typeNode.isTextual())
                throw new IllegalArgumentException("x-mcp-header only supports string, integer, or boolean properties");
            String type = typeNode.asText();
            if (!("string".equals(type) || "integer".equals(type) || "boolean".equals(type))) {
                throw new IllegalArgumentException("x-mcp-header only supports string, integer, or boolean properties");
            }
            String lower = header.toLowerCase(Locale.ROOT);
            String displayPath = String.join(".", path);
            if (seenHeaders.putIfAbsent(lower, displayPath) != null) {
                throw new IllegalArgumentException("x-mcp-header names must be case-insensitively unique");
            }
            if (result.size() >= MAX_HEADER_BINDINGS) {
                throw new IllegalArgumentException("x-mcp-header binding limit exceeded");
            }
            result.add(new Binding(List.copyOf(path), header, type));
        }

        node.properties().iterator().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode child = entry.getValue();
            if (reachable && "properties".equals(key) && child.isObject()) {
                child.properties().iterator().forEachRemaining(property -> {
                    List<String> childPath = new ArrayList<>(path);
                    childPath.add(property.getKey());
                    walkSchema(
                            property.getValue(),
                            true,
                            true,
                            List.copyOf(childPath),
                            result,
                            seenHeaders,
                            budget,
                            depth + 1);
                });
            } else if (!"x-mcp-header".equals(key)) {
                // Crossing any keyword other than properties makes later annotations non-statically-reachable.
                walkSchema(child, false, false, path, result, seenHeaders, budget, depth + 1);
            }
        });
    }

    private static final class TraversalBudget {
        private int visited;

        void visit(int depth) {
            if (depth > MAX_HEADER_SCHEMA_DEPTH || ++visited > MAX_HEADER_SCHEMA_NODES) {
                throw new IllegalArgumentException("x-mcp-header schema traversal limit exceeded");
            }
        }
    }

    private static JsonNode valueAt(JsonNode root, List<String> path) {
        JsonNode current = root;
        for (String segment : path) {
            if (current == null || !current.isObject()) return null;
            current = current.get(segment);
        }
        return current;
    }

    private static String primitiveHeaderValue(JsonNode value, String type) throws McpServiceException {
        return switch (type) {
            case "string" -> {
                if (!value.isTextual()) throw invalidType(type);
                yield value.asText();
            }
            case "boolean" -> {
                if (!value.isBoolean()) throw invalidType(type);
                yield Boolean.toString(value.asBoolean());
            }
            case "integer" -> {
                if (!value.isIntegralNumber()) throw invalidType(type);
                BigInteger expected = value.bigIntegerValue();
                if (expected.compareTo(MIN_SAFE_INTEGER) < 0 || expected.compareTo(MAX_SAFE_INTEGER) > 0) {
                    throw new McpServiceException(-32602, "MCP header integer exceeds JavaScript safe integer range");
                }
                yield expected.toString();
            }
            default -> throw invalidType(type);
        };
    }

    private static boolean matchesPrimitive(JsonNode value, String type, String actual) throws McpServiceException {
        return switch (type) {
            case "string" -> {
                if (!value.isTextual()) throw invalidType(type);
                yield value.asText().equals(actual);
            }
            case "boolean" -> {
                if (!value.isBoolean()) throw invalidType(type);
                yield Boolean.toString(value.asBoolean()).equals(actual);
            }
            case "integer" -> {
                if (!value.isIntegralNumber()) throw invalidType(type);
                BigInteger expected = value.bigIntegerValue();
                if (expected.compareTo(MIN_SAFE_INTEGER) < 0 || expected.compareTo(MAX_SAFE_INTEGER) > 0) {
                    throw new McpServiceException(-32602, "MCP header integer exceeds JavaScript safe integer range");
                }
                try {
                    // SEP-2243 recommends numeric comparison for integer parameter headers
                    // (for example, body 42 and header "42.0" are equivalent).
                    yield new BigDecimal(expected).compareTo(new BigDecimal(actual)) == 0;
                } catch (NumberFormatException e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/McpHeaderCodec.java:382", e);
                    yield false;
                }
            }
            default -> throw invalidType(type);
        };
    }

    private static void validateHeaderName(String value) {
        if (value.isEmpty()) throw new IllegalArgumentException("x-mcp-header must not be empty");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!isTchar(c)) throw new IllegalArgumentException("x-mcp-header is not an RFC field-name token");
        }
    }

    private static boolean isTchar(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || c == '!'
                || c == '#'
                || c == '$'
                || c == '%'
                || c == '&'
                || c == '\''
                || c == '*'
                || c == '+'
                || c == '-'
                || c == '.'
                || c == '^'
                || c == '_'
                || c == '`'
                || c == '|'
                || c == '~';
    }

    private static McpServiceException invalidType(String type) {
        return new McpServiceException(-32602, "MCP header parameter does not match schema type " + type);
    }

    private record Binding(List<String> path, String headerName, String type) {}
}
