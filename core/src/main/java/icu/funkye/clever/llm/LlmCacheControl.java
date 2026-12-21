package icu.funkye.clever.llm;

import io.netty.util.AsciiString;

import java.util.List;

/** Request-level controls for the gateway's exact and semantic response caches. */
record LlmCacheControl(boolean read, boolean write) {
    static LlmCacheControl parse(List<String> fields) {
        boolean read = true;
        boolean write = true;
        for (String field : fields) {
            int start = 0;
            boolean quoted = false;
            for (int index = 0; index <= field.length(); index++) {
                if (index == field.length() || field.charAt(index) == ',' && !quoted) {
                    String directive = field.substring(start, index).strip();
                    if (AsciiString.contentEqualsIgnoreCase("no-cache", directive)) read = false;
                    if (AsciiString.contentEqualsIgnoreCase("no-store", directive)) write = false;
                    start = index + 1;
                } else if (quoted && field.charAt(index) == '\\') {
                    index++;
                } else if (field.charAt(index) == '"') {
                    quoted = !quoted;
                }
            }
            // Quoting never spans fields: an unterminated quote (also a dangling escape) could otherwise hide
            // no-cache/no-store from the directive split, so the whole field fails closed.
            if (quoted) return new LlmCacheControl(false, false);
        }
        return new LlmCacheControl(read, write);
    }
}
