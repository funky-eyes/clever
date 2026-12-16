package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;

import java.util.HashMap;
import java.util.Locale;

/** Response diagnostics only. These fields never enter stored replies or cache keys. */
record LlmCacheHeaders(boolean debug) {
    static final String SETTING = "CLEVER_LLM_CACHE_DEBUG_HEADERS";

    static LlmCacheHeaders configured(String raw) {
        if (raw == null || raw.isBlank()) return new LlmCacheHeaders(false);
        return switch (raw.strip().toLowerCase(Locale.ROOT)) {
            case "true" -> new LlmCacheHeaders(true);
            case "false" -> new LlmCacheHeaders(false);
            default -> throw new IllegalArgumentException(SETTING + " must be true or false");
        };
    }

    GatewayResponse hit(GatewayResponse response, Double similarity) {
        var headers = new HashMap<>(response.headers());
        headers.put("x-clever-cache", similarity == null ? "hit" : "semantic-hit");
        if (debug) {
            headers.put("x-clever-cache-layer", similarity == null ? "exact" : "semantic");
            if (similarity != null)
                headers.put("x-clever-cache-similarity", String.format(Locale.ROOT, "%.4f", similarity));
        }
        return response.withHeaders(headers);
    }

    GatewayResponse fresh(GatewayResponse response, LlmCacheControl control, boolean sharedWrite) {
        // In debug mode a miss only means the gateway did not serve a cached response.
        if (control.read() && !debug && !sharedWrite) return response;
        var headers = new HashMap<>(response.headers());
        headers.put("x-clever-cache", control.read() ? "miss" : "bypass");
        return response.withHeaders(headers);
    }
}
