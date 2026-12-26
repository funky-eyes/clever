package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Azure deployment routing and public-cloud Entra client-credentials exchange. */
final class AzureOpenAi {
    static final String ADAPTER = "azure-openai";
    private static final String DEFAULT_VERSION = "2024-10-21";
    private static final URI PUBLIC_AUTHORITY = URI.create("https://login.microsoftonline.com");
    private static final Pattern VERSION = Pattern.compile("api-version=(v1|[0-9]{4}-[0-9]{2}-[0-9]{2}(?:-preview)?)");
    private static final Pattern DEPLOYMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern UUID = Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private static final Set<String> ENTRA_FIELDS = Set.of("tenant_id", "client_id", "client_secret");
    private static final String COGNITIVE_SCOPE = "https://cognitiveservices.azure.com/.default";
    private static final int MAX_TOKEN_RESPONSE_BYTES = 32 * 1024;
    private final ApacheLlmTransport http;
    private final URI authority;

    AzureOpenAi(ApacheLlmTransport http) {
        this(http, PUBLIC_AUTHORITY);
    }

    AzureOpenAi(ApacheLlmTransport http, URI authority) {
        this.http = http;
        this.authority = authority;
    }

    static boolean deployment(String value) {
        return value != null && DEPLOYMENT.matcher(value).matches();
    }

    static String version(URI base) {
        return version(base, DEFAULT_VERSION);
    }

