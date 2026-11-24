package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthState;
import icu.funkye.clever.oauth.GatewayOAuthStore;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.oauth.RegisteredOAuthClientMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthClientResolverBodyDeadlineTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HttpServer server;

    @Test
    void metadataRetryRechecksFenceAndDoesNotAttemptFallbackAfterRejection() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            json(exchange, 503, "{}");
        });
        server.start();
        var config = configuredClient(issuer);
        var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        assertThatThrownBy(() -> resolver(Duration.ofSeconds(2), 1024 * 1024, 1, null)
                        .resolve(gateway(issuer, config), config, false, () -> {
                            if (checks.incrementAndGet() == 2) throw rejection;
                        }))
                .isSameAs(rejection);
        assertThat(requests).hasValue(1);
        assertThat(checks).hasValue(2);
    }

    @Test
    void dispatchFencePreventsMetadataAndDcrOutboundAndIsNeverSwallowed() throws Exception {
        AtomicInteger metadata = new AtomicInteger();
        AtomicInteger registrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        server.createContext("/.well-known/oauth-authorization-server", exchange -> {
            metadata.incrementAndGet();
            json(exchange, 200, metadata(issuer, true));
        });
        server.createContext("/register", exchange -> {
            registrations.incrementAndGet();
            json(exchange, 201, "{\"client_id\":\"x\",\"client_secret\":\"s\"}");
        });
        server.start();
        var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        var config = unregisteredClient(issuer, port);
        assertThatThrownBy(() -> resolver(Duration.ofSeconds(2), 1024 * 1024, 1, new RecordingStore())
                        .resolve(gateway(issuer, config), config, true, () -> {
                            throw rejection;
                        }))
                .isSameAs(rejection);
        assertThat(metadata).hasValue(0);
        assertThat(registrations).hasValue(0);
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> resolver(Duration.ofSeconds(2), 1024 * 1024, 1, new RecordingStore())
                        .resolve(gateway(issuer, config), config, true, () -> {
                            if (checks.incrementAndGet() == 2) throw rejection;
                        }))
                .isSameAs(rejection);
        assertThat(metadata).hasValue(1);
        assertThat(registrations).hasValue(0);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void authorizationServerMetadataBodyCannotOutliveRequestDeadline() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        String body = metadata(issuer, false);
        server.createContext(
                "/.well-known/oauth-authorization-server", exchange -> slowBody(exchange, 200, body, 1500));
        server.createContext("/.well-known/openid-configuration", exchange -> slowBody(exchange, 200, body, 1500));
        server.start();

        long started = System.nanoTime();
        assertThatThrownBy(() -> resolver(Duration.ofMillis(250), 1024 * 1024, 0, null)
                        .resolve(gateway(issuer, configuredClient(issuer)), configuredClient(issuer), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Authorization Server metadata");
        assertThat(elapsedMillis(started)).isLessThan(1200);
    }

    @Test
    void retryableMetadataBodyCannotHangRetryDrain() throws Exception {
        AtomicInteger oauthRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        server.createContext("/.well-known/oauth-authorization-server", exchange -> {
            oauthRequests.incrementAndGet();
            slowBody(exchange, 503, "{\"retry\":true}", 1500);
        });
        // The JDK test server uses a serial default executor. A cancelled first handler may still sleep while the
        // resolver attempts its OIDC fallback, so do not infer client retry behavior from fallback handler scheduling.
        server.createContext(
                "/.well-known/openid-configuration", exchange -> slowBody(exchange, 503, "{\"retry\":true}", 1500));
        server.start();

        long started = System.nanoTime();
        assertThatThrownBy(() -> resolver(Duration.ofMillis(250), 1024 * 1024, 1, null)
                        .resolve(gateway(issuer, configuredClient(issuer)), configuredClient(issuer), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Authorization Server metadata");
        assertThat(elapsedMillis(started)).isLessThan(1200);
        assertThat(oauthRequests.get()).isEqualTo(1);
    }

    @Test
    void dynamicClientRegistrationBodyCannotOutliveDeadlineAndIsNeverRetried() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server", exchange -> json(exchange, 200, metadata(issuer, true)));
        server.createContext("/register", exchange -> {
            registrations.incrementAndGet();
            slowBody(
                    exchange,
                    201,
                    "{\"client_id\":\"slow-client\",\"client_secret\":\"secret\",\"token_endpoint_auth_method\":\"client_secret_basic\"}",
                    1500);
        });
        server.start();

        RecordingStore store = new RecordingStore();
        ObjectNode config = unregisteredClient(issuer, port);
        long started = System.nanoTime();
        assertThatThrownBy(() -> resolver(Duration.ofMillis(250), 1024 * 1024, 0, store)
                        .resolve(gateway(issuer, config), config, true))
                .isInstanceOf(Exception.class);
        assertThat(elapsedMillis(started)).isLessThan(1200);
        assertThat(registrations.get()).isEqualTo(1);
        assertThat(store.saved.get()).isNull();
    }

    @Test
    void discoveryAndRegistrationKeepRawResponseLimit() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port;
        String oversized = "{\"padding\":\"" + "x".repeat(1024) + "\"}";
        server.createContext("/.well-known/oauth-authorization-server", exchange -> json(exchange, 200, oversized));
        server.createContext("/.well-known/openid-configuration", exchange -> json(exchange, 200, oversized));
        server.start();

        assertThatThrownBy(() -> resolver(Duration.ofSeconds(2), 256, 0, null)
                        .resolve(gateway(issuer, configuredClient(issuer)), configuredClient(issuer), false))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("CLEVER_OAUTH_MAX_RESPONSE_BYTES");
    }

    private static GatewayOAuthClientResolver resolver(
            Duration deadline, int maxBytes, int retries, GatewayOAuthStore store) {
        return new GatewayOAuthClientResolver(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                deadline,
                maxBytes,
                retries,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                store,
                true,
                true,
                true,
                List.of("read"),
                Set.of(),
                "client_secret_basic",
                true,
                Duration.ofSeconds(60),
                "Clever ({gateway_name})");
    }

    private static ObjectNode configuredClient(String issuer) {
        ObjectNode config = JSON.createObjectNode();
        config.put("issuer", issuer);
        config.put("grant_type", "authorization_code");
        config.put("client_id", "configured-client");
        config.put("redirect_uri", issuer + "/callback");
        return config;
    }

    private static ObjectNode unregisteredClient(String issuer, int port) {
        ObjectNode config = JSON.createObjectNode();
        config.put("issuer", issuer);
        config.put("grant_type", "authorization_code");
        config.put("redirect_uri", "http://127.0.0.1:" + port + "/callback");
        return config;
    }

    private static GatewayRecord gateway(String issuer, ObjectNode oauth) {
        return new GatewayRecord(
                "g1",
                "gateway",
                issuer + "/mcp",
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
    }

    private static String metadata(String issuer, boolean registration) {
        String registrationField = registration ? ",\"registration_endpoint\":\"" + issuer + "/register\"" : "";
        return "{\"issuer\":\"" + issuer + "\","
                + "\"authorization_endpoint\":\"" + issuer + "/authorize\","
                + "\"token_endpoint\":\"" + issuer + "/token\""
                + registrationField + ","
                + "\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],"
                + "\"code_challenge_methods_supported\":[\"S256\"],"
                + "\"token_endpoint_auth_methods_supported\":[\"client_secret_basic\"]}";
    }

    private static void slowBody(HttpExchange exchange, int status, String body, long delayMillis) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().flush();
        try {
            Thread.sleep(delayMillis);
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static final class RecordingStore implements GatewayOAuthStore {
        private final AtomicReference<RegisteredOAuthClient> saved = new AtomicReference<>();
        private volatile String lease;

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public Optional<GatewayOAuthToken> findToken(String gatewayId, String userId) {
            return Optional.empty();
        }

        @Override
        public void saveToken(GatewayOAuthToken token) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteToken(String gatewayId, String userId) {
            return false;
        }

        @Override
        public boolean tryAcquireRefreshLease(String gatewayId, String userId, String leaseId, long now, long until) {
            return false;
        }

        @Override
        public boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) {
            return false;
        }

        @Override
        public boolean deleteTokenIfRefreshLease(String gatewayId, String userId, String leaseId, long now) {
            return false;
        }

        @Override
        public void releaseRefreshLease(String gatewayId, String userId, String leaseId) {}

        @Override
        public void createState(GatewayOAuthState state) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<GatewayOAuthState> consumeState(String stateHash, long now) {
            return Optional.empty();
        }

        @Override
        public int deleteExpiredStates(long now) {
            return 0;
        }

        @Override
        public List<RegisteredOAuthClientMetadata> listRegisteredClients() {
            return List.of();
        }

        @Override
        public List<RegisteredOAuthClientMetadata> listRegisteredClients(String gatewayId) {
            return List.of();
        }

        @Override
        public Optional<RegisteredOAuthClient> findRegisteredClient(String gatewayId, String issuer) {
            RegisteredOAuthClient client = saved.get();
            return client != null
                            && client.gatewayId().equals(gatewayId)
                            && client.issuer().equals(issuer)
                    ? Optional.of(client)
                    : Optional.empty();
        }

        @Override
        public void saveRegisteredClient(RegisteredOAuthClient client) {
            saved.set(client);
        }

        @Override
        public boolean saveRegisteredClientIfRegistrationLease(RegisteredOAuthClient client, String leaseId) {
            if (!java.util.Objects.equals(lease, leaseId)) return false;
            saved.set(client);
            lease = null;
            return true;
        }

        @Override
        public boolean deleteRegisteredClient(String gatewayId, String issuer) {
            return false;
        }

        @Override
        public boolean tryAcquireRegistrationLease(
                String gatewayId, String issuer, String leaseId, long now, long until) {
            if (lease != null) return false;
            lease = leaseId;
            return true;
        }

        @Override
        public void releaseRegistrationLease(String gatewayId, String issuer, String leaseId) {
            if (java.util.Objects.equals(lease, leaseId)) lease = null;
        }

        @Override
        public Optional<GatewayOAuthExchangeToken> findExchangeToken(
                String gatewayId, String userId, String audienceHash, String exchangeKeyHash) {
            return Optional.empty();
        }
    }
}
