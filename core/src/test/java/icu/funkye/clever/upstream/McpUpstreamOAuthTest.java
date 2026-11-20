package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamOAuthTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void oauthGatewayUsesFreshBearerAndNeverStaticAuthorization() throws Exception {
        AtomicReference<String> upstreamAuthorization = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> json(exchange, 200, "{\"access_token\":\"fresh-token\"}"));
        server.createContext("/mcp", exchange -> {
            upstreamAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            String id = request.path("id").asText();
            json(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[]}}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "client_credentials");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://localhost:" + port + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of("Authorization", "Bearer stale"),
                List.of(),
                1L,
                1L,
                1L,
                0,
                0,
                0);

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        GatewayOAuthTokenProvider oauthProvider =
                new GatewayOAuthTokenProvider(http, Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        McpUpstreamClient client =
                new McpUpstreamClient(http, Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider);

        JsonNode result = client.invoke(gateway, "tools/list");
        assertThat(result.path("resultType").asText()).isEqualTo("complete");
        assertThat(upstreamAuthorization.get()).isEqualTo("Bearer fresh-token");
    }

    @Test
    void tokenExchangeNeverForwardsInboundJwtAndRetriesExactlyOnceAfterUpstream401() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger upstreamRequests = new AtomicInteger();
        AtomicReference<String> exchangedSubject = new AtomicReference<>();
        List<String> upstreamAuthorizations = java.util.Collections.synchronizedList(new ArrayList<>());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = tokenRequests.incrementAndGet();
            exchangedSubject.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .get("subject_token"));
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"exchanged-" + request + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.createContext("/mcp", exchange -> {
            upstreamAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            int request = upstreamRequests.incrementAndGet();
            if (request == 1) {
                text(exchange, 401, "rejected");
                return;
            }
            JsonNode payload = JSON.readTree(exchange.getRequestBody());
            String id = payload.path("id").asText();
            json(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[]}}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "token-exchange");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.put("target_audience", "https://downstream.example/mcp");
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://localhost:" + port + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1L,
                1L,
                1L,
                0,
                0,
                0);

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        GatewayOAuthTokenProvider oauthProvider =
                new GatewayOAuthTokenProvider(http, Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        List<SpanData> spans = new ArrayList<>();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
        McpUpstreamClient client = new McpUpstreamClient(
                http,
                Duration.ofSeconds(2),
                1024 * 1024,
                policy,
                oauthProvider,
                PlatformRuntimeMetrics.disabled(),
                tracer);
        String jwt = jwt("user-1");
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        GatewayRequest inbound = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("Authorization", List.of("Bearer " + jwt)), new byte[0], null)
                .withPrincipal(principal);

        JsonNode result = client.invoke(gateway, "tools/list", inbound);
        assertThat(result.path("resultType").asText()).isEqualTo("complete");
        assertThat(tokenRequests.get()).isEqualTo(2);
        assertThat(upstreamRequests.get()).isEqualTo(2);
        assertThat(exchangedSubject.get()).isEqualTo(jwt);
        assertThat(upstreamAuthorizations).containsExactly("Bearer exchanged-1", "Bearer exchanged-2");
        assertThat(upstreamAuthorizations).doesNotContain("Bearer " + jwt);
        assertThat(spans).hasSize(2);
        assertThat(spans.get(0).events()).isEmpty();
        assertThat(spans.get(1).events()).hasSize(1);
        assertThat(spans.get(1).events().getFirst().name()).isEqualTo("retry");
        assertThat(spans.get(1).events().getFirst().attributes())
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of("retry.reason", "oauth_token_exchange_401", "retry.attempt", 2L));
    }

    @Test
    void interactiveContinuationSingleAttemptNeverResendsAfterOauthExchange401() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger upstreamAttempts = new AtomicInteger();
        AtomicInteger authorizationChecks = new AtomicInteger();
        AtomicReference<String> upstreamAuth = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"one-time-exchanged\"," + "\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.createContext("/mcp", exchange -> {
            upstreamAttempts.incrementAndGet();
            upstreamAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            // Even if a backend reports 401 after receiving the stateful
            // request body, Clever must never replay the consumed MRTR token.
            text(exchange, 401, "rejected");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "token-exchange");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.put("target_audience", "https://downstream.example/mcp");
        GatewayRecord gateway = new GatewayRecord(
                "mrtr-gateway",
                "mrtr",
                "http://localhost:" + port + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1L,
                1L,
                1L,
                0,
                0,
                0);

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        GatewayOAuthTokenProvider oauthProvider =
                new GatewayOAuthTokenProvider(http, Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        McpUpstreamClient client =
                new McpUpstreamClient(http, Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider);
        String jwt = jwt("user-1");
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of("tools.execute"), Set.of(), false);
        GatewayRequest inbound = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("Authorization", List.of("Bearer " + jwt)), new byte[0], null)
                .withPrincipal(principal);
        ObjectNode params =
                JSON.createObjectNode().put("name", "interactive").put("requestState", "one-use-upstream-state");
        params.putObject("arguments").put("id", 123);
        params.putObject("inputResponses").putObject("roots-1").putArray("roots");
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("roots");

        assertThatThrownBy(() -> client.invokeSingleAttempt(
                        gateway,
                        "tools/call",
                        "interactive",
                        params,
                        inbound,
                        null,
                        authorizationChecks::incrementAndGet))
                .isInstanceOf(Exception.class);
        assertThat(upstreamAttempts).hasValue(1);
        assertThat(tokenRequests).hasValue(1);
        // Validate before OAuth preparation, immediately before the token exchange, and before the
        // one permitted MCP dispatch. None of these checks retries the one-use continuation.
        assertThat(authorizationChecks).hasValue(3);
        assertThat(upstreamAuth.get()).isEqualTo("Bearer one-time-exchanged").doesNotContain(jwt);
    }

    private static String jwt(String subject) {
        String header = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8));
        String sig =
                Base64.getUrlEncoder().withoutPadding().encodeToString("signature".getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + sig;
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        for (String pair : raw.split("&")) {
            if (pair.isBlank()) continue;
            String[] parts = pair.split("=", 2);
            result.put(
                    java.net.URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    java.net.URLDecoder.decode(parts.length == 1 ? "" : parts[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    private static void text(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
