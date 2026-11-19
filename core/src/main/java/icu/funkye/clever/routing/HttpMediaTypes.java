package icu.funkye.clever.routing;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Strict parsing for representation media types used at transport security boundaries. */
public final class HttpMediaTypes {
    private HttpMediaTypes() {}

    /** Accept application/json case-insensitively with optional syntactically valid parameters. */
    public static boolean isApplicationJson(String value) {
        return isMediaType(value, "application", "json");
    }

    /** Accept text/event-stream case-insensitively with optional syntactically valid parameters. */
    public static boolean isTextEventStream(String value) {
        return isMediaType(value, "text", "event-stream");
    }

    /**
     * Match one exact media type with optional syntactically valid parameters.
     * Duplicate parameter names are rejected because their interpretation is not unambiguous across HTTP stacks.
     */
    public static boolean isMediaType(String value, String expectedType, String expectedSubtype) {
        if (value == null || expectedType == null || expectedSubtype == null) return false;
        int length = value.length();
        int cursor = skipOws(value, 0);
        int typeEnd = readTokenEnd(value, cursor);
        if (typeEnd == cursor || !expectedType.equalsIgnoreCase(value.substring(cursor, typeEnd))) return false;
        cursor = typeEnd;
        if (cursor >= length || value.charAt(cursor) != '/') return false;
        cursor++;
        int subtypeEnd = readTokenEnd(value, cursor);
        if (subtypeEnd == cursor || !expectedSubtype.equalsIgnoreCase(value.substring(cursor, subtypeEnd)))
            return false;
        cursor = subtypeEnd;

        Set<String> parameterNames = new HashSet<>();
        while (true) {
            cursor = skipOws(value, cursor);
            if (cursor == length) return true;
            if (value.charAt(cursor) != ';') return false;
            cursor = skipOws(value, cursor + 1);

            int nameEnd = readTokenEnd(value, cursor);
            if (nameEnd == cursor) return false;
            String name = value.substring(cursor, nameEnd).toLowerCase(Locale.ROOT);
            if (!parameterNames.add(name)) return false;
            cursor = skipOws(value, nameEnd);
            if (cursor >= length || value.charAt(cursor) != '=') return false;
            cursor = skipOws(value, cursor + 1);
            if (cursor >= length) return false;

            if (value.charAt(cursor) == '"') {
                cursor = readQuotedStringEnd(value, cursor);
                if (cursor < 0) return false;
            } else {
                int parameterEnd = readTokenEnd(value, cursor);
                if (parameterEnd == cursor) return false;
                cursor = parameterEnd;
            }
        }
    }

    private static int skipOws(String value, int cursor) {
        while (cursor < value.length()) {
            char ch = value.charAt(cursor);
            if (ch != ' ' && ch != '\t') break;
            cursor++;
        }
        return cursor;
    }

    private static int readTokenEnd(String value, int cursor) {
        while (cursor < value.length() && tokenChar(value.charAt(cursor))) cursor++;
        return cursor;
    }

    private static int readQuotedStringEnd(String value, int cursor) {
        cursor++;
        boolean escaped = false;
        while (cursor < value.length()) {
            char ch = value.charAt(cursor++);
            if (escaped) {
                if (!quotedPairChar(ch)) return -1;
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '"') return cursor;
            if (!quotedTextChar(ch)) return -1;
        }
        return -1;
    }

    private static boolean tokenChar(char ch) {
        return (ch >= '0' && ch <= '9')
                || (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || switch (ch) {
                    case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true;
                    default -> false;
                };
    }

    private static boolean quotedTextChar(char ch) {
        return ch == '\t' || ch == ' ' || ch == '!' || (ch >= '#' && ch <= '[') || (ch >= ']' && ch <= '~');
    }

    private static boolean quotedPairChar(char ch) {
        return ch == '\t' || ch == ' ' || (ch >= '!' && ch <= '~');
    }
}
