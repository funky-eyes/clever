package icu.funkye.clever.upstream;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** RFC 9728 Protected Resource Metadata discovery for an upstream MCP resource. */
final class GatewayOAuthProtectedResourceResolver {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String WELL_KNOWN = "/.well-known/oauth-protected-resource";

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRetries;
    private final UpstreamTargetPolicy targetPolicy;
    private final boolean enabled;
    private final Duration cacheTtl;
    private final ConcurrentHashMap<String, CachedMetadata> cache = new ConcurrentHashMap<>();

    GatewayOAuthProtectedResourceResolver(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            CleverConfig config) {
        this(
                client,
                requestTimeout,
                maxResponseBytes,
                maxRetries,
                targetPolicy,
                config.oauthProtectedResourceMetadataEnabled(),
                config.oauthProtectedResourceMetadataCacheTtl());
    }

    GatewayOAuthProtectedResourceResolver(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy,
            boolean enabled,
            Duration cacheTtl) {
        this.client = client;
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.maxRetries = maxRetries;
        this.targetPolicy = targetPolicy;
        this.enabled = enabled;
        this.cacheTtl = cacheTtl;
    }

    /**
     * Resolves a missing Authorization Server issuer from RFC 9728 metadata. Explicit issuer configuration remains
     * an operator-selected trust anchor and therefore does not cause a network lookup here.
     */
    JsonNode resolveForAuthorization(GatewayRecord gateway, JsonNode rawConfig) throws Exception {
        return resolveForAuthorization(gateway, rawConfig, null);
    }

    JsonNode resolveForAuthorization(
            GatewayRecord gateway, JsonNode rawConfig, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (rawConfig == null || !rawConfig.isObject()) {
            throw new McpServiceException(-32001, "OAuth Gateway has no oauth_config");
        }
        ObjectNode effective = ((ObjectNode) rawConfig).deepCopy();
        if (!"authorization_code".equalsIgnoreCase(text(effective, "grant_type", "client_credentials"))) {
            return effective;
        }
        if (optionalText(effective, "issuer") != null) return effective;
        // Preserve manually configured legacy OAuth Gateways. PRM is the discovery path when the AS location is
        // actually missing; explicit authorization/token endpoints remain a complete operator configuration.
        if (optionalText(effective, "authorization_url") != null && optionalText(effective, "token_url") != null) {
            return effective;
        }
        if (!enabled) return effective;

        URI resource = resourceIdentifier(gateway);
        ProtectedResourceMetadata metadata = discoverWellKnown(resource, false, beforeDispatch);
        applySelection(effective, metadata);
        return effective;
    }

    /**
     * Parses RFC 9728 resource_metadata from a 401/403 challenge and forces a fresh metadata fetch. The caller can
     * then compare the selected issuer with the issuer bound to the credential that received the challenge.
     */
    Optional<ResolvedChallenge> resolveChallenge(GatewayRecord gateway, HttpHeaders headers) throws Exception {
        return resolveChallenge(gateway, headers, null);
    }

    Optional<ResolvedChallenge> resolveChallenge(
            GatewayRecord gateway, HttpHeaders headers, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (!enabled || headers == null) return Optional.empty();
        String metadataUrl = resourceMetadataParameter(headers.allValues("WWW-Authenticate"));
        if (metadataUrl == null) return Optional.empty();
        URI resource = resourceIdentifier(gateway);
        URI metadataUri = validateAbsoluteHttpUri(metadataUrl, "OAuth resource_metadata URL is invalid");
        ProtectedResourceMetadata metadata = fetch(resource, metadataUri, true, beforeDispatch);
        String issuer = selectAuthorizationServer(metadata.authorizationServers());
        return Optional.of(new ResolvedChallenge(metadata, issuer));
    }

