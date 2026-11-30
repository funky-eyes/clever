package icu.funkye.clever.localcatalog;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.OAuthTokenEndpointClient;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** Bounded in-memory client-credentials cache for locally-authored REST Tools. */
public final class LocalToolOAuthTokenProvider {
    private static final int MAX_TOKEN_CHARS = 64 * 1024;
    private static final int MAX_CACHE_ENTRIES = 10_000;

    private final OAuthTokenEndpointClient endpoint;
    private final Duration refreshSkew;
    private final PlatformRuntimeMetrics metrics;
    private final ConcurrentHashMap<String, AtomicReference<CacheState>> cache = new ConcurrentHashMap<>();

    public LocalToolOAuthTokenProvider(CleverConfig config) {
        this(config, PlatformRuntimeMetrics.disabled());
    }

    public LocalToolOAuthTokenProvider(CleverConfig config, PlatformRuntimeMetrics metrics) {
        this(config, metrics, null);
    }

    LocalToolOAuthTokenProvider(CleverConfig config, PlatformRuntimeMetrics metrics, ApacheHttpRuntime runtime) {
        this(new OAuthTokenEndpointClient(config, runtime), config.oauthRefreshSkew(), metrics);
    }

    public LocalToolOAuthTokenProvider(OAuthTokenEndpointClient endpoint, Duration refreshSkew) {
        this(endpoint, refreshSkew, PlatformRuntimeMetrics.disabled());
    }

    public LocalToolOAuthTokenProvider(
            OAuthTokenEndpointClient endpoint, Duration refreshSkew, PlatformRuntimeMetrics metrics) {
        this.endpoint = java.util.Objects.requireNonNull(endpoint, "endpoint");
        this.refreshSkew = java.util.Objects.requireNonNull(refreshSkew, "refreshSkew");
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        if (refreshSkew.isNegative()) throw new IllegalArgumentException("refreshSkew must not be negative");
    }

    public String accessToken(JsonNode config) throws Exception {
        return accessToken(config, null);
    }

