package icu.funkye.clever.mcp;

import tools.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.Set;

/** Shared MCP 2026-07-28 metadata key and container semantics. */
public final class McpMetadataSemantics {
    private static final Set<String> RESERVED_UNPREFIXED_KEYS =
            Set.of("progressToken", "traceparent", "tracestate", "baggage");

    private McpMetadataSemantics() {}

    public static boolean validMetaObject(JsonNode meta) {
        if (meta == null || !meta.isObject()) return false;
        Iterator<String> names = meta.propertyNames().iterator();
        while (names.hasNext()) {
            if (!validKey(names.next())) return false;
        }
        return true;
    }

    public static boolean validKey(String key) {
        return validKey(key, false);
    }

    public static boolean validExtensionIdentifier(String key) {
        return validKey(key, true);
    }

    /** Whether the key is reserved for MCP protocol semantics rather than application/plugin rewriting. */
    public static boolean protocolReservedKey(String key) {
        if (key == null) return false;
        if (RESERVED_UNPREFIXED_KEYS.contains(key)) return true;
        int slash = key.indexOf('/');
        if (slash <= 0 || slash != key.lastIndexOf('/')) return false;
        String[] labels = key.substring(0, slash).split("\\.", -1);
        return labels.length > 1 && ("modelcontextprotocol".equals(labels[1]) || "mcp".equals(labels[1]));
    }

    private static boolean validKey(String key, boolean requirePrefix) {
        if (key == null) return false;
        int slash = key.indexOf('/');
        if (slash < 0) return !requirePrefix && validName(key);
        if (slash == 0 || slash != key.lastIndexOf('/')) return false;

        String prefix = key.substring(0, slash);
        String[] labels = prefix.split("\\.", -1);
        if (labels.length == 0) return false;
        for (String label : labels) {
            if (!validLabel(label)) return false;
        }
        return validName(key.substring(slash + 1));
    }

    private static boolean validLabel(String label) {
        if (label == null
                || label.isEmpty()
                || !asciiLetter(label.charAt(0))
                || !asciiAlphaNumeric(label.charAt(label.length() - 1))) {
            return false;
        }
        for (int i = 1; i < label.length() - 1; i++) {
            char ch = label.charAt(i);
            if (!asciiAlphaNumeric(ch) && ch != '-') return false;
        }
        return true;
    }

    private static boolean validName(String name) {
        if (name == null || name.isEmpty()) return true;
        if (!asciiAlphaNumeric(name.charAt(0)) || !asciiAlphaNumeric(name.charAt(name.length() - 1))) {
            return false;
        }
        for (int i = 1; i < name.length() - 1; i++) {
            char ch = name.charAt(i);
            if (!asciiAlphaNumeric(ch) && ch != '-' && ch != '_' && ch != '.') return false;
        }
        return true;
    }

    private static boolean asciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    private static boolean asciiAlphaNumeric(char ch) {
        return asciiLetter(ch) || (ch >= '0' && ch <= '9');
    }
}
