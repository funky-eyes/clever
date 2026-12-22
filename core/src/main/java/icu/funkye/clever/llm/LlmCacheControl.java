package icu.funkye.clever.llm;

import io.netty.util.AsciiString;

import java.util.List;

/** Request-level controls for the gateway's exact and semantic response caches. */
record LlmCacheControl(boolean read, boolean write) {
    private static final LlmCacheControl BYPASS_BOTH = new LlmCacheControl(false, false);

    static LlmCacheControl parse(List<String> fields) {
        boolean read = true;
        boolean write = true;
        for (String field : fields) {
            int start = 0;
            boolean quoted = false;
            for (int index = 0; index <= field.length(); index++) {
                char current = index < field.length() ? field.charAt(index) : ',';
                if (current == ',' && !quoted) {
                    String directive = field.substring(start, index);
                    int equals = directive.indexOf('=');
                    String name = ows(equals < 0 ? directive : directive.substring(0, equals));
                    // no-cache/no-store carrying any argument bypass both caches; bare forms only their own side.
                    boolean noCache = AsciiString.contentEqualsIgnoreCase("no-cache", name);
                    boolean noStore = AsciiString.contentEqualsIgnoreCase("no-store", name);
                    if (equals >= 0 && (noCache || noStore)) return BYPASS_BOTH;
                    if (noCache) read = false;
                    if (noStore) write = false;
                    start = index + 1;
                } else if (quoted && current == '\\') {
                    index++;
                } else if (current == '"') {
                    if (!quoted) {
                        // A quote may only open an argument: "name=" must directly precede it.
                        String prefix = ows(field.substring(start, index));
                        if (prefix.length() < 2 || prefix.indexOf('=') != prefix.length() - 1) return BYPASS_BOTH;
                    } else {
                        // A closing quote must end its argument: only OWS may precede the separator.
                        for (int rest = index + 1; rest < field.length(); rest++) {
                            char next = field.charAt(rest);
                            if (next == ' ' || next == '\t') continue;
                            if (next != ',') return BYPASS_BOTH;
                            break;
                        }
                    }
                    quoted = !quoted;
                }
            }
            // Quoting never spans fields: an unterminated quote (also a dangling escape) could otherwise hide
            // no-cache/no-store from the directive split, so the whole field fails closed.
            if (quoted) return BYPASS_BOTH;
        }
        return new LlmCacheControl(read, write);
    }

    private static String ows(String value) {
        int begin = 0;
        int end = value.length();
        while (begin < end && (value.charAt(begin) == ' ' || value.charAt(begin) == '\t')) begin++;
        while (end > begin && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) end--;
        return value.substring(begin, end);
    }
}