    private static String version(URI base, String defaultVersion) {
        String path = base.getRawPath();
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawFragment() != null
                || (!path.isEmpty() && !"/".equals(path)))
            throw new IllegalArgumentException("Invalid Azure resource URL");
        String query = base.getRawQuery();
        if (query == null) return defaultVersion;
        var match = VERSION.matcher(query);
        if (!match.matches()) throw new IllegalArgumentException("Invalid Azure API version");
        return match.group(1);
    }

    static URI endpoint(URI base, String deployment, String operation) {
        return endpoint(base, deployment, operation, DEFAULT_VERSION);
    }

    static URI responsesEndpoint(URI base) {
        // Native Responses uses the v1 resource route even on providers pinned to a dated Chat API.
        version(base);
        return base.resolve("/openai/v1/responses");
    }

    static URI mediaEndpoint(URI base, String deployment, String operation) {
        String defaultVersion =
                switch (operation) {
                    case "images/generations", "images/edits", "audio/speech" -> "2025-04-01-preview";
                    default -> DEFAULT_VERSION;
                };
        return endpoint(base, deployment, operation, defaultVersion);
    }

    static URI resourceEndpoint(URI base, String operation) {
        String version = version(base);
        if ("v1".equals(version)) return base.resolve("/openai/v1/" + operation);
        int queryStart = operation.indexOf('?');
        String query = "api-version=" + version;
        if (queryStart < 0) return base.resolve("/openai/" + operation + "?" + query);
        return base.resolve("/openai/" + operation.substring(0, queryStart) + "?" + query + "&"
                + operation.substring(queryStart + 1));
    }

    private static URI endpoint(URI base, String deployment, String operation, String defaultVersion) {
        if (!deployment(deployment)) throw OpenAiApi.Failure.provider();
        String version = version(base, defaultVersion);
        if ("v1".equals(version)) return base.resolve("/openai/v1/" + operation);
        return base.resolve("/openai/deployments/" + deployment + "/" + operation + "?api-version=" + version);
    }

    static boolean supportsStreamUsage(URI base, tools.jackson.databind.JsonNode body) {
        String version = version(base);
        if (!"v1".equals(version) && version.substring(0, 10).compareTo("2024-09-01") < 0) return false;
        for (var message : body.path("messages"))
            for (var part : message.path("content"))
                if (OpenAiChatJson.textEquals(part.path("type"), "image_url")) return false;
        return true;
    }

    static void validateCredential(String value) {
        if (value.startsWith("{")) {
            entra(value);
        } else if (!validHeaderValue(value)) {
            throw new IllegalArgumentException("Invalid Azure API key");
        }
    }

    private static Entra entra(String raw) {
        var value = OpenAiChatJson.object(raw.getBytes(StandardCharsets.UTF_8));
        if (value == null || !value.propertyNames().equals(ENTRA_FIELDS))
            throw new IllegalArgumentException("Invalid Azure Entra credential");
        String tenant = value.path("tenant_id").stringValue(null);
        String client = value.path("client_id").stringValue(null);
        String secret = value.path("client_secret").stringValue(null);
        if (tenant == null
                || client == null
                || !UUID.matcher(tenant).matches()
                || !UUID.matcher(client).matches()
                || secret == null
                || secret.isBlank()
                || !secret.chars().allMatch(c -> c >= 32 && c <= 126))
            throw new IllegalArgumentException("Invalid Azure Entra credential");
        return new Entra(tenant, client, secret);
    }

    private record Entra(String tenant, String client, String secret) {
        @Override
        public String toString() {
            return "Azure Entra credential";
        }
    }

    record Authorization(Map<String, String> headers, boolean exchanged) {
        @Override
        public String toString() {
            return "Azure authorization";
        }
    }

    Authorization authorize(URI base, String raw, Duration budget, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return authorize(
                raw,
                raw.startsWith("{") && "v1".equals(version(base)) ? "https://ai.azure.com/.default" : COGNITIVE_SCOPE,
                budget,
                abort);
    }

    Authorization authorizeResource(String raw, Duration budget, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return authorize(raw, COGNITIVE_SCOPE, budget, abort);
    }

    private Authorization authorize(String raw, String scope, Duration budget, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (!raw.startsWith("{")) {
            if (!validHeaderValue(raw)) throw OpenAiApi.Failure.provider();
            return new Authorization(Map.of("api-key", raw), false);
        }
        return exchange(raw, scope, budget, abort);
    }

    Authorization authorizeCohere(String raw, Duration budget, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        if (raw.startsWith("{")) return exchange(raw, COGNITIVE_SCOPE, budget, abort);
        if (!validHeaderValue(raw)) throw OpenAiApi.Failure.provider();
        return new Authorization(Map.of("Authorization", "Bearer " + raw), false);
    }

    private Authorization exchange(String raw, String scope, Duration budget, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        Entra credential = entra(raw);
        String form = "grant_type=client_credentials&client_id=" + credential.client()
                + "&client_secret=" + URLEncoder.encode(credential.secret(), StandardCharsets.UTF_8)
                + "&scope=" + URLEncoder.encode(scope, StandardCharsets.UTF_8);
        var request = new ApacheLlmTransport.Request(
                authority.resolve("/" + credential.tenant() + "/oauth2/v2.0/token"),
                Map.of("Accept", "application/json"),
                form.getBytes(StandardCharsets.US_ASCII),
                ContentType.APPLICATION_FORM_URLENCODED);
        var response = http.send(request, budget, MAX_TOKEN_RESPONSE_BYTES, abort);
        var types = response.headers().allValues("content-type");
        if (response.statusCode() != 200 || types.size() != 1 || !JsonContentType.matches(types.getFirst()))
            throw OpenAiApi.Failure.provider();
        var token = OpenAiChatJson.object(response.body());
        if (token == null
                || token.hasNonNull("error")
                || !"Bearer".equalsIgnoreCase(token.path("token_type").stringValue(null))
                || !OpenAiChatJson.whole(token.path("expires_in"))
                || token.path("expires_in").longValue() == 0) throw OpenAiApi.Failure.provider();
        String access = token.path("access_token").stringValue(null);
        if (!validHeaderValue(access)) throw OpenAiApi.Failure.provider();
        return new Authorization(Map.of("Authorization", "Bearer " + access), true);
    }

    private static boolean validHeaderValue(String value) {
        return value != null && !value.isEmpty() && value.chars().allMatch(c -> c >= 33 && c <= 126);
    }
}
