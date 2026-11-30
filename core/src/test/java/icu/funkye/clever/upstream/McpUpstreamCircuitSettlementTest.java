package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamCircuitSettlementTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void halfOpenOAuth401RetrySuccessSettlesExactlyOnceAsSuccess() throws Exception {
        RecordingStore store = new RecordingStore();
        try (OAuthHarness harness = oauthHarness(store, (exchange, requestNumber) -> {
            if (requestNumber == 1) {
                text(exchange, 401, "rejected");
                return;
            }
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            json(
                    exchange,
                    200,
                    response(
                            request,
                            "\"result\":{\"resultType\":\"complete\",\"tools\":[],\"ttlMs\":0,\"cacheScope\":\"private\"}"));
        })) {
            JsonNode result = harness.client().invoke(harness.gateway(), "tools/list", harness.inbound());
            assertThat(result.path("resultType").asText()).isEqualTo("complete");
            assertThat(harness.tokenRequests().get()).isEqualTo(2);
            assertThat(harness.upstreamRequests().get()).isEqualTo(2);
        }
        assertSingleSettlement(store, true);
    }

    @Test
    void halfOpenOAuthSecond401SettlesExactlyOnceAsFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (OAuthHarness harness = oauthHarness(store, (exchange, requestNumber) -> text(exchange, 401, "rejected"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list", harness.inbound()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("freshly exchanged OAuth token");
            assertThat(harness.tokenRequests().get()).isEqualTo(2);
            assertThat(harness.upstreamRequests().get()).isEqualTo(2);
        }
        assertSingleSettlement(store, false);
    }

    @Test
    void halfOpenTransportFailureSettlesExactlyOnceAsFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(store, exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.close();
        })) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(IOException.class);
        }
        assertSingleSettlement(store, false);
    }

    @Test
    void halfOpenMalformedMcpSettlesExactlyOnceAsFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(store, exchange -> json(exchange, 200, "{\"not\":\"json-rpc\"}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid JSON-RPC envelope");
        }
        assertSingleSettlement(store, false);
    }

    @Test
    void halfOpenValidBusinessErrorSettlesExactlyOnceAsSuccess() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(store, exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            json(exchange, 200, response(request, "\"error\":{\"code\":-32042,\"message\":\"policy denied\"}"));
        })) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOfSatisfying(McpServiceException.class, failure -> {
                        assertThat(failure.code()).isEqualTo(-32042);
                        assertThat(failure.getMessage()).isEqualTo("policy denied");
                    });
        }
        assertSingleSettlement(store, true);
    }

    @Test
    void halfOpenTerminal403SettlesExactlyOnceAsFailureEvenWithValidJsonRpc() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(store, exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            json(exchange, 403, response(request, "\"error\":{\"code\":-32043,\"message\":\"forbidden\"}"));
        })) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOfSatisfying(McpServiceException.class, failure -> {
                        assertThat(failure.code()).isEqualTo(-32043);
                        assertThat(failure.getMessage()).isEqualTo("forbidden");
                    });
        }
        assertSingleSettlement(store, false);
    }

    private static void assertSingleSettlement(RecordingStore store, boolean expected) {
        assertThat(store.acquireCalls).isEqualTo(1);
        assertThat(store.outcomes).containsExactly(expected);
    }

    private static Harness harness(RecordingStore store, ThrowingExchangeHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                handler.handle(exchange);
            } catch (Exception failure) {
                exchange.close();
                if (failure instanceof IOException io) throw io;
                throw new IOException(failure);
            }
        });
        server.start();

        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        McpUpstreamClient client = client(http, policy, oauth, store);
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http",
                "open",
                null,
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
        return new Harness(server, client, gateway);
    }

    private static OAuthHarness oauthHarness(RecordingStore store, ThrowingNumberedExchangeHandler upstreamHandler)
            throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger upstreamRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int request = tokenRequests.incrementAndGet();
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"exchanged-" + request + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        server.createContext("/mcp", exchange -> {
            try {
                upstreamHandler.handle(exchange, upstreamRequests.incrementAndGet());
            } catch (Exception failure) {
                exchange.close();
                if (failure instanceof IOException io) throw io;
                throw new IOException(failure);
            }
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauthConfig = JSON.createObjectNode();
        oauthConfig.put("grant_type", "token-exchange");
        oauthConfig.put("token_url", "http://localhost:" + port + "/token");
        oauthConfig.put("client_id", "client");
        oauthConfig.put("client_secret", "secret");
        oauthConfig.put("target_audience", "https://downstream.example/mcp");
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://localhost:" + port + "/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauthConfig,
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
        McpUpstreamClient client = client(http, policy, oauthProvider, store);
        String jwt = jwt("user-1");
        Principal principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        GatewayRequest inbound = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("Authorization", List.of("Bearer " + jwt)), new byte[0], null)
                .withPrincipal(principal);
        return new OAuthHarness(server, client, gateway, inbound, tokenRequests, upstreamRequests);
    }

    private static McpUpstreamClient client(
            HttpClient http, UpstreamTargetPolicy policy, GatewayOAuthTokenProvider oauth, RecordingStore store) {
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                1024 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                new GatewayGovernanceService(store));
    }

    private static String response(JsonNode request, String member) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + quote(request.path("id").asText()) + "," + member + "}";
    }

    private static String quote(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String jwt(String subject) {
        String header = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8));
        String signature =
                Base64.getUrlEncoder().withoutPadding().encodeToString("signature".getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + signature;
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

    @FunctionalInterface
    private interface ThrowingExchangeHandler {
        void handle(HttpExchange exchange) throws Exception;
    }

    @FunctionalInterface
    private interface ThrowingNumberedExchangeHandler {
        void handle(HttpExchange exchange, int requestNumber) throws Exception;
    }

    private record Harness(HttpServer server, McpUpstreamClient client, GatewayRecord gateway)
            implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private record OAuthHarness(
            HttpServer server,
            McpUpstreamClient client,
            GatewayRecord gateway,
            GatewayRequest inbound,
            AtomicInteger tokenRequests,
            AtomicInteger upstreamRequests)
            implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static final class RecordingStore implements GatewayGovernanceStore {
        private final List<Boolean> outcomes = new ArrayList<>();
        private int acquireCalls;

        @Override
        public Optional<CircuitBreakerPolicy> circuitBreakerPolicy(String gatewayId) {
            return Optional.empty();
        }

        @Override
        public CircuitBreakerPolicy saveCircuitBreakerPolicy(CircuitBreakerPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteCircuitBreakerPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public Optional<HeaderPolicy> headerPolicy(String gatewayId) {
            return Optional.empty();
        }

        @Override
        public HeaderPolicy saveHeaderPolicy(HeaderPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteHeaderPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public CircuitPermit acquireCircuitPermit(String gatewayId, long nowEpochMillis) {
            acquireCalls++;
            return new CircuitPermit(true, CircuitState.HALF_OPEN, 0L);
        }

        @Override
        public void recordCircuitResult(String gatewayId, long nowEpochMillis, boolean success) {
            outcomes.add(success);
        }

        @Override
        public CircuitSnapshot circuitSnapshot(String gatewayId) {
            return new CircuitSnapshot(gatewayId, CircuitState.HALF_OPEN, 0, 0, 1, 0, 0);
        }

        @Override
        public void resetCircuit(String gatewayId, long nowEpochMillis) {}
    }
}
