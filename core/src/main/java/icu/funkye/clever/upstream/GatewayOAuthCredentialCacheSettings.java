package icu.funkye.clever.upstream;

import icu.funkye.clever.config.RuntimeSettings;

import java.time.Duration;

/** Settings for the process-local user credential snapshot, independent of exchange-token caching. */
record GatewayOAuthCredentialCacheSettings(Duration maxAge, int maxEntries) {
    static GatewayOAuthCredentialCacheSettings userFromSystem() {
        return new GatewayOAuthCredentialCacheSettings(
                Duration.ofSeconds(positiveInt("CLEVER_OAUTH_USER_TOKEN_CACHE_TTL_SECONDS", 300)),
                positiveInt("CLEVER_OAUTH_USER_TOKEN_CACHE_MAX_ENTRIES", 10_000));
    }

    static GatewayOAuthCredentialCacheSettings dcrFromSystem() {
        return new GatewayOAuthCredentialCacheSettings(
                Duration.ofSeconds(positiveInt("CLEVER_OAUTH_DCR_CLIENT_CACHE_TTL_SECONDS", 300)),
                positiveInt("CLEVER_OAUTH_DCR_CLIENT_CACHE_MAX_ENTRIES", 10_000));
    }

    private static int positiveInt(String name, int fallback) {
        return positiveInt(name, RuntimeSettings.getenv(name), fallback);
    }

    static int positiveInt(String name, String raw, int fallback) {
        int value = raw == null || raw.isBlank() ? fallback : Integer.parseInt(raw.trim());
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }
}
