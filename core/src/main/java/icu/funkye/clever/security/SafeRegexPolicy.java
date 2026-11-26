package icu.funkye.clever.security;

import java.util.ArrayList;
import java.util.List;

/** Conservative policy for regexes evaluated against attacker-controlled plugin input. */
public final class SafeRegexPolicy {
    private static final int MAX_OPTIONAL_QUANTIFIERS = 9;
    private static final int MAX_VARIABLE_QUANTIFIERS = 1;
    private static final int MAX_EXACT_REPETITION = 16_384;

    private SafeRegexPolicy() {}

    public static boolean isSafe(String expression) {
        if (expression == null || expression.isEmpty()) return false;
        List<Group> groups = new ArrayList<>();
        boolean escaped = false;
        boolean characterClass = false;
        boolean quoted = false;
        boolean previousWasQuantifier = false;
        int optionalQuantifiers = 0;
        int variableQuantifiers = 0;
        boolean anchored = expression.startsWith("^");

        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (quoted) {
                if (ch == '\\' && i + 1 < expression.length() && expression.charAt(i + 1) == 'E') {
                    quoted = false;
                    i++;
                }
                previousWasQuantifier = false;
                continue;
            }
            if (escaped) {
                if ((ch >= '1' && ch <= '9') || ch == 'k') return false;
                if ((ch == 'p' || ch == 'P' || ch == 'x' || ch == 'N')
                        && i + 1 < expression.length()
                        && expression.charAt(i + 1) == '{') {
                    int closing = expression.indexOf('}', i + 2);
                    if (closing < 0) return false;
                    i = closing;
                }
                escaped = false;
                previousWasQuantifier = false;
                continue;
            }
            if (ch == '\\') {
                if (i + 1 < expression.length() && expression.charAt(i + 1) == 'Q') {
                    quoted = true;
                    i++;
                } else {
                    escaped = true;
                }
                previousWasQuantifier = false;
                continue;
            }
            if (characterClass) {
                if (ch == ']') characterClass = false;
                previousWasQuantifier = false;
                continue;
            }
            if (ch == '[') {
                characterClass = true;
                previousWasQuantifier = false;
                continue;
            }
            if (ch == '(') {
                if (i + 1 < expression.length() && expression.charAt(i + 1) == '?') {
                    if (i + 2 >= expression.length() || expression.charAt(i + 2) != ':') return false;
                    i += 2;
                }
                groups.add(new Group(false));
                previousWasQuantifier = false;
                continue;
            }
            // Alternation can create exponential branch combinations even without nested quantifiers.
            if (ch == '|') return false;
            if (ch == ')' && !groups.isEmpty()) {
                Group closed = groups.remove(groups.size() - 1);
                int next = i + 1;
                boolean quantified = next < expression.length() && isRegexQuantifierStart(expression.charAt(next));
                if (quantified && closed.hasQuantifier()) return false;
                if (!groups.isEmpty() && closed.hasQuantifier()) markQuantifier(groups);
                previousWasQuantifier = false;
                continue;
            }
            // Reluctant/possessive modifiers do not add another independent backtracking point.
            if ((ch == '?' || ch == '+') && previousWasQuantifier) {
                previousWasQuantifier = false;
                continue;
            }
            if (ch == '?') {
                optionalQuantifiers++;
                if (optionalQuantifiers > MAX_OPTIONAL_QUANTIFIERS) return false;
                markQuantifier(groups);
                previousWasQuantifier = true;
                continue;
            }
            if (ch == '*' || ch == '+') {
                variableQuantifiers++;
                if (variableQuantifiers > MAX_VARIABLE_QUANTIFIERS || !anchored) return false;
                markQuantifier(groups);
                previousWasQuantifier = true;
                continue;
            }
            if (ch == '{') {
                BraceQuantifier brace = parseBraceQuantifier(expression, i);
                if (brace == null) return false;
                if (brace.variable()) {
                    variableQuantifiers++;
                    if (variableQuantifiers > MAX_VARIABLE_QUANTIFIERS || !anchored) return false;
                } else if (brace.max() > MAX_EXACT_REPETITION) {
                    return false;
                }
                markQuantifier(groups);
                previousWasQuantifier = true;
                i = brace.endIndex();
                continue;
            }
            previousWasQuantifier = false;
        }
        return !escaped && !characterClass && !quoted && groups.isEmpty();
    }

    private static void markQuantifier(List<Group> groups) {
        if (!groups.isEmpty()) groups.set(groups.size() - 1, new Group(true));
    }

    private static boolean isRegexQuantifierStart(char ch) {
        return ch == '*' || ch == '+' || ch == '?' || ch == '{';
    }

    private static BraceQuantifier parseBraceQuantifier(String expression, int start) {
        int closing = expression.indexOf('}', start + 1);
        if (closing < 0) return null;
        String body = expression.substring(start + 1, closing);
        int comma = body.indexOf(',');
        try {
            if (comma < 0) {
                if (!digits(body)) return null;
                long value = Long.parseLong(body);
                return new BraceQuantifier(false, value, closing);
            }
            if (body.indexOf(',', comma + 1) >= 0) return null;
            String minText = body.substring(0, comma);
            String maxText = body.substring(comma + 1);
            if (!digits(minText) || (!maxText.isEmpty() && !digits(maxText))) return null;
            long min = Long.parseLong(minText);
            long max = maxText.isEmpty() ? Long.MAX_VALUE : Long.parseLong(maxText);
            if (max < min) return null;
            return new BraceQuantifier(min != max, max, closing);
        } catch (NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SafeRegexPolicy.java:153", invalid);
            return null;
        }
    }

    private static boolean digits(String value) {
        if (value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    private record Group(boolean hasQuantifier) {}

    private record BraceQuantifier(boolean variable, long max, int endIndex) {}
}
