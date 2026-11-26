package icu.funkye.clever.localcatalog;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.upstream.BoundedHttpClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * ContextForge-compatible single-operation OpenAPI schema resolver.
 *
 * <p>Remote specifications are fetched with the same outbound SSRF policy as other Clever upstream calls,
 * redirects are disabled, and the response is bounded before parsing. The service never follows external schema
 * references.</p>
 */
public final class OpenApiSchemaCompatibilityService {
    static final int DEFAULT_MAX_SPEC_BYTES = 10 * 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private final HttpClient client;
    private final UpstreamTargetPolicy targetPolicy;
    private final OpenApiToolImportService parser;
    private final Duration timeout;
    private final int maxSpecBytes;

    public OpenApiSchemaCompatibilityService(CleverConfig config) {
        this(
                HttpClient.newBuilder()
                        .connectTimeout(config.upstreamConnectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .version(HttpClient.Version.HTTP_2)
                        .build(),
                new UpstreamTargetPolicy(config.upstreamAllowedPrivateHosts(), config.upstreamAllowPrivateNetworks()),
                config.upstreamRequestTimeout().compareTo(Duration.ofSeconds(10)) > 0
                        ? Duration.ofSeconds(10)
                        : config.upstreamRequestTimeout(),
                DEFAULT_MAX_SPEC_BYTES);
    }

    OpenApiSchemaCompatibilityService(
            HttpClient client, UpstreamTargetPolicy targetPolicy, Duration timeout, int maxSpecBytes) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.parser = new OpenApiToolImportService();
        this.timeout = java.util.Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("timeout must be positive");
        if (maxSpecBytes <= 0) throw new IllegalArgumentException("maxSpecBytes must be positive");
        this.maxSpecBytes = maxSpecBytes;
    }

