package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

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
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void directSnapshotEligibilityRestrictsGrantsAndSubjectSources() throws Exception {
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(), Duration.ofSeconds(3), 64 * 1024, 0, policy);
        try (var client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(), Duration.ofSeconds(3), 64 * 1024, policy, provider)) {
            var config = JSON.createObjectNode();
            java.util.function.Function<tools.jackson.databind.JsonNode, GatewayRecord> gateway =
                    oauth -> new GatewayRecord(
                            "g",
                            "g",
                            "http://localhost/mcp",
                            "streamable-http",
                            "oauth",
                            oauth,
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            Map.of(),
                            List.of(),
                            1,
                            1,
                            1,
                            0,
                            0,
                            0);
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isTrue();
            config.put("grant_type", "client_credentials");
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isTrue();
            config.put("grant_type", "token-exchange");
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isTrue();
            config.put("subject_token_source", "inbound_user_jwt");
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isTrue();
            config.put("subject_token_source", "user_oauth_token");
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isFalse();
            config.put("grant_type", "authorization_code");
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isFalse();
            config.put("grant_type", 7);
            assertThat(client.supportsDirectSnapshotAuthentication(gateway.apply(config)))
                    .isFalse();
        }
    }

    @Test
    void clientCredentials401InvalidatesForNextCallWithoutReplayingTool() throws Exception {
        var tokenRequests = new AtomicInteger();
        var upstreamRequests = new AtomicInteger();
        var headers = java.util.Collections.synchronizedList(new ArrayList<String>());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int count = tokenRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"access_token\":\"token-" + count + "\",\"expires_in\":3600}");
        });
        server.createContext("/mcp", exchange -> {
            headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            if (upstreamRequests.incrementAndGet() == 1) {
                text(exchange, 401, "rejected");
                return;
            }
            String id = JSON.readTree(exchange.getRequestBody()).path("id").asText();
            json(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + "\",\"result\":{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}");
        });
        server.start();
        String root = "http://localhost:" + server.getAddress().getPort();
        var oauth = JSON.createObjectNode()
                .put("grant_type", "client_credentials")
                .put("token_url", root + "/token")
                .put("client_id", "client")
                .put("client_secret", "secret");
        var gateway = new GatewayRecord(
                "g1",
                "gateway",
                root + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
        var http = HttpClient.newHttpClient();
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(3), 64 * 1024, 0, policy);
        try (var client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(3), 64 * 1024, policy, provider)) {
            var params = JSON.createObjectNode().put("name", "echo");
            params.putObject("arguments");
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, null))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            assertThat(upstreamRequests).hasValue(1);
            assertThat(tokenRequests).hasValue(1);
            assertThat(client.invoke(gateway, "tools/call", "echo", params, null)
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText())
                    .isEqualTo("ok");
            assertThat(client.invoke(gateway, "tools/call", "echo", params, null)
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText())
                    .isEqualTo("ok");
            assertThat(upstreamRequests).hasValue(3);
            assertThat(tokenRequests).hasValue(2);
            assertThat(headers).containsExactly("Bearer token-1", "Bearer token-2", "Bearer token-2");
        }
    }

    @Test
    void userOAuthRefreshesAfter401AndRetriesExactlyOnce() throws Exception {
        exerciseUser401(false, false);
    }

    @Test
    void userOAuthDiscardsTheRefreshedTokenAfterASecond401() throws Exception {
        exerciseUser401(true, false);
    }

    @Test
    void userOAuthDoesNotRetryWhenAuthorizationIsRevoked() throws Exception {
        exerciseUser401(false, true);
    }

    @Test
    void preparedToolCallPreservesArgumentsAcrossUserOAuthRetry() throws Exception {
        exerciseUser401(false, false, true);
    }

    @Test
    void preparedToolCallDoesNotRetryAfterAuthorizationRevocation() throws Exception {
        exerciseUser401(false, true, true);
    }

    private void exerciseUser401(boolean rejectAgain, boolean denyRetry) throws Exception {
        exerciseUser401(rejectAgain, denyRetry, false);
    }

    private void exerciseUser401(boolean rejectAgain, boolean denyRetry, boolean preparedTool) throws Exception {
        var tokenRequests = new AtomicInteger();
        var upstreamRequests = new AtomicInteger();
        var authorizations = java.util.Collections.synchronizedList(new ArrayList<String>());
        var requestBodies = java.util.Collections.synchronizedList(new ArrayList<tools.jackson.databind.JsonNode>());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            assertThat(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)))
                    .containsEntry("grant_type", "refresh_token")
                    .containsEntry("refresh_token", "refresh-secret");
            json(exchange, 200, "{\"access_token\":\"new-access\",\"expires_in\":300}");
        });
        server.createContext("/mcp", exchange -> {
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            var body = JSON.readTree(exchange.getRequestBody());
            requestBodies.add(body);
            int count = upstreamRequests.incrementAndGet();
            if (count == 1 || rejectAgain) {
                text(exchange, 401, "rejected");
                return;
            }
            String id = body.path("id").asText();
            json(
                    exchange,
                    200,
                    "{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                            + (preparedTool
                                    ? "\",\"result\":{\"resultType\":\"complete\",\"content\":[]}}"
                                    : "\",\"result\":{\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\",\"tools\":[]}}"));
        });
        server.start();
        String root = "http://localhost:" + server.getAddress().getPort();
        var oauth = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("token_url", root + "/token")
                .put("authorization_url", root + "/authorize")
                .put("client_id", "client")
                .put("client_secret", "secret")
                .put("omit_resource", true);
        var gateway = new GatewayRecord(
                "g1",
                "gateway",
                root + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
        var store = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
        long now = java.time.Instant.now().getEpochSecond();
        store.saveToken(GatewayOAuthTokenProviderTest.bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "old-access", "refresh-secret", "Bearer", now + 300, List.of(), now, now)));
        var http = HttpClient.newHttpClient();
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                policy,
                store,
                Duration.ofMinutes(10),
                Duration.ofSeconds(60));
        var client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, policy, provider);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
        if (preparedTool) {
            var params = JSON.createObjectNode().put("name", "echo");
            params.putObject("arguments").put("count", 1);
            var effective = JSON.createObjectNode().put("count", 2);
            var prepared = McpUpstreamClient.prepareFederatedToolCall(params, effective);
            var fenceCalls = new AtomicInteger();
            if (denyRetry) {
                assertThatThrownBy(() -> client.invokePreparedFederatedTool(
                                gateway,
                                "echo",
                                prepared,
                                inbound,
                                () -> {
                                    fenceCalls.incrementAndGet();
                                    if (upstreamRequests.get() != 0) throw new IllegalStateException("access revoked");
                                },
                                null))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error -> {
                            var mcp = (McpServiceException) error;
                            assertThat(mcp.code()).isEqualTo(-32003);
                            assertThat(mcp.data()
                                            .path("second_attempt_not_dispatched")
                                            .asBoolean())
                                    .isTrue();
                            assertThat(mcp.data().path("retryable").asBoolean()).isFalse();
                        });
                assertThat(upstreamRequests).hasValue(1);
                assertThat(requestBodies).hasSize(1);
                assertThat(authorizations).containsExactly("Bearer old-access");
                return;
            }
            assertThat(client.invokePreparedFederatedTool(
                                    gateway, "echo", prepared, inbound, fenceCalls::incrementAndGet, null)
                            .path("content")
                            .isArray())
                    .isTrue();
            assertThat(fenceCalls.get()).isGreaterThanOrEqualTo(2);
            assertThat(requestBodies).hasSize(2);
            assertThat(requestBodies.get(1)).isEqualTo(requestBodies.getFirst());
            assertThat(requestBodies
                            .getFirst()
                            .path("params")
                            .path("arguments")
                            .path("count")
                            .asInt())
                    .isEqualTo(2);
        } else if (denyRetry) {
            assertThatThrownBy(() ->
                            client.invoke(gateway, "tools/list", null, JSON.createObjectNode(), inbound, null, () -> {
                                if (upstreamRequests.get() != 0) throw new IllegalStateException("access revoked");
                            }))
                    .hasMessageContaining("access revoked");
            assertThat(tokenRequests).hasValue(0);
            assertThat(upstreamRequests).hasValue(1);
            assertThat(authorizations).containsExactly("Bearer old-access");
            return;
        } else if (rejectAgain) {
            assertThatThrownBy(() -> client.invoke(gateway, "tools/list", inbound))
                    .hasMessageContaining("rejected a refreshed user OAuth token");
            assertThat(store.findToken("g1", "user-1")).isEmpty();
        } else {
            assertThat(client.invoke(gateway, "tools/list", inbound)
                            .path("tools")
                            .isArray())
                    .isTrue();
        }
        assertThat(tokenRequests).hasValue(1);
        assertThat(upstreamRequests).hasValue(2);
        assertThat(authorizations).containsExactly("Bearer old-access", "Bearer new-access");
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
        GatewayOAuthTokenProvider oauthProvider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        McpUpstreamClient client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider);

        JsonNode result = client.invoke(gateway, "tools/list");
        assertThat(result.path("resultType").asText()).isEqualTo("complete");
        assertThat(upstreamAuthorization.get()).isEqualTo("Bearer fresh-token");
    }

    @Test
    void tokenExchangeNeverForwardsInboundJwtAndRetriesExactlyOnceAfterUpstream401() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger upstreamRequests = new AtomicInteger();
        var rejectAll = new java.util.concurrent.atomic.AtomicBoolean();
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
            if (request == 1 || rejectAll.get()) {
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
        GatewayOAuthTokenProvider oauthProvider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        List<SpanData> spans = new ArrayList<>();
        TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
        McpUpstreamClient client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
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

        rejectAll.set(true);
        assertThatThrownBy(() -> client.invoke(
                        gateway, "tools/call", "echo", JSON.createObjectNode().putObject("arguments"), inbound))
                .hasMessageContaining("rejected a freshly exchanged OAuth token");
        assertThat(upstreamRequests).hasValue(4);
        assertThat(tokenRequests).hasValue(3);
        rejectAll.set(false);
        assertThat(client.invoke(gateway, "tools/list", inbound)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
        assertThat(upstreamRequests).hasValue(5);
        assertThat(tokenRequests).hasValue(4);
    }

    @Test
    void expiredExchangedTokenIsRejectedBeforeAnyMcpDispatch() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger upstreamRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"short-lived\",\"token_type\":\"Bearer\",\"expires_in\":1}");
        });
        server.createContext("/mcp", exchange -> {
            upstreamRequests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.start();
        String root = "http://localhost:" + server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode()
                .put("grant_type", "token-exchange")
                .put("token_url", root + "/token")
                .put("client_id", "client")
                .put("client_secret", "secret")
                .put("target_audience", "https://downstream.example/mcp");
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                root + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 1024 * 1024, 0, policy);
        var client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 1024 * 1024, policy, provider);
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        GatewayRequest inbound = new GatewayRequest(
                        "POST",
                        "/mcp",
                        null,
                        Map.of("Authorization", List.of("Bearer " + jwt("user-1"))),
                        new byte[0],
                        null)
                .withPrincipal(principal);
        var delayed = new java.util.concurrent.atomic.AtomicBoolean();
        assertThatThrownBy(() ->
                        client.invoke(gateway, "tools/call", "echo", JSON.createObjectNode(), inbound, null, () -> {
                            if (tokenRequests.get() > 0 && delayed.compareAndSet(false, true)) Thread.sleep(2_100);
                        }))
                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                .hasMessageContaining("expired before dispatch");
        assertThat(tokenRequests).hasValue(1);
        assertThat(upstreamRequests).hasValue(0);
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
        GatewayOAuthTokenProvider oauthProvider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        McpUpstreamClient client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, policy, oauthProvider);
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
        // Validate OAuth preparation, token exchange, MCP preparation and the final JDK send boundary.
        // None of these checks retries the one-use continuation.
        assertThat(authorizationChecks).hasValue(4);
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