    public String accessToken(JsonNode config, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        validateConfig(config);
        String key = fingerprint(config);
        long now = Instant.now().getEpochSecond();
        AtomicReference<CacheState> slot = cacheSlot(key, now);
        CacheState initial = slot == null ? null : slot.get();
        CachedToken cached = initial == null ? null : initial.token();
        if (fresh(cached, now)) {
            metrics.restToolOauthCacheHit();
            return cached.accessToken();
        }
        metrics.restToolOauthCacheMiss();

        ArrayList<OAuthTokenEndpointClient.FormField> fields = new ArrayList<>();
        fields.add(new OAuthTokenEndpointClient.FormField("grant_type", "client_credentials"));
        String scopes = scopes(config.get("scopes"));
        if (!scopes.isBlank()) fields.add(new OAuthTokenEndpointClient.FormField("scope", scopes));
        String audience = optionalText(config, "audience");
        if (audience != null) fields.add(new OAuthTokenEndpointClient.FormField("audience", audience));
        for (String resource : values(config.get("resource"), "resource")) {
            fields.add(new OAuthTokenEndpointClient.FormField("resource", resource));
        }

        long started = metrics.startTimer();
        Exception[] rejected = new Exception[1];
        try {
            OAuthTokenEndpointClient.Response response = endpoint.request(
                    config,
                    fields,
                    beforeDispatch == null
                            ? null
                            : () -> {
                                try {
                                    beforeDispatch.check();
                                } catch (Exception e) {
                                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                            "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolOAuthTokenProvider.java:89",
                                            e);
                                    rejected[0] = e;
                                    throw e;
                                }
                            });
            if (!response.success()) {
                String error =
                        response.body() != null && response.body().path("error").isTextual()
                                ? response.body().path("error").asText()
                                : null;
                throw new McpServiceException(
                        -32001,
                        "OAuth client_credentials failed with HTTP " + response.status()
                                + (error == null || error.isBlank() ? "" : " (" + sanitize(error) + ")"));
            }
            JsonNode body = response.body();
            String accessToken = requiredText(body, "access_token", "OAuth token endpoint omitted access_token");
            if (accessToken.length() > MAX_TOKEN_CHARS)
                throw new McpServiceException(-32001, "OAuth access_token exceeds maximum supported length");
            String tokenType = optionalText(body, "token_type");
            if (tokenType != null && !"bearer".equalsIgnoreCase(tokenType)) {
                throw new McpServiceException(-32001, "OAuth token endpoint returned unsupported token_type");
            }
            Long expiresAt = expiresAt(body.get("expires_in"), now);
            if (expiresAt != null && expiresAt > now + refreshSkew.toSeconds()) {
                // An invalidation or another acquisition replaces the state object. A late
                // response must never repopulate a token after invalidation.
                if (slot != null) slot.compareAndSet(initial, new CacheState(new CachedToken(accessToken, expiresAt)));
            } else if (slot != null && cached != null) {
                slot.compareAndSet(initial, new CacheState(null));
            }
            metrics.observeRestToolOauthTokenAcquisition("success", started);
            return accessToken;
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolOAuthTokenProvider.java:125", failure);
            if (failure != rejected[0]) metrics.observeRestToolOauthTokenAcquisition("error", started);
            throw failure;
        }
    }

    public void invalidate(JsonNode config) {
        if (config == null) return;
        AtomicReference<CacheState> slot = cache.get(fingerprint(config));
        if (slot != null && slot.getAndSet(new CacheState(null)).token() != null) metrics.restToolOauthInvalidated();
    }

    private AtomicReference<CacheState> cacheSlot(String key, long now) {
        AtomicReference<CacheState> existing = cache.get(key);
        if (existing != null) return existing;
        if (cache.size() >= MAX_CACHE_ENTRIES) {
            cache.entrySet().removeIf(entry -> {
                CachedToken token = entry.getValue().get().token();
                return token == null || token.expiresAt() <= now;
            });
        }
        if (cache.size() >= MAX_CACHE_ENTRIES) return null;
        var candidate = new AtomicReference<>(new CacheState(null));
        existing = cache.putIfAbsent(key, candidate);
        return existing == null ? candidate : existing;
    }

    private boolean fresh(CachedToken token, long now) {
        return token != null && token.expiresAt() > now + refreshSkew.toSeconds();
    }

    private static void validateConfig(JsonNode config) throws McpServiceException {
        if (config == null || !config.isObject())
            throw new McpServiceException(-32603, "OAuth client_credentials is not configured");
        if (config.path("_clever_token_url_requires_trust").asBoolean(false)
                && !config.path("trust_token_url").asBoolean(false)) {
            throw new McpServiceException(
                    -32603, "OAuth client_credentials token_url requires explicit operator trust");
        }
        requiredText(config, "token_url", "OAuth token_url is required");
        requiredText(config, "client_id", "OAuth client_id is required");
        String method = optionalText(config, "token_endpoint_auth_method");
        if (method == null) method = "client_secret_basic";
        method = method.toLowerCase(Locale.ROOT);
        if (!List.of("client_secret_basic", "client_secret_post", "none").contains(method)) {
            throw new McpServiceException(-32603, "Unsupported OAuth token_endpoint_auth_method");
        }
        if (!"none".equals(method)) requiredText(config, "client_secret", "OAuth client_secret is required");
        scopes(config.get("scopes"));
        values(config.get("resource"), "resource");
    }

    private static Long expiresAt(JsonNode value, long now) throws McpServiceException {
        if (value == null || value.isNull()) return null;
        long seconds;
        if (value.isIntegralNumber()) seconds = value.longValue();
        else if (value.isTextual() && value.asText().matches("[0-9]+")) {
            try {
                seconds = Long.parseLong(value.asText());
            } catch (NumberFormatException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolOAuthTokenProvider.java:186", e);
                throw new McpServiceException(-32001, "OAuth expires_in is invalid");
            }
        } else throw new McpServiceException(-32001, "OAuth expires_in must be a non-negative integer");
        if (seconds < 0 || seconds > 10L * 365 * 24 * 60 * 60)
            throw new McpServiceException(-32001, "OAuth expires_in is outside the supported range");
        try {
            return Math.addExact(now, seconds);
        } catch (ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolOAuthTokenProvider.java:196", e);
            throw new McpServiceException(-32001, "OAuth expires_in overflow");
        }
    }

    private static String scopes(JsonNode value) throws McpServiceException {
        return String.join(" ", values(value, "scopes"));
    }

    private static List<String> values(JsonNode value, String field) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (value.isTextual()) {
            String raw = value.asText().trim();
            if (raw.isEmpty()) return List.of();
            return "scopes".equals(field) ? List.of(raw.split("\\s+")) : List.of(raw);
        }
        if (!value.isArray()) throw new McpServiceException(-32603, "OAuth " + field + " must be a string or array");
        ArrayList<String> result = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank())
                throw new McpServiceException(-32603, "OAuth " + field + " must contain strings");
            result.add(item.asText().trim());
        }
        return List.copyOf(result);
    }

    private static String requiredText(JsonNode node, String field, String message) throws McpServiceException {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new McpServiceException(-32603, message);
        return value.asText().trim();
    }

    private static String optionalText(JsonNode node, String field) throws McpServiceException {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new McpServiceException(-32603, "OAuth " + field + " must be a string");
        String result = value.asText().trim();
        return result.isEmpty() ? null : result;
    }

    private static String fingerprint(JsonNode config) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(config.toString().getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalToolOAuthTokenProvider.java:244", e);
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sanitize(String value) {
        String compact = value.replaceAll("[^A-Za-z0-9._:-]", "_");
        return compact.length() > 80 ? compact.substring(0, 80) : compact;
    }

    private record CacheState(CachedToken token) {}

    private record CachedToken(String accessToken, long expiresAt) {}
}