    private ProtectedResourceMetadata discoverWellKnown(
            URI resource, boolean forceRefresh, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        String key = resource.toString();
        long now = Instant.now().getEpochSecond();
        if (!forceRefresh) {
            CachedMetadata cached = cache.get(key);
            if (cached != null && cached.expiresAt() > now) return cached.metadata();
            if (cached != null) OAuthBackgroundWork.call(() -> cache.remove(key, cached));
        }

        Exception firstFailure = null;
        Exception[] rejected = new Exception[1];
        McpUpstreamClient.PreDispatchAuthorizationCheck checked = beforeDispatch == null
                ? null
                : () -> {
                    try {
                        beforeDispatch.check();
                    } catch (Exception failure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:147",
                                failure);
                        rejected[0] = failure;
                        throw failure;
                    }
                };
        for (URI metadataUri : wellKnownUris(resource)) {
            try {
                ProtectedResourceMetadata metadata = fetch(resource, metadataUri, false, checked);
                OAuthBackgroundWork.call(
                        () -> cache.put(key, new CachedMetadata(metadata, safeAdd(now, cacheTtl.toSeconds()))));
                return metadata;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:161",
                        e);
                if (e instanceof InterruptedException interrupted) throw interrupted;
                if (e == rejected[0]) throw e;
                if (firstFailure == null) firstFailure = e;
            }
        }
        if (firstFailure instanceof McpServiceException mse) throw mse;
        throw new McpServiceException(-32001, "Unable to discover OAuth Protected Resource Metadata");
    }

    private ProtectedResourceMetadata fetch(
            URI resource,
            URI metadataUri,
            boolean challengeSelected,
            McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        URI target;
        try {
            target = targetPolicy.validate(metadataUri.toString());
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:183", e);
            throw new McpServiceException(-32001, "OAuth resource metadata target is not allowed");
        }
        HttpResponse<byte[]> response;
        Exception[] rejected = new Exception[1];
        McpUpstreamClient.PreDispatchAuthorizationCheck checked = beforeDispatch == null
                ? null
                : () -> {
                    try {
                        beforeDispatch.check();
                    } catch (Exception failure) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:195",
                                failure);
                        rejected[0] = failure;
                        throw failure;
                    }
                };
        try {
            response = getWithRetries(target, checked);
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:205", e);
            if (e == rejected[0]) throw e;
            if (BoundedHttpClient.isResponseLimitFailure(e)) {
                throw new McpServiceException(
                        -32001, "OAuth resource metadata response exceeds CLEVER_OAUTH_MAX_RESPONSE_BYTES");
            }
            throw e;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        if (response.statusCode() != 200) {
            throw new McpServiceException(
                    -32001, "OAuth Protected Resource Metadata discovery failed with HTTP " + response.statusCode());
        }
        JsonNode node = parseJsonObject(body);
        String returnedResource = requiredText(node, "resource", "OAuth Protected Resource Metadata has no resource");
        // RFC 9728 3.3 requires exact equality. For challenge-selected metadata this is the URL used to access the
        // protected resource; for well-known discovery it is the resource identifier used to construct the URL.
        if (!resource.toString().equals(returnedResource)) {
            throw new McpServiceException(
                    -32001,
                    "OAuth Protected Resource Metadata resource does not match the Gateway resource identifier");
        }
        List<String> authorizationServers = stringArray(node.get("authorization_servers"), "authorization_servers");
        if (authorizationServers.isEmpty()) {
            throw new McpServiceException(
                    -32001, "OAuth Protected Resource Metadata must advertise at least one authorization server");
        }
        ArrayList<String> canonicalIssuers = new ArrayList<>();
        for (String candidate : authorizationServers) {
            String canonical = GatewayOAuthClientResolver.canonicalIssuer(candidate);
            if (!canonicalIssuers.contains(canonical)) canonicalIssuers.add(canonical);
        }
        List<String> scopes = stringArray(node.get("scopes_supported"), "scopes_supported");
        ProtectedResourceMetadata metadata = new ProtectedResourceMetadata(
                returnedResource, List.copyOf(canonicalIssuers), scopes, metadataUri.toString(), challengeSelected);
        CachedMetadata cacheEntry =
                new CachedMetadata(metadata, safeAdd(Instant.now().getEpochSecond(), cacheTtl.toSeconds()));
        OAuthBackgroundWork.call(() -> cache.put(resource.toString(), cacheEntry));
        return metadata;
    }

    private void applySelection(ObjectNode effective, ProtectedResourceMetadata metadata) throws McpServiceException {
        String issuer = selectAuthorizationServer(metadata.authorizationServers());
        effective.put("issuer", issuer);
        effective.put("_clever_prm_resource", metadata.resource());
        effective.put("_clever_prm_metadata_url", metadata.metadataUrl());
        // RFC 8707/MCP requires the protected MCP resource as the resource parameter. Preserve an operator's explicit
        // resource/audience/omit_resource compatibility settings; otherwise use the exact validated RFC 9728 resource.
        if (effective.get("resource") == null
                && optionalText(effective, "audience") == null
                && !effective.path("omit_resource").asBoolean(false)) {
            effective.put("resource", metadata.resource());
        }
    }

    static String selectedIssuer(JsonNode config) throws McpServiceException {
        String value = optionalText(config, "issuer");
        return value == null ? null : GatewayOAuthClientResolver.canonicalIssuer(value);
    }

    static String protectedResource(JsonNode config) throws McpServiceException {
        String value = optionalText(config, "_clever_prm_resource");
        return value == null ? null : value;
    }

    private static String selectAuthorizationServer(List<String> authorizationServers) throws McpServiceException {
        if (authorizationServers.size() == 1) return authorizationServers.getFirst();
        throw new McpServiceException(
                -32001,
                "OAuth Protected Resource Metadata advertises multiple authorization servers; configure oauth_config.issuer explicitly");
    }

    static URI resourceIdentifier(GatewayRecord gateway) throws McpServiceException {
        try {
            URI uri = URI.create(gateway.url());
            if (!uri.isAbsolute()
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:290", e);
            throw new McpServiceException(-32001, "Gateway URL is not a valid OAuth resource identifier");
        }
    }

    static List<URI> wellKnownUris(URI resource) throws McpServiceException {
        try {
            String path = resource.getRawPath();
            if (path == null || path.isEmpty() || "/".equals(path)) path = "";
            // Build from raw authority/path/query text so existing percent-encoding is preserved exactly. Passing
            // getRawPath()/getRawQuery() into the multi-argument URI constructor would encode '%' a second time.
            String base = resource.getScheme() + "://" + resource.getRawAuthority();
            StringBuilder pathSpecificText =
                    new StringBuilder(base).append(WELL_KNOWN).append(path);
            if (resource.getRawQuery() != null) pathSpecificText.append('?').append(resource.getRawQuery());
            URI pathSpecific = URI.create(pathSpecificText.toString());
            URI root = URI.create(base + WELL_KNOWN);
            if (pathSpecific.equals(root)) return List.of(root);
            return List.of(pathSpecific, root);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:311", e);
            throw new McpServiceException(-32001, "Unable to construct OAuth Protected Resource Metadata URL");
        }
    }

    static String resourceMetadataParameter(List<String> challenges) throws McpServiceException {
        if (challenges == null || challenges.isEmpty()) return null;
        for (String header : challenges) {
            if (header == null || header.isBlank()) continue;
            String lower = header.toLowerCase(Locale.ROOT);
            int bearer = lower.indexOf("bearer");
            if (bearer < 0) continue;
            int key = lower.indexOf("resource_metadata", bearer + 6);
            if (key < 0) continue;
            int i = key + "resource_metadata".length();
            while (i < header.length() && Character.isWhitespace(header.charAt(i))) i++;
            if (i >= header.length() || header.charAt(i) != '=') continue;
            i++;
            while (i < header.length() && Character.isWhitespace(header.charAt(i))) i++;
            if (i >= header.length())
                throw new McpServiceException(-32001, "Invalid OAuth resource_metadata challenge");
            if (header.charAt(i) == '"') {
                StringBuilder value = new StringBuilder();
                boolean escaped = false;
                for (i++; i < header.length(); i++) {
                    char c = header.charAt(i);
                    if (escaped) {
                        value.append(c);
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        return value.toString();
                    } else {
                        value.append(c);
                    }
                }
                throw new McpServiceException(-32001, "Invalid quoted OAuth resource_metadata challenge");
            }
            int end = i;
            while (end < header.length() && header.charAt(end) != ',' && !Character.isWhitespace(header.charAt(end)))
                end++;
            return header.substring(i, end);
        }
        return null;
    }

    private HttpResponse<byte[]> getWithRetries(
            URI target, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch) throws Exception {
        HttpResponse<byte[]> last = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(requestTimeout)
                    .version(HttpClient.Version.HTTP_2)
                    .header("accept", "application/json")
                    .GET()
                    .build();
            if (beforeDispatch != null) beforeDispatch.check();
            last = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
            if (!retryable(last.statusCode()) || attempt == maxRetries) return last;
            Thread.sleep(Math.min(1_000L, 100L * (attempt + 1L)));
        }
        return last;
    }

    private static URI validateAbsoluteHttpUri(String raw, String message) throws McpServiceException {
        try {
            URI uri = URI.create(raw);
            if (!uri.isAbsolute()
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:389", e);
            throw new McpServiceException(-32001, message);
        }
    }

    private static JsonNode parseJsonObject(String body) throws McpServiceException {
        try {
            JsonNode parsed = JSON.readTree(body);
            if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException();
            return parsed;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:401", e);
            throw new McpServiceException(-32001, "OAuth Protected Resource Metadata returned invalid JSON");
        }
    }

    private static List<String> stringArray(JsonNode value, String field) throws McpServiceException {
        if (value == null || value.isNull()) return List.of();
        if (!value.isArray())
            throw new McpServiceException(-32001, "OAuth Protected Resource Metadata " + field + " must be an array");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new McpServiceException(
                        -32001, "OAuth Protected Resource Metadata " + field + " contains an invalid value");
            }
            result.add(item.asText().trim());
        }
        return List.copyOf(result);
    }

    private static String requiredText(JsonNode node, String field, String message) throws McpServiceException {
        String value = optionalText(node, field);
        if (value == null) throw new McpServiceException(-32001, message);
        return value;
    }

    private static String optionalText(JsonNode node, String field) throws McpServiceException {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new McpServiceException(-32001, "OAuth " + field + " must be a string");
        String result = value.asText().trim();
        return result.isEmpty() ? null : result;
    }

    private static String text(JsonNode node, String field, String fallback) throws McpServiceException {
        String value = optionalText(node, field);
        return value == null ? fallback : value;
    }

    private static boolean retryable(int status) {
        return status == 429 || status >= 500;
    }

    private static long safeAdd(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/GatewayOAuthProtectedResourceResolver.java:449", e);
            return Long.MAX_VALUE;
        }
    }

    record ProtectedResourceMetadata(
            String resource,
            List<String> authorizationServers,
            List<String> scopesSupported,
            String metadataUrl,
            boolean challengeSelected) {
        ProtectedResourceMetadata {
            authorizationServers = List.copyOf(authorizationServers == null ? List.of() : authorizationServers);
            scopesSupported = List.copyOf(scopesSupported == null ? List.of() : scopesSupported);
        }
    }

    record ResolvedChallenge(ProtectedResourceMetadata metadata, String issuer) {}

    private record CachedMetadata(ProtectedResourceMetadata metadata, long expiresAt) {}
}
