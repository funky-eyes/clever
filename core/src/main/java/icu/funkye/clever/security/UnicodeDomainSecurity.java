package icu.funkye.clever.security;

import java.net.IDN;
import java.text.Normalizer;
import java.util.EnumSet;
import java.util.Set;

/**
 * Pure-JDK conservative Unicode domain security check inspired by UTS #39 highly-restrictive profiles.
 * It rejects malformed ACE labels, invisible/control characters and dangerous mixed-script labels while
 * allowing the common Han/Japanese/Korean combinations accepted by highly-restrictive identifier profiles.
 */
public final class UnicodeDomainSecurity {
    private UnicodeDomainSecurity() {}

    public static boolean isSecure(String asciiHost) {
        if (asciiHost == null || asciiHost.isBlank() || asciiHost.length() > 253) return false;
        if (!strictIdnRoundTrip(asciiHost)) return false;

        final String unicode;
        try {
            unicode = Normalizer.normalize(IDN.toUnicode(asciiHost), Normalizer.Form.NFC);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/UnicodeDomainSecurity.java:23", invalid);
            return false;
        }
        if (unicode.isBlank() || unicode.length() > 253) return false;
        String[] labels = unicode.split("\\.", -1);
        for (String label : labels) if (!secureLabel(label)) return false;
        return true;
    }

    private static boolean strictIdnRoundTrip(String asciiHost) {
        String[] labels = asciiHost.split("\\.", -1);
        for (String label : labels) {
            if (label.isBlank()) return false;
            final String decoded;
            final String roundTrip;
            try {
                decoded = IDN.toUnicode(label);
                if (label.regionMatches(true, 0, "xn--", 0, 4) && decoded.equalsIgnoreCase(label)) return false;
                roundTrip = IDN.toASCII(decoded, IDN.USE_STD3_ASCII_RULES);
            } catch (IllegalArgumentException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/UnicodeDomainSecurity.java:44", invalid);
                return false;
            }
            if (!roundTrip.equalsIgnoreCase(label)) return false;
        }
        return true;
    }

    private static boolean secureLabel(String label) {
        if (label == null || label.isBlank()) return false;
        Set<Character.UnicodeScript> scripts = EnumSet.noneOf(Character.UnicodeScript.class);
        int meaningful = 0;
        for (int offset = 0; offset < label.length(); ) {
            int cp = label.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp == '-') continue;

            int type = Character.getType(cp);
            if (Character.isISOControl(cp)
                    || Character.isWhitespace(cp)
                    || Character.isIdentifierIgnorable(cp)
                    || type == Character.FORMAT
                    || type == Character.PRIVATE_USE
                    || type == Character.SURROGATE
                    || type == Character.UNASSIGNED
                    || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR) {
                return false;
            }
            boolean identifierLike = Character.isLetterOrDigit(cp)
                    || type == Character.NON_SPACING_MARK
                    || type == Character.COMBINING_SPACING_MARK;
            if (!identifierLike) return false;
            meaningful++;

            Character.UnicodeScript script = Character.UnicodeScript.of(cp);
            if (script != Character.UnicodeScript.COMMON
                    && script != Character.UnicodeScript.INHERITED
                    && script != Character.UnicodeScript.UNKNOWN) {
                scripts.add(script);
            }
        }
        if (meaningful == 0) return false;
        if (scripts.size() <= 1) return true;
        return isHighlyRestrictiveMix(scripts);
    }

    private static boolean isHighlyRestrictiveMix(Set<Character.UnicodeScript> scripts) {
        return subsetOf(
                        scripts,
                        Character.UnicodeScript.LATIN,
                        Character.UnicodeScript.HAN,
                        Character.UnicodeScript.HIRAGANA,
                        Character.UnicodeScript.KATAKANA)
                || subsetOf(
                        scripts,
                        Character.UnicodeScript.LATIN,
                        Character.UnicodeScript.HAN,
                        Character.UnicodeScript.BOPOMOFO)
                || subsetOf(
                        scripts,
                        Character.UnicodeScript.LATIN,
                        Character.UnicodeScript.HAN,
                        Character.UnicodeScript.HANGUL);
    }

    private static boolean subsetOf(Set<Character.UnicodeScript> scripts, Character.UnicodeScript... allowed) {
        Set<Character.UnicodeScript> allowedSet = EnumSet.noneOf(Character.UnicodeScript.class);
        java.util.Collections.addAll(allowedSet, allowed);
        return allowedSet.containsAll(scripts);
    }
}
