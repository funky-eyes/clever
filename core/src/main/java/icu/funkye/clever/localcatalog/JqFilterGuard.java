package icu.funkye.clever.localcatalog;

import java.util.Set;

/** Static deny-list guard for tenant-controlled jq programs. */
public final class JqFilterGuard {
    static final int MAX_PROGRAM_CHARS = 16 * 1024;
    private static final Set<String> DENIED = Set.of(
            "env",
            "$ENV",
            "input",
            "inputs",
            "input_filename",
            "input_line_number",
            "$__loc__",
            "debug",
            "stderr",
            "include",
            "import",
            "modulemeta");

    private JqFilterGuard() {}

    public static void validate(String program) {
        if (program == null || program.isBlank()) return;
        if (program.length() > MAX_PROGRAM_CHARS) {
            throw new IllegalArgumentException("jq filter exceeds the maximum program length");
        }
        int end = scanCode(program, 0, false);
        if (end != program.length()) throw new IllegalArgumentException("jq filter is malformed");
    }

    private static int scanCode(String source, int index, boolean stopAtRightParen) {
        while (index < source.length()) {
            char ch = source.charAt(index);
            if (ch == '#') {
                while (index < source.length() && source.charAt(index) != '\n') index++;
                continue;
            }
            if (ch == '"') {
                index = scanString(source, index + 1);
                continue;
            }
            if (ch == '(') {
                index = scanCode(source, index + 1, true);
                continue;
            }
            if (ch == ')') {
                if (!stopAtRightParen) throw new IllegalArgumentException("jq filter has an unmatched ')'");
                return index + 1;
            }
            if (ch == '$') {
                int end = index + 1;
                while (end < source.length() && isIdentifierPart(source.charAt(end))) end++;
                if (end > index + 1) reject(source.substring(index, end));
                index = end;
                continue;
            }
            if (isIdentifierStart(ch)) {
                int end = index + 1;
                while (end < source.length() && isIdentifierPart(source.charAt(end))) end++;
                if (!(index > 0 && source.charAt(index - 1) == '.')) reject(source.substring(index, end));
                index = end;
                continue;
            }
            index++;
        }
        if (stopAtRightParen)
            throw new IllegalArgumentException("jq filter has an unterminated interpolation or group");
        return index;
    }

    private static int scanString(String source, int index) {
        while (index < source.length()) {
            char ch = source.charAt(index);
            if (ch == '"') return index + 1;
            if (ch == '\\') {
                if (index + 1 >= source.length())
                    throw new IllegalArgumentException("jq filter has an unterminated string escape");
                if (source.charAt(index + 1) == '(') {
                    index = scanCode(source, index + 2, true);
                } else {
                    index += 2;
                }
                continue;
            }
            index++;
        }
        throw new IllegalArgumentException("jq filter has an unterminated string");
    }

    private static void reject(String token) {
        if (DENIED.contains(token)) throw new IllegalArgumentException("jq filter uses a disabled builtin");
    }

    private static boolean isIdentifierStart(char ch) {
        return Character.isLetter(ch) || ch == '_';
    }

    private static boolean isIdentifierPart(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_';
    }
}
