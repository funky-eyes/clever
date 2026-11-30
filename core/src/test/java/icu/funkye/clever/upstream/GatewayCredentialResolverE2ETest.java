package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayCredentialResolverE2ETest {
    @Test
    void openGatewaySkipsPerUserLookupButVaultGatewayStillUsesIt() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            HttpClient http = HttpClient.newHttpClient();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            PerUserCredentialProvider perUser = (gateway, principal) -> {
                calls.incrementAndGet();
                return Map.of("Authorization", "Bearer vault-user");
            };
            var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    perUser);
            var principal = new Principal("user", CredentialType.API_TOKEN, Set.of(), Set.of(), false);
            var inbound = new icu.funkye.clever.routing.GatewayRequest(
                            "POST", "/mcp", null, Map.of(), new byte[0], null)
                    .withPrincipal(principal);

            client.invoke(
                    gateway(server, "open", Map.of()),
                    "tools/list",
                    null,
                    new tools.jackson.databind.ObjectMapper().createObjectNode(),
                    inbound);
            assertThat(calls).hasValue(0);
            assertThat(authorization.get()).isNull();
            client.invoke(
                    gateway(server, GatewayCredentialResolver.VAULT_BEARER, Map.of()),
                    "tools/list",
                    null,
                    new tools.jackson.databind.ObjectMapper().createObjectNode(),
                    inbound);
            assertThat(calls).hasValue(1);
            assertThat(authorization.get()).isEqualTo("Bearer vault-user");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void typedBearerCredentialReachesUpstreamWhileGenericAuthorizationRemainsBlocked() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed = gateway(
                    server,
                    GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("Authorization", "Bearer encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(authorization.get()).isEqualTo("Bearer encrypted-secret");

            authorization.set(null);
            GatewayRecord generic = gateway(server, "open", Map.of("Authorization", "Bearer must-not-leak"));
            client.invoke(generic, "tools/list");
            assertThat(authorization.get()).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void typedApiKeyReachesUpstreamAndMismatchedCredentialFailsBeforeNetwork() throws Exception {
        AtomicReference<String> apiKey = new AtomicReference<>();
        HttpServer server = server(new AtomicReference<>(), apiKey);
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed =
                    gateway(server, GatewayCredentialResolver.STATIC_API_KEY, Map.of("X-API-Key", "encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(apiKey.get()).isEqualTo("encrypted-secret");

            GatewayRecord invalid =
                    gateway(server, GatewayCredentialResolver.STATIC_BEARER, Map.of("X-API-Key", "wrong-channel"));
            assertThatThrownBy(() -> client.validateConfiguration(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Authorization");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void perUserCredentialOverridesStaticAndLookupFailureFallsBackWithoutCallerAuthLeak() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            PerUserCredentialProvider perUser = (gateway, principal) -> Map.of("Authorization", "Bearer per-user");
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    perUser);
            GatewayRecord gateway =
                    gateway(server, GatewayCredentialResolver.STATIC_BEARER, Map.of("Authorization", "Bearer static"));
            Principal principal = new Principal(
                    "alice@example.com", CredentialType.API_TOKEN, Set.of("tools.invoke"), Set.of("team-a"), false);
            icu.funkye.clever.routing.GatewayRequest inbound = new icu.funkye.clever.routing.GatewayRequest(
                            "POST",
                            "/mcp",
                            null,
                            Map.of("Authorization", List.of("Bearer caller-secret")),
                            new byte[0],
                            new InetSocketAddress("127.0.0.1", 1000))
                    .withPrincipal(principal);
            client.invoke(
                    gateway, "tools/list", null, new tools.jackson.databind.ObjectMapper().createObjectNode(), inbound);
            assertThat(authorization.get()).isEqualTo("Bearer per-user");

            PerUserCredentialProvider broken = (g, p) -> {
                throw new IllegalStateException("vault unavailable secret=must-not-surface");
            };
            McpUpstreamClient fallback = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    broken);
            fallback.invoke(
                    gateway, "tools/list", null, new tools.jackson.databind.ObjectMapper().createObjectNode(), inbound);
            assertThat(authorization.get()).isEqualTo("Bearer static");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void perUserCredentialCannotSmuggleMismatchedProtectedCredential() throws Exception {
        java.net.http.HttpRequest.Builder builder =
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://example.com"));
        GatewayRecord gateway = new GatewayRecord(
                "g",
                "g",
                "https://example.com",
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
        assertThatThrownBy(() -> GatewayCredentialResolver.apply(
                        builder, gateway, Map.of("Authorization", "Bearer user", "X-API-Key", "smuggled")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not permit header");
    }

    private static McpUpstreamClient client() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled());
    }

    private static GatewayRecord gateway(HttpServer server, String authType, Map<String, String> headers) {
        return new GatewayRecord(
                "g",
                "g",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http",
                authType,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner",
                headers,
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }

    private static HttpServer server(AtomicReference<String> auth, AtomicReference<String> apiKey) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                apiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                String request =
                        new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String id = new tools.jackson.databind.ObjectMapper()
                        .readTree(request)
                        .path("id")
                        .asText();
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                                + "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[]}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }
}
