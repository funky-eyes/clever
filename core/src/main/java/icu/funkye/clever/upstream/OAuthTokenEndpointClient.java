package icu.funkye.clever.upstream;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Storage-neutral OAuth token-endpoint transport shared by Gateway OAuth and locally-authored REST Tools.
 *
 * <p>This class deliberately knows nothing about Gateways, users, JDBC or DCR. Callers provide grant-specific form
 * fields; this transport owns the common security boundary: token URL validation, client authentication, redirects,
 * replay-safe bounded retries and bounded response parsing. Only client_credentials is automatically replayed;
 * authorization codes, refresh tokens and token-exchange credentials are never re-sent after an ambiguous attempt.</p>
 */
public final class OAuthTokenEndpointClient {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private final HttpClient client;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final int maxRetries;
    private final UpstreamTargetPolicy targetPolicy;

    public OAuthTokenEndpointClient(CleverConfig config) {
        this(
                HttpClient.newBuilder()
                        .connectTimeout(config.upstreamConnectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .version(HttpClient.Version.HTTP_2)
                        .build(),
                config.oauthRequestTimeout(),
                config.oauthMaxResponseBytes(),
                config.oauthMaxRetries(),
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks()));
    }

    public OAuthTokenEndpointClient(
            HttpClient client,
            Duration requestTimeout,
            int maxResponseBytes,
            int maxRetries,
            UpstreamTargetPolicy targetPolicy) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.requestTimeout = java.util.Objects.requireNonNull(requestTimeout, "requestTimeout");
        if (requestTimeout.isZero() || requestTimeout.isNegative())
            throw new IllegalArgumentException("requestTimeout must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("maxResponseBytes must be positive");
        if (maxRetries < 0 || maxRetries > 20)
            throw new IllegalArgumentException("maxRetries must be between 0 and 20");
        this.maxResponseBytes = maxResponseBytes;
        this.maxRetries = maxRetries;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
    }

    public Response request(JsonNode config, List<FormField> baseFields) throws Exception {
        return request(config, baseFields, null);
    }

    public Response request(
            JsonNode config, List<FormField> baseFields, McpUpstreamClient.PreDispatchAuthorizationCheck beforeDispatch)
            throws Exception {
        if (config == null || !config.isObject())
            throw new McpServiceException(-32001, "OAuth configuration must be an object");
        URI tokenUri = targetPolicy.validate(requiredText(config, "token_url", "OAuth token_url is required"));
        String clientId = requiredText(config, "client_id", "OAuth client_id is required");
        String authMethod = text(config, "token_endpoint_auth_method", "client_secret_basic")
                .toLowerCase(Locale.ROOT);
        List<FormField> fields = new ArrayList<>(baseFields == null ? List.of() : baseFields);

        HttpRequest.Builder template = HttpRequest.newBuilder(tokenUri)
                .timeout(requestTimeout)
                .version(HttpClient.Version.HTTP_2)
                .header("accept", "application/json, application/x-www-form-urlencoded")
                .header("accept-encoding", "gzip, deflate")
                .header("content-type", "application/x-www-form-urlencoded");
        switch (authMethod) {
            case "client_secret_basic" ->
                template.header(
                        "authorization",
                        basic(clientId, requiredText(config, "client_secret", "OAuth client_secret is required")));
            case "client_secret_post" -> {
                fields.add(new FormField("client_id", clientId));
                fields.add(new FormField(
                        "client_secret", requiredText(config, "client_secret", "OAuth client_secret is required")));
            }
            case "none" -> fields.add(new FormField("client_id", clientId));
            default -> throw new McpServiceException(-32001, "Unsupported OAuth token_endpoint_auth_method");
        }

        // Authorization codes and rotating refresh tokens are one-time credentials. A request may have been
        // consumed by the AS even when Clever observes an IOException/429/5xx; replaying it can turn an ambiguous
        // success into invalid_grant or trigger refresh-token reuse detection. Keep automatic retries exclusively
        // for client_credentials, whose client authentication is not consumed by the request. Token exchange is
        // conservatively single-attempt because deployments may impose one-time subject-token semantics.
        int allowedRetries = replaySafe(baseFields) ? maxRetries : 0;
        Response last = null;
        for (int attempt = 0; attempt <= allowedRetries; attempt++) {
            HttpRequest request = template.POST(
                            HttpRequest.BodyPublishers.ofString(encodeForm(fields), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> response;
            String responseBody;
            // Outside the transport retry catch: a rejected fence is never an upstream failure.
            if (beforeDispatch != null) beforeDispatch.check();
            try {
                // BodyHandlers.ofInputStream() returns as soon as headers arrive, so HttpRequest.timeout does not
                // provide a portable full-body deadline. Keep a second explicit deadline around the bounded async
                // body subscriber and cancel the exchange when the body stalls.
                response = BoundedHttpClient.send(client, request, requestTimeout, maxResponseBytes);
                try (InputStream raw = new ByteArrayInputStream(response.body());
                        InputStream stream = decode(
                                raw,
                                response.headers()
                                        .firstValue("content-encoding")
                                        .orElse(null))) {
                    responseBody = readBounded(stream, maxResponseBytes);
                }
            } catch (IOException transientFailure) {
                if (hasUnknownHostCause(transientFailure)) {
                    throw UpstreamResolutionException.forUri(tokenUri, transientFailure);
                }
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/OAuthTokenEndpointClient.java:140",
                        transientFailure);
                if (BoundedHttpClient.isResponseLimitFailure(transientFailure)) {
                    throw new McpServiceException(
                            -32001, "OAuth token endpoint response exceeded CLEVER_OAUTH_MAX_RESPONSE_BYTES");
                }
                if (attempt == allowedRetries) throw transientFailure;
                sleepBeforeRetry(attempt);
                continue;
            }
            boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
            JsonNode parsed = success
                    ? parseTokenResponse(response, responseBody)
                    : parseNonSuccessTokenResponse(response, responseBody);
            last = new Response(response.statusCode(), parsed);
            if (!retryable(response.statusCode()) || attempt == allowedRetries) break;
            sleepBeforeRetry(attempt);
        }
        if (last == null) throw new McpServiceException(-32001, "OAuth token request failed");
        return last;
    }

    public static String basic(String clientId, String clientSecret) {
        String credentials = percentEncode(clientId) + ":" + percentEncode(clientSecret);
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasUnknownHostCause(Throwable failure) {
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof UnknownHostException) return true;
        }
        return false;
    }

