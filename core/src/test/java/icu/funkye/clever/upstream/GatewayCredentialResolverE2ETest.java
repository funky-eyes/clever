package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GatewayCredentialResolverE2ETest {
    @Test
    void typedBearerCredentialReachesUpstreamWhileGenericAuthorizationRemainsBlocked() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = server(authorization, new AtomicReference<>());
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed = gateway(server, GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("Authorization", "Bearer encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(authorization.get()).isEqualTo("Bearer encrypted-secret");

            authorization.set(null);
            GatewayRecord generic = gateway(server, "open", Map.of("Authorization", "Bearer must-not-leak"));
            client.invoke(generic, "tools/list");
            assertThat(authorization.get()).isNull();
        } finally { server.stop(0); }
    }

    @Test
    void typedApiKeyReachesUpstreamAndMismatchedCredentialFailsBeforeNetwork() throws Exception {
        AtomicReference<String> apiKey = new AtomicReference<>();
        HttpServer server = server(new AtomicReference<>(), apiKey);
        try {
            McpUpstreamClient client = client();
            GatewayRecord typed = gateway(server, GatewayCredentialResolver.STATIC_API_KEY,
                    Map.of("X-API-Key", "encrypted-secret"));
            client.invoke(typed, "tools/list");
            assertThat(apiKey.get()).isEqualTo("encrypted-secret");

            GatewayRecord invalid = gateway(server, GatewayCredentialResolver.STATIC_BEARER,
                    Map.of("X-API-Key", "wrong-channel"));
            assertThatThrownBy(() -> client.validateConfiguration(invalid))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Authorization");
        } finally { server.stop(0); }
    }

    private static McpUpstreamClient client() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(http, Duration.ofSeconds(5), 64 * 1024, policy, oauth, PlatformRuntimeMetrics.disabled());
    }

    private static GatewayRecord gateway(HttpServer server, String authType, Map<String,String> headers) {
        return new GatewayRecord("g", "g", "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http", authType, null, true, Visibility.PUBLIC, null, "owner", headers, List.of(),
                1, 1, 0, 0, 0, 0);
    }

    private static HttpServer server(AtomicReference<String> auth, AtomicReference<String> apiKey) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                apiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                String request = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(request).path("id").asText();
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        return server;
    }
}
