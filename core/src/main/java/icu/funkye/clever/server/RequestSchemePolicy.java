package icu.funkye.clever.server;

import java.util.Locale;

/** Normalizes the HTTP request scheme used as trusted transport identity. */
final class RequestSchemePolicy {
    private RequestSchemePolicy() {}

    static String normalize(String scheme) {
        if (scheme == null) return null;
        String normalized = scheme.trim().toLowerCase(Locale.ROOT);
        return "http".equals(normalized) || "https".equals(normalized) ? normalized : null;
    }
}