    public Result fetchAndExtract(String toolUrl, String rawMethod, String explicitOpenApiUrl) throws Exception {
        URI tool = validateAbsoluteHttp(toolUrl, "Tool URL");
        targetPolicy.validate(tool.toString());
        String method = rawMethod == null || rawMethod.isBlank()
                ? "GET"
                : rawMethod.trim().toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method))
            throw new IllegalArgumentException("request_type is not a supported HTTP method");

        FetchedDocument fetched = explicitOpenApiUrl == null || explicitOpenApiUrl.isBlank()
                ? fetchDocument(defaultSpecUrl(tool))
                : fetchDocument(explicitOpenApiUrl);
        SchemaPair schemas = extract(
                fetched.document(),
                tool.getRawPath() == null || tool.getRawPath().isEmpty() ? "/" : tool.getRawPath(),
                method);
        return new Result(schemas.inputSchema(), schemas.outputSchema(), fetched.specUrl());
    }

    /**
     * Fetches a complete OpenAPI document through the same bounded, no-redirect and SSRF-protected transport used by
     * the ContextForge-compatible single-operation endpoint. Bulk import uses this method so there is only one remote
     * OpenAPI trust boundary in Clever.
     */
    public FetchedDocument fetchDocument(String explicitOpenApiUrl) throws Exception {
        return fetchDocument(validateAbsoluteHttp(explicitOpenApiUrl, "OpenAPI spec URL"));
    }

    private FetchedDocument fetchDocument(URI spec) throws Exception {
        URI validated = targetPolicy.validate(spec.toString());
        return new FetchedDocument(fetchSpec(validated), validated.toASCIIString());
    }

    SchemaPair extract(JsonNode document, String path, String rawMethod) {
        if (document == null || !document.isObject())
            throw new IllegalArgumentException("OpenAPI specification must be an object");
        JsonNode paths = document.path("paths");
        if (!paths.isObject() || !paths.has(path))
            throw new OperationNotFoundException("Path '" + path + "' not found in OpenAPI spec");
        String method = rawMethod.toLowerCase(Locale.ROOT);
        JsonNode operation = paths.path(path).get(method);
        if (operation == null || !operation.isObject()) {
            throw new OperationNotFoundException("Method '" + method + "' not found for path '" + path + "'");
        }
        JsonNode components = document.path("components").path("schemas");
        JsonNode input = null;
        JsonNode requestBody = operation.path("requestBody");
        JsonNode jsonRequest = requestBody.path("content").path("application/json");
        if (jsonRequest.isObject() && jsonRequest.has("schema"))
            input = resolveTopLevelSchema(jsonRequest.get("schema"), components);

        JsonNode output = null;
        JsonNode responses = operation.path("responses");
        JsonNode success = responses.has("200") ? responses.get("200") : responses.get("201");
        if (success != null && success.isObject()) {
            JsonNode jsonResponse = success.path("content").path("application/json");
            if (jsonResponse.isObject() && jsonResponse.has("schema"))
                output = resolveTopLevelSchema(jsonResponse.get("schema"), components);
        }
        return new SchemaPair(sanitizeSchema(input), sanitizeSchema(output));
    }

    private JsonNode fetchSpec(URI spec) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(spec)
                .timeout(timeout)
                .header("Accept-Encoding", "gzip, deflate")
                .GET()
                .build();
        // BodyHandlers.ofInputStream completes at response headers, leaving a
        // stalled document body outside HttpRequest.timeout. The shared bounded
        // subscriber enforces a full-body deadline and wire-byte limit.
        HttpResponse<byte[]> response;
        try {
            response = BoundedHttpClient.send(client, request, timeout, maxSpecBytes);
        } catch (IOException failed) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiSchemaCompatibilityService.java:140",
                    failed);
            if (BoundedHttpClient.isResponseLimitFailure(failed)) {
                throw new IllegalArgumentException("OpenAPI spec response too large (>" + maxSpecBytes + " bytes)");
            }
            throw failed;
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new SpecFetchException("OpenAPI spec server returned HTTP " + response.statusCode());
        }
        long contentLength = parseContentLength(
                response.headers().firstValue("content-length").orElse(null));
        if (contentLength > maxSpecBytes) {
            throw new IllegalArgumentException(
                    "OpenAPI spec response too large (" + contentLength + " bytes, max " + maxSpecBytes + ")");
        }
        byte[] body;
        try (InputStream raw = new ByteArrayInputStream(response.body());
                InputStream stream = decodeBody(
                        raw, response.headers().firstValue("content-encoding").orElse(null))) {
            // Bound decompressed output independently from the wire-byte limit
            // to reject highly compressible oversized OpenAPI documents.
            body = readBounded(stream, maxSpecBytes);
        }
        String contentType = response.headers().firstValue("content-type").orElse("application/json");
        try {
            return parser.parse(new String(body, StandardCharsets.UTF_8), contentType);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiSchemaCompatibilityService.java:169",
                    invalid);
            throw new IllegalArgumentException("Response is not a valid OpenAPI JSON/YAML specification", invalid);
        }
    }

    private static URI validateAbsoluteHttp(String raw, String field) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(field + " is required");
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() == null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getRawUserInfo() != null
                    || uri.getRawFragment() != null) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiSchemaCompatibilityService.java:188", e);
            throw new IllegalArgumentException(field + " must be an absolute http/https URL");
        }
    }

    private static URI defaultSpecUrl(URI tool) {
        try {
            return new URI(tool.getScheme(), tool.getRawAuthority(), "/openapi.json", null, null);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiSchemaCompatibilityService.java:198", e);
            throw new IllegalArgumentException("Tool URL cannot be converted to an OpenAPI spec URL", e);
        }
    }

    private static JsonNode resolveTopLevelSchema(JsonNode schema, JsonNode components) {
        if (schema == null || schema.isNull()) return null;
        if (!schema.isObject()) return schema.deepCopy();
        JsonNode ref = schema.get("$ref");
        if (ref == null || !ref.isTextual()) return schema.deepCopy();
        String value = ref.asText();
        String prefix = "#/components/schemas/";
        if (!value.startsWith(prefix)) return null;
        String name = pointerDecode(value.substring(prefix.length()));
        JsonNode resolved = components == null ? null : components.get(name);
        return resolved == null ? null : resolved.deepCopy();
    }

    /** Removes external references recursively so returned schemas cannot instruct a downstream UI/client to fetch URLs. */
    private static JsonNode sanitizeSchema(JsonNode schema) {
        if (schema == null || schema.isNull()) return null;
        JsonNode copy = schema.deepCopy();
        sanitizeNode(copy);
        return copy;
    }

    private static void sanitizeNode(JsonNode node) {
        if (node == null) return;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            JsonNode ref = object.get("$ref");
            if (ref != null && ref.isTextual() && !ref.asText().startsWith("#/")) object.remove("$ref");
            JsonNode dynamicRef = object.get("$dynamicRef");
            if (dynamicRef != null
                    && dynamicRef.isTextual()
                    && !dynamicRef.asText().startsWith("#/")) object.remove("$dynamicRef");
            var fields = object.properties().iterator();
            while (fields.hasNext()) sanitizeNode(fields.next().getValue());
        } else if (node.isArray()) {
            for (JsonNode child : node) sanitizeNode(child);
        }
    }

    private static long parseContentLength(String raw) {
        if (raw == null || raw.isBlank()) return -1L;
        try {
            long value = Long.parseLong(raw.trim());
            return value < 0 ? -1L : value;
        } catch (NumberFormatException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiSchemaCompatibilityService.java:248",
                    ignored);
            return -1L;
        }
    }

    private static InputStream decodeBody(InputStream raw, String contentEncoding) throws Exception {
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if (encoding.isEmpty() || "identity".equals(encoding)) return raw;
        if (encoding.indexOf(',') >= 0) {
            throw new IllegalArgumentException("OpenAPI spec response uses unsupported stacked Content-Encoding");
        }
        return switch (encoding) {
            case "gzip", "x-gzip" -> new GZIPInputStream(raw);
            case "deflate" -> new InflaterInputStream(raw);
            default ->
                throw new IllegalArgumentException(
                        "OpenAPI spec response uses unsupported Content-Encoding: " + encoding);
        };
    }

    private static byte[] readBounded(InputStream input, int limit) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        while (true) {
            int read = input.read(buffer);
            if (read < 0) break;
            total += read;
            if (total > limit)
                throw new IllegalArgumentException("OpenAPI spec response too large (>" + limit + " bytes)");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String pointerDecode(String value) {
        return value.replace("~1", "/").replace("~0", "~");
    }

    public record Result(JsonNode inputSchema, JsonNode outputSchema, String specUrl) {}

    public record FetchedDocument(JsonNode document, String specUrl) {}

    record SchemaPair(JsonNode inputSchema, JsonNode outputSchema) {}

    public static final class OperationNotFoundException extends IllegalArgumentException {
        public OperationNotFoundException(String message) {
            super(message);
        }
    }

    public static final class SpecFetchException extends Exception {
        public SpecFetchException(String message) {
            super(message);
        }
    }
}
