package icu.funkye.clever.routing;

/**
 * Strict, allocation-light validator for a single HTTP application/json Content-Type.
 * A comma outside a quoted parameter is never a legal singleton media type.
 * Used at A2A ingress and at the MCP projection's outbound reply boundary.
 */
public final class JsonContentType {
    private JsonContentType() {}

    private static final String JSON_MEDIA_TYPE = "application/json";

    public static boolean matches(String value) {
        return matches(value, JSON_MEDIA_TYPE);
    }

    public static boolean matchesEventStream(String value) {
        return matches(value, "text/event-stream");
    }

    private static boolean matches(String value, String mediaType) {
        if (value == null) return false;
        int delimiter = value.indexOf(';');
        if (delimiter < 0) delimiter = value.length();
        // HTTP optional whitespace is only SP/HTAB. String.trim() also
        // strips CR, LF and other control characters, which would turn a
        // malformed or header-injected media type into an accepted value.
        int start = 0;
        while (start < delimiter && ows(value.charAt(start))) start++;
        int end = delimiter;
        while (end > start && ows(value.charAt(end - 1))) end--;
        if (end - start != mediaType.length()) return false;
        for (int index = 0; index < mediaType.length(); index++) {
            char ch = value.charAt(start + index);
            // HTTP tokens use ASCII case-insensitivity, not Unicode folding.
            if (ch >= 'A' && ch <= 'Z') ch = (char) (ch + ('a' - 'A'));
            if (ch != mediaType.charAt(index)) return false;
        }
        int offset = delimiter;
        while (offset < value.length()) {
            if (value.charAt(offset++) != ';') return false;
            while (offset < value.length() && ows(value.charAt(offset))) offset++;
            int nameStart = offset;
            while (offset < value.length() && token(value.charAt(offset))) offset++;
            if (offset == nameStart || offset >= value.length() || value.charAt(offset++) != '=') return false;
            if (offset >= value.length()) return false;
            if (value.charAt(offset) == '"') {
                offset++;
                boolean closed = false;
                while (offset < value.length()) {
                    char ch = value.charAt(offset++);
                    if (ch == '"') {
                        closed = true;
                        break;
                    }
                    if (ch == '\\') {
                        if (offset >= value.length()) return false;
                        ch = value.charAt(offset++);
                    }
                    if (ch != '\t' && (ch < ' ' || ch == 0x7f)) return false;
                }
                if (!closed) return false;
            } else {
                int valueStart = offset;
                while (offset < value.length() && token(value.charAt(offset))) offset++;
                if (offset == valueStart) return false;
            }
            while (offset < value.length() && ows(value.charAt(offset))) offset++;
            if (offset < value.length() && value.charAt(offset) != ';') return false;
        }
        return true;
    }

    private static boolean ows(char value) {
        return value == ' ' || value == '\t';
    }

    private static boolean token(char value) {
        return value >= 'a' && value <= 'z'
                || value >= 'A' && value <= 'Z'
                || value >= '0' && value <= '9'
                || value == 0x60
                || "!#$%&'*+-.^_|~".indexOf(value) >= 0;
    }
}
