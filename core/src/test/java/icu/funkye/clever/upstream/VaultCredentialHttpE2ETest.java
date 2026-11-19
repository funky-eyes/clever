package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class VaultCredentialHttpE2ETest {
    @Test
    void vaultRequestUsesOperatorTokenAndReturnsOnlyCredentialPayload() throws Exception {
        AtomicReference<String> rawPath = new AtomicReference<>(),
                token = new AtomicReference<>(),
                namespace = new AtomicReference<>(),
                auth = new AtomicReference<>();
        HttpServer vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vault.createContext("/", x -> {
            try {
                rawPath.set(x.getRequestURI().getRawPath());
                token.set(x.getRequestHeaders().getFirst("X-Vault-Token"));
                namespace.set(x.getRequestHeaders().getFirst("X-Vault-Namespace"));
                byte[] b = "{\"data\":{\"data\":{\"headers\":{\"Authorization\":\"Bearer vault-user\"}}}}".getBytes();
                x.getResponseHeaders().set("content-type", "application/json");
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            } finally {
                x.close();
            }
        });
        vault.start();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", x -> {
            try {
                auth.set(x.getRequestHeaders().getFirst("Authorization"));
                String req = new String(x.getRequestBody().readAllBytes());
                String id = new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(req)
                        .path("id")
                        .asText();
                byte[] b = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                                + "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[]}}")
                        .getBytes();
                x.getResponseHeaders().set("content-type", "application/json");
                x.sendResponseHeaders(200, b.length);
                x.getResponseBody().write(b);
            } finally {
                x.close();
            }
        });
        upstream.start();
        try {
            VaultCredentialSettings s = new VaultCredentialSettings(
                    true,
                    URI.create("http://127.0.0.1:" + vault.getAddress().getPort()),
                    "operator-vault-token",
                    "tenant-a",
                    "secret",
                    "contextforge/oauth",
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(2),
                    65536);
            PerUserCredentialProvider provider = new VaultPerUserCredentialProvider(s, HttpClient.newHttpClient());
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth =
                    new GatewayOAuthTokenProvider(HttpClient.newHttpClient(), Duration.ofSeconds(2), 65536, 0, policy);
            McpUpstreamClient client = new McpUpstreamClient(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    65536,
                    policy,
                    oauth,
                    icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    provider);
            GatewayRecord g = new GatewayRecord(
                    "g",
                    "g",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
                    "streamable-http",
                    GatewayCredentialResolver.STATIC_BEARER,
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    "owner",
                    Map.of("Authorization", "Bearer static"),
                    List.of(),
                    1,
                    1,
                    0,
                    0,
                    0,
                    0);
            Principal p = new Principal(
                    "alice@example.com", CredentialType.API_TOKEN, Set.of("tools.invoke"), Set.of(), false);
            var inbound = new icu.funkye.clever.routing.GatewayRequest(
                            "POST",
                            "/mcp",
                            null,
                            Map.of("Authorization", List.of("Bearer caller")),
                            new byte[0],
                            new InetSocketAddress("127.0.0.1", 1111))
                    .withPrincipal(p);
            client.invoke(
                    g,
                    "tools/list",
                    null,
                    new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(),
                    inbound);
            assertThat(auth.get()).isEqualTo("Bearer vault-user");
            assertThat(token.get()).isEqualTo("operator-vault-token");
            assertThat(namespace.get()).isEqualTo("tenant-a");
            assertThat(rawPath.get())
                    .contains("/v1/secret/data/contextforge/oauth/shared/")
                    .endsWith("/alice%40example.com");
        } finally {
            vault.stop(0);
            upstream.stop(0);
        }
    }
}