    public static String encodeForm(List<FormField> fields) {
        return fields.stream()
                .map(f -> percentEncode(f.name()) + "=" + percentEncode(f.value()))
                .collect(java.util.stream.Collectors.joining("&"));
    }

    private static JsonNode parseTokenResponse(HttpResponse<?> response, String body) throws McpServiceException {
        try {
            String contentType =
                    response.headers().firstValue("content-type").orElse("").toLowerCase(Locale.ROOT);
            if (contentType.contains("application/x-www-form-urlencoded")) {
                ObjectNode parsed = JSON.createObjectNode();
                if (body != null && !body.isBlank()) {
                    for (String pair : body.split("&")) {
                        if (pair.isBlank()) continue;
                        String[] pieces = pair.split("=", 2);
                        String key = URLDecoder.decode(pieces[0], StandardCharsets.UTF_8);
                        String value = pieces.length == 1 ? "" : URLDecoder.decode(pieces[1], StandardCharsets.UTF_8);
                        parsed.put(key, value);
                    }
                }
                return parsed;
            }
            if (body == null || body.isBlank()) return JSON.createObjectNode();
            JsonNode parsed = JSON.readTree(body);
            return parsed == null ? JSON.createObjectNode() : parsed;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/OAuthTokenEndpointClient.java:195", e);
            throw new McpServiceException(-32001, "OAuth token endpoint returned an invalid token response");
        }
    }

    private static JsonNode parseNonSuccessTokenResponse(HttpResponse<?> response, String body) {
        try {
            return parseTokenResponse(response, body);
        } catch (McpServiceException malformed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/OAuthTokenEndpointClient.java:205", malformed);
            // The HTTP status is authoritative for OAuth failures. Reverse proxies frequently emit HTML/plain text
            // on 4xx/5xx; an unparsable error body must not hide a retryable 429/5xx or the final HTTP status.
            return JSON.createObjectNode();
        }
    }

    private static InputStream decode(InputStream raw, String contentEncoding) throws Exception {
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if (encoding.isEmpty() || "identity".equals(encoding)) return raw;
        if (encoding.indexOf(',') >= 0)
            throw new McpServiceException(-32001, "OAuth token endpoint returned unsupported stacked Content-Encoding");
        return switch (encoding) {
            case "gzip", "x-gzip" -> new GZIPInputStream(raw);
            case "deflate" -> new InflaterInputStream(raw);
            default ->
                throw new McpServiceException(
                        -32001, "OAuth token endpoint returned unsupported Content-Encoding: " + encoding);
        };
    }

    private static String readBounded(InputStream stream, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16 * 1024));
        byte[] buffer = new byte[8192];
        int total = 0;
        for (int read; (read = stream.read(buffer)) >= 0; ) {
            total += read;
            if (total > maxBytes)
                throw new McpServiceException(
                        -32001, "OAuth token endpoint response exceeded CLEVER_OAUTH_MAX_RESPONSE_BYTES");
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static boolean replaySafe(List<FormField> fields) {
        if (fields == null) return false;
        String grantType = null;
        for (FormField field : fields) {
            if (!"grant_type".equals(field.name())) continue;
            if (grantType != null && !grantType.equals(field.value())) return false;
            grantType = field.value();
        }
        return "client_credentials".equals(grantType);
    }

    private static boolean retryable(int status) {
        return status == 429 || (status >= 500 && status <= 599);
    }

    private static void sleepBeforeRetry(int attempt) throws InterruptedException {
        Thread.sleep(Math.min(1_000L, 100L * (attempt + 1L)));
    }

    private static String requiredText(JsonNode node, String field, String message) throws McpServiceException {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank())
            throw new McpServiceException(-32001, message);
        return value.asText().trim();
    }

    private static String text(JsonNode node, String field, String fallback) throws McpServiceException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isTextual()) throw new McpServiceException(-32001, "OAuth " + field + " must be a string");
        String result = value.asText().trim();
        return result.isEmpty() ? fallback : result;
    }

    private static String percentEncode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~') encoded.append((char) c);
            else {
                encoded.append('%');
                encoded.append(Character.toUpperCase(Character.forDigit((c >>> 4) & 0xf, 16)));
                encoded.append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return encoded.toString();
    }

    public record FormField(String name, String value) {
        public FormField {
            if (name == null || name.isBlank() || value == null)
                throw new IllegalArgumentException("OAuth form field is invalid");
        }
    }

    public record Response(int status, JsonNode body) {
        public boolean success() {
            return status >= 200 && status < 300;
        }
    }
}
