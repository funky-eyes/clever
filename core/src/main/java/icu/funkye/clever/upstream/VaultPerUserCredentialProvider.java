package icu.funkye.clever.upstream;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reads Context-Forge-compatible per-user auth headers from HashiCorp Vault KV v2. */
public final class VaultPerUserCredentialProvider implements PerUserCredentialProvider {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final VaultCredentialSettings settings;
    private final HttpClient client;

    public VaultPerUserCredentialProvider(VaultCredentialSettings settings) {
        this(
                settings,
                HttpClient.newBuilder()
                        .connectTimeout(settings.connectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    VaultPerUserCredentialProvider(VaultCredentialSettings settings, HttpClient client) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        this.client = java.util.Objects.requireNonNull(client, "client");
    }

    public static PerUserCredentialProvider fromSystem() {
        VaultCredentialSettings settings = VaultCredentialSettings.fromSystem();
        return settings.enabled() ? new VaultPerUserCredentialProvider(settings) : PerUserCredentialProvider.disabled();
    }

    @Override
    public Map<String, String> resolve(GatewayRecord gateway, Principal principal) throws Exception {
        if (!settings.enabled()
                || gateway == null
                || principal == null
                || !principal.authenticated()
                || principal.subject() == null
                || principal.subject().isBlank()) return Map.of();
        String team = teamFor(gateway, principal);
        URI uri = vaultUri(gateway.url(), team, principal.subject());
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(settings.requestTimeout())
                .header("X-Vault-Token", settings.token())
                .GET();
        if (!settings.namespace().isBlank()) request.header("X-Vault-Namespace", settings.namespace());
        // JDK HttpClient's request timeout does not portably bound manual BodyHandlers.ofInputStream() reads after
        // headers arrive. Use the shared bounded transport so slow Vault bodies cannot pin a request past the
        // operator-configured deadline.
        HttpResponse<byte[]> response;
        try {
            response = BoundedHttpClient.send(
                    client, request.build(), settings.requestTimeout(), settings.maxResponseBytes());
        } catch (IOException failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/upstream/VaultPerUserCredentialProvider.java:69", failure);
            if (BoundedHttpClient.isResponseLimitFailure(failure)) {
                throw new IllegalStateException("Vault response exceeds configured maximum");
            }
            throw failure;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        if (response.statusCode() == 404) return Map.of();
        if (response.statusCode() < 200 || response.statusCode() >= 300)
            throw new IllegalStateException("Vault credential lookup failed with HTTP " + response.statusCode());
        JsonNode headers = JSON.readTree(body).path("data").path("data").path("headers");
        if (!headers.isObject() || headers.isEmpty()) return Map.of();
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        headers.properties().iterator().forEachRemaining(e -> {
            if (e.getKey() != null
                    && !e.getKey().isBlank()
                    && e.getValue().isTextual()
                    && !e.getValue().asText().isBlank())
                out.put(e.getKey(), e.getValue().asText());
        });
        return Map.copyOf(out);
    }

    URI vaultUri(String gatewayUrl, String team, String subject) throws Exception {
        String hash = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(gatewayUrl.getBytes(StandardCharsets.UTF_8)))
                .substring(0, 16);
        String teamSegment = encode(team == null ? "shared" : team);
        String userSegment = encode(subject);
        String base = settings.address().toString();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return URI.create(base + "/v1/" + settings.mount() + "/data/" + settings.prefix() + "/" + teamSegment + "/"
                + hash + "/" + userSegment);
    }

    static String teamFor(GatewayRecord gateway, Principal principal) {
        if (gateway.teamId() != null
                && principal.teams() != null
                && principal.teams().contains(gateway.teamId())) return gateway.teamId();
        if (principal.teams() != null && principal.teams().size() == 1)
            return principal.teams().iterator().next();
        return null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
