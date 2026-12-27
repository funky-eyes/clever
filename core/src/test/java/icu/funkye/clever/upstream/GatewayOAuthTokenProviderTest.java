package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.config.CleverConfig;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthTokenProviderTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HttpServer server;

    static GatewayOAuthToken bound(GatewayRecord gateway, GatewayOAuthToken token) throws McpServiceException {
        return new GatewayOAuthToken(
                token.gatewayId(),
                token.userId(),
                token.issuer(),
                token.accessToken(),
                token.refreshToken(),
                token.tokenType(),
                token.expiresAt(),
                token.scopes(),
                token.createdAt(),
                token.updatedAt(),
                GatewayOAuthTokenProvider.endpointBinding(gateway));
    }

    @Test
    void localAccessTokenSnapshotDoesNotRetainRefreshCredential() {
        var original = new GatewayOAuthToken(
                "gateway",
                "user",
                "https://issuer.example",
                "access",
                "refresh-secret",
                "Bearer",
                2_000L,
                List.of("read"),
                1_000,
                1_001,
                "endpoint-binding");
        var snapshot = GatewayOAuthTokenProvider.accessTokenSnapshot(original);
        assertThat(snapshot.accessToken()).isEqualTo("access");
        assertThat(snapshot.issuer()).isEqualTo(original.issuer());
        assertThat(snapshot.expiresAt()).isEqualTo(original.expiresAt());
        assertThat(snapshot.refreshToken()).isNull();
        assertThat(snapshot.endpointBinding()).isEqualTo("endpoint-binding");
        assertThat(original.refreshToken()).isEqualTo("refresh-secret");
    }

    @Test
    void legacyUnboundUserTokenRequiresReauthorization() throws Exception {
        var gateway = gateway("http://localhost:7777/mcp", authorizationCodeConfig(7777));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(new GatewayOAuthToken(
                "g1", "user-1", "legacy-access", "legacy-refresh", "Bearer", now + 3600, List.of(), now, now));
        var provider = provider(1024, 0, store);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThat(provider.authorizationStatus(gateway, "user-1").authorized()).isFalse();
        assertThatThrownBy(() -> provider.accessToken(gateway, user)).hasMessageContaining("authorization is required");
        assertThat(store.findToken("g1", "user-1")).isPresent();
    }

    @Test
    void storedAuthorizationDiagnosticsRejectMissingUnboundExpiredAndRevokedTokens() throws Exception {
        var gateway = gateway("http://localhost:7777/mcp", authorizationCodeConfig(7777));
        var store = new InMemoryOAuthStore();
        var provider = provider(1024 * 1024, 0, store);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        long now = Instant.now().getEpochSecond();

        assertThatThrownBy(() -> provider.readStoredAuthorizationCodeToken(gateway, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("stored OAuth authorization is required");
        assertThatThrownBy(() -> provider.readStoredAuthorizationCodeToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        store.saveToken(new GatewayOAuthToken(
                "g1", "user-1", "legacy-access", "refresh", "Bearer", now + 3600, List.of(), now, now));
        assertThatThrownBy(() -> provider.readStoredAuthorizationCodeToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "expired", "refresh", "Bearer", now - 1, List.of(), now, now)));
        assertThatThrownBy(() -> provider.readStoredAuthorizationCodeToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("expired or invalid");
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "valid", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        try (var pinned = provider.readStoredAuthorizationCodeToken(gateway, user)) {
            assertThat(pinned.accessToken()).isEqualTo("valid");
            pinned.check();
            assertThat(provider.revokeLocalAuthorization("g1", "user-1")).isTrue();
            assertThatThrownBy(pinned::check).isInstanceOf(McpServiceException.class);
        }
    }

    @Test
    void authorizationCodeMetadataLookupRechecksFenceBeforeNetwork() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var config =
                JSON.createObjectNode().put("grant_type", "authorization_code").put("client_id", "client");
        var gateway = gateway("http://localhost:" + port + "/mcp", config);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> provider(1024 * 1024, 0, new InMemoryOAuthStore())
                        .resolveAccessToken(gateway, user, null, () -> {
                            if (checks.incrementAndGet() == 2) throw rejection;
                        }))
                .isSameAs(rejection);
        assertThat(requests).hasValue(0);
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void failedDispatchFenceDoesNotReachTokenEndpointOrPoisonTokenExchangeCache() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"fresh\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var provider = provider(1024 * 1024, 0);
        var gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String bearer = "Bearer " + jwt("user-1", "signature");
        var denied = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> provider.resolveAccessToken(gateway, user, bearer, () -> {
                    if (checks.incrementAndGet() == 2) throw denied;
                }))
                .isSameAs(denied);
        assertThat(requests).hasValue(0);
        assertThat(provider.resolveAccessToken(gateway, user, bearer, () -> {}).accessToken())
                .isEqualTo("fresh");
        assertThat(requests).hasValue(1);
    }

    @Test
    void clientCredentialsReuseFreshTokenAndSeparateChangedTrustConfiguration() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int sequence = requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"access_token\":\"token-" + sequence + "\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var config = oauth("http://localhost:" + port + "/token");
        var first = gateway("http://localhost:" + port + "/mcp", config);
        var provider = provider(1024 * 1024, 0);
        assertThat(provider.accessToken(first)).isEqualTo("token-1");
        assertThat(provider.accessToken(first)).isEqualTo("token-1");
        assertThat(requests).hasValue(1);

        var rotated = config.deepCopy().put("client_secret", "rotated-secret");
        assertThat(provider.accessToken(gateway(first.url(), rotated))).isEqualTo("token-2");
        var scoped = config.deepCopy();
        scoped.putArray("scopes").add("different-scope");
        assertThat(provider.accessToken(gateway(first.url(), scoped))).isEqualTo("token-3");
        int otherPort = port == 65535 ? port - 1 : port + 1;
        assertThat(provider.accessToken(gateway("http://localhost:" + otherPort + "/mcp", config)))
                .isEqualTo("token-4");
        assertThat(requests).hasValue(4);
        assertThat(provider.accessToken(first)).isEqualTo("token-1");
    }

    @Test
    void clientCredentialsApplyAisixDefaultLifetimeAndExpirySkew() throws Exception {
        var requests = new AtomicInteger();
        var expiry = new AtomicReference<String>("");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int sequence = requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"access_token\":\"token-" + sequence + "\"" + expiry.get() + "}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var config = oauth("http://localhost:" + port + "/token");
        var provider = provider(1024 * 1024, 0);
        String url = "http://localhost:" + port + "/mcp";
        var defaultLifetime = gateway(url, config);
        assertThat(provider.accessToken(defaultLifetime)).isEqualTo("token-1");
        assertThat(provider.accessToken(defaultLifetime)).isEqualTo("token-1");
        assertThat(requests).hasValue(1);

        expiry.set(",\"expires_in\":60");
        var shortLived = gateway(url, config.deepCopy().put("client_secret", "short-lived"));
        assertThat(provider.accessToken(shortLived)).isEqualTo("token-2");
        assertThat(provider.accessToken(shortLived)).isEqualTo("token-3");
        expiry.set(",\"expires_in\":18446744073709551615");
        var capped = gateway(url, config.deepCopy().put("client_secret", "capped"));
        assertThat(provider.accessToken(capped)).isEqualTo("token-4");
        assertThat(provider.accessToken(capped)).isEqualTo("token-4");
        expiry.set(",\"expires_in\":\"3600\"");
        var invalid = gateway(url, config.deepCopy().put("client_secret", "invalid"));
        assertThatThrownBy(() -> provider.accessToken(invalid)).hasMessageContaining("expires_in");
        assertThat(requests).hasValue(5);
    }

    @Test
    void clientCredentialsLargeValidTokenIsCached() throws Exception {
        var requests = new AtomicInteger();
        String token = "t".repeat(4097);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"access_token\":\"" + token + "\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", oauth("http://localhost:" + port + "/token"));
        var provider = provider(1024 * 1024, 0);
        assertThat(provider.accessToken(gateway)).isEqualTo(token);
        assertThat(provider.accessToken(gateway)).isEqualTo(token);
        assertThat(requests).hasValue(1);
    }

    @Test
    void clientCredentialsConcurrentMissesDoNotSerializeOnCacheLock() throws Exception {
        var arrived = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        var requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int sequence = requests.incrementAndGet();
            arrived.countDown();
            try {
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("test timeout");
                json(exchange, 200, "{\"access_token\":\"parallel-" + sequence + "\",\"expires_in\":3600}");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        });
        try (var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(serverExecutor);
            server.start();
            int port = server.getAddress().getPort();
            var config = oauth("http://localhost:" + port + "/token");
            var gateway = gateway("http://localhost:" + port + "/mcp", config);
            var provider = provider(1024 * 1024, 0);
            var one = callers.submit(() -> provider.accessToken(gateway));
            var two = callers.submit(() -> provider.accessToken(gateway));
            try {
                assertThat(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            } finally {
                release.countDown();
            }
            assertThat(one.get()).startsWith("parallel-");
            assertThat(two.get()).startsWith("parallel-");
            assertThat(provider.accessToken(gateway)).startsWith("parallel-");
            assertThat(requests).hasValue(2);
        } finally {
            release.countDown();
        }
    }

    @Test
    void clientCredentialsUsesBasicScopeAndGatewayOriginResource() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<Map<String, String>> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            form.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(exchange, 200, "{\"access_token\":\"fresh-token\",\"token_type\":\"Bearer\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "client_credentials");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client id");
        oauth.put("client_secret", "s/ecret");
        oauth.putArray("scopes").add("read").add("write");
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);

        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0);
        assertThat(provider.accessToken(gateway)).isEqualTo("fresh-token");
        assertThat(authorization.get()).isEqualTo(GatewayOAuthTokenProvider.basic("client id", "s/ecret"));
        assertThat(form.get())
                .containsEntry("grant_type", "client_credentials")
                .containsEntry("scope", "read write")
                .containsEntry("resource", "http://localhost:" + port);
    }

    @Test
    void audienceWithoutExplicitResourceSuppressesDerivedResourceAndSupportsClientSecretPost() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<Map<String, String>> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            form.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(exchange, 200, "{\"access_token\":\"post-token\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.put("token_endpoint_auth_method", "client_secret_post");
        oauth.put("audience", "api.example.com");

        assertThat(provider(1024 * 1024, 0).accessToken(gateway("http://localhost:" + port + "/mcp", oauth)))
                .isEqualTo("post-token");
        assertThat(authorization.get()).isNull();
        assertThat(form.get())
                .containsEntry("client_id", "client")
                .containsEntry("client_secret", "secret")
                .containsEntry("audience", "api.example.com")
                .doesNotContainKey("resource");
    }

    @Test
    void tokenEndpointRedirectIsNotFollowed() throws Exception {
        AtomicInteger redirectedHits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            exchange.getResponseHeaders().add("Location", "/redirected");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirected", exchange -> {
            redirectedHits.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"should-not-be-used\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = oauth("http://localhost:" + port + "/token");
        assertThatThrownBy(
                        () -> provider(1024 * 1024, 0).accessToken(gateway("http://localhost:" + port + "/mcp", oauth)))
                .hasMessageContaining("HTTP 302");
        assertThat(redirectedHits.get()).isZero();
    }

    @Test
    void tokenResponseIsBounded() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/token", exchange -> json(exchange, 200, "{\"access_token\":\"" + "x".repeat(200) + "\"}"));
        server.start();

        int port = server.getAddress().getPort();
        assertThatThrownBy(() -> provider(64, 0)
                        .accessToken(gateway(
                                "http://localhost:" + port + "/mcp", oauth("http://localhost:" + port + "/token"))))
                .hasMessageContaining("CLEVER_OAUTH_MAX_RESPONSE_BYTES");
    }

    @Test
    void transientTokenFailuresAreRetriedWithinConfiguredBudget() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            if (requests.incrementAndGet() == 1) json(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
            else json(exchange, 200, "{\"access_token\":\"retried\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        assertThat(provider(1024, 1)
                        .accessToken(gateway(
                                "http://localhost:" + port + "/mcp", oauth("http://localhost:" + port + "/token"))))
                .isEqualTo("retried");
        assertThat(requests.get()).isEqualTo(2);
    }

    @Test
    void cancelledExchangeOwnerStillEnforcesRevocationBeforeTokenDispatch() throws Exception {
        var requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"fresh\",\"expires_in\":300}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        var provider = provider(1024 * 1024, 0);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ownerFinished = new java.util.concurrent.CountDownLatch(1);
        var denied = new java.util.concurrent.CountDownLatch(1);
        var revoked = new java.util.concurrent.atomic.AtomicBoolean();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var owner = executor.submit(() -> {
                try {
                    return provider.resolveAccessToken(gateway, user, "Bearer " + jwt("user-1", "old"), () -> {
                        if (Thread.currentThread().getName().equals("clever-oauth-token-exchange")) {
                            entered.countDown();
                            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new IllegalStateException("test timeout");
                        }
                        if (revoked.get()) {
                            denied.countDown();
                            throw new McpServiceException(-32003, "authorization revoked");
                        }
                    });
                } finally {
                    ownerFinished.countDown();
                }
            });
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(owner.cancel(true)).isTrue();
            assertThat(ownerFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    .isTrue();
            revoked.set(true);
            release.countDown();
            assertThat(denied.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(requests).hasValue(0);
            assertThat(provider.accessToken(gateway, user, "Bearer " + jwt("user-1", "fresh")))
                    .isEqualTo("fresh");
            assertThat(requests).hasValue(1);
        } finally {
            release.countDown();
        }
    }

    @Test
    void tokenExchangeCachesBySubjectTokenAndConfigurationFingerprints() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<Map<String, String>> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            form.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"exchanged-token\",\"token_type\":\"Bearer\","
                            + "\"issued_token_type\":\"urn:ietf:params:oauth:token-type:access_token\",\"expires_in\":3600}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        store.observedRequestThread = Thread.currentThread();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String jwt = jwt("user-1", "sig-one");

        assertThat(provider.accessToken(gateway, user, "Bearer " + jwt)).isEqualTo("exchanged-token");
        assertThat(provider.accessToken(gateway, user, "Bearer " + jwt)).isEqualTo("exchanged-token");
        assertThat(requests.get()).isEqualTo(1);
        assertThat(authorization.get()).isEqualTo(GatewayOAuthTokenProvider.basic("client", "secret"));
        assertThat(form.get())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", jwt)
                .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:jwt")
                .containsEntry("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
                .containsEntry("audience", "https://downstream.example/mcp")
                .containsEntry("scope", "mcp.invoke");

        String rotatedJwt = jwt("user-1", "sig-two");
        assertThat(provider.accessToken(gateway, user, "Bearer " + rotatedJwt)).isEqualTo("exchanged-token");
        assertThat(requests.get()).isEqualTo(2);

        ObjectNode rotatedConfig = tokenExchangeConfig(port);
        rotatedConfig.put("client_secret", "rotated-secret");
        rotatedConfig.putArray("scopes").add("mcp.invoke").add("mcp.admin");
        GatewayRecord rotatedGateway = gateway("http://localhost:" + port + "/mcp", rotatedConfig);
        assertThat(provider.accessToken(rotatedGateway, user, "Bearer " + rotatedJwt))
                .isEqualTo("exchanged-token");
        assertThat(requests.get()).isEqualTo(3);
        assertThat(authorization.get()).isEqualTo(GatewayOAuthTokenProvider.basic("client", "rotated-secret"));
        assertThat(form.get()).containsEntry("scope", "mcp.invoke mcp.admin");
        assertThat(store.observedCalls).hasValue(0);
        assertThat(store.calledOnRequestThread).isFalse();
    }

    @Test
    void tokenExchangeSingleFlightsConcurrentRequestsAndDoesNotCacheFailures() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = requests.incrementAndGet();
            if (request == 1) {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                json(exchange, 200, "{\"access_token\":\"single-flight\",\"expires_in\":300}");
            } else {
                json(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
            }
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String jwt = jwt("user-1", "parallel");
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> provider.accessToken(gateway, user, "Bearer " + jwt));
            Future<String> second = executor.submit(() -> provider.accessToken(gateway, user, "Bearer " + jwt));
            assertThat(first.get()).isEqualTo("single-flight");
            assertThat(second.get()).isEqualTo("single-flight");
        } finally {
            executor.shutdownNow();
        }
        assertThat(requests.get()).isEqualTo(1);

        provider.invalidateTokenExchange(gateway, user);
        assertThatThrownBy(() -> provider.accessToken(gateway, user, "Bearer " + jwt))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("HTTP 503");
        assertThatThrownBy(() -> provider.accessToken(gateway, user, "Bearer " + jwt))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("HTTP 503");
        assertThat(requests.get()).isEqualTo(3);
    }

    @Test
    void tokenExchangeCapsU64LifetimeAndRejectsSignedNumericStringsForParsing() throws Exception {
        long now = 1_000;
        assertThat(GatewayOAuthTokenProvider.exchangeTokenExpiresAt(JSON.readTree("18446744073709551615"), now))
                .isEqualTo(now + 30L * 24 * 3600);
        assertThat(GatewayOAuthTokenProvider.exchangeTokenExpiresAt(JSON.readTree("\"-0\""), now))
                .isEqualTo(now + 3600);
        assertThat(GatewayOAuthTokenProvider.exchangeTokenExpiresAt(JSON.readTree("\"18446744073709551616\""), now))
                .isEqualTo(now + 3600);
    }

    @Test
    void tokenExchangeAppliesAisixLifetimeDefaultsAndEarlyExpiry() throws Exception {
        var requests = new AtomicInteger();
        var expiry = new AtomicReference<String>("");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"exchange-" + requests.incrementAndGet() + "\"" + expiry.get() + "}");
        });
        server.start();
        int port = server.getAddress().getPort();
        String url = "http://localhost:" + port + "/mcp";
        var config = tokenExchangeConfig(port);
        var provider = provider(1024 * 1024, 0);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String bearer = "Bearer " + jwt("user-1", "expiry");

        var defaults = gateway(url, config);
        assertThat(provider.accessToken(defaults, user, bearer)).isEqualTo("exchange-1");
        assertThat(provider.accessToken(defaults, user, bearer)).isEqualTo("exchange-1");
        expiry.set(",\"expires_in\":60");
        var shortLived = gateway(url, config.deepCopy().put("client_secret", "short"));
        assertThat(provider.accessToken(shortLived, user, bearer)).isEqualTo("exchange-2");
        assertThat(provider.accessToken(shortLived, user, bearer)).isEqualTo("exchange-3");
        expiry.set(",\"expires_in\":\"120\"");
        var numericString = gateway(url, config.deepCopy().put("client_secret", "string"));
        assertThat(provider.accessToken(numericString, user, bearer)).isEqualTo("exchange-4");
        assertThat(provider.accessToken(numericString, user, bearer)).isEqualTo("exchange-4");
        expiry.set(",\"expires_in\":\"invalid\"");
        var invalid = gateway(url, config.deepCopy().put("client_secret", "invalid"));
        assertThat(provider.accessToken(invalid, user, bearer)).isEqualTo("exchange-5");
        assertThat(provider.accessToken(invalid, user, bearer)).isEqualTo("exchange-5");
        assertThat(requests).hasValue(5);
    }

    @Test
    void tokenExchangeUsesReplicaLocalCacheWithoutStoreCalls() throws Exception {
        var requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"replica-token-" + requests.incrementAndGet() + "\",\"expires_in\":300}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        var store = new InMemoryOAuthStore();
        var first = provider(1024 * 1024, 0, store);
        var second = provider(1024 * 1024, 0, store);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String bearer = "Bearer " + jwt("user-1", "replica");

        var rejected = first.resolveAccessToken(gateway, user, bearer);
        assertThat(rejected.accessToken()).isEqualTo("replica-token-1");
        assertThat(second.accessToken(gateway, user, bearer)).isEqualTo("replica-token-2");
        assertThat(first.invalidateTokenExchange(rejected)).isTrue();
        assertThat(first.accessToken(gateway, user, bearer)).isEqualTo("replica-token-3");
        assertThat(second.accessToken(gateway, user, bearer)).isEqualTo("replica-token-2");
        assertThat(store.observedCalls).hasValue(0);
        assertThat(requests).hasValue(3);
    }

    @Test
    void tokenExchangeCachesIndependentlyAcrossProviderInstances() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = requests.incrementAndGet();
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            json(exchange, 200, "{\"access_token\":\"cluster-token-" + request + "\",\"expires_in\":300}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        InMemoryOAuthStore sharedStore = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider replicaA = provider(1024 * 1024, 0, sharedStore);
        GatewayOAuthTokenProvider replicaB = provider(1024 * 1024, 0, sharedStore);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String jwt = jwt("user-1", "cluster");

        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> replicaA.accessToken(gateway, user, "Bearer " + jwt));
            Future<String> second = executor.submit(() -> replicaB.accessToken(gateway, user, "Bearer " + jwt));
            assertThat(java.util.Set.of(first.get(), second.get()))
                    .containsExactlyInAnyOrder("cluster-token-1", "cluster-token-2");
        } finally {
            executor.shutdownNow();
        }
        assertThat(requests.get()).isEqualTo(2);

        GatewayOAuthTokenProvider replicaC = provider(1024 * 1024, 0, sharedStore);
        assertThat(replicaC.accessToken(gateway, user, "Bearer " + jwt)).isEqualTo("cluster-token-3");
        assertThat(requests.get()).isEqualTo(3);

        assertThat(replicaC.invalidateTokenExchange(gateway, user)).isTrue();
        assertThat(replicaC.accessToken(gateway, user, "Bearer " + jwt)).isEqualTo("cluster-token-4");
        assertThat(requests.get()).isEqualTo(4);
        assertThat(sharedStore.observedCalls).hasValue(0);
        assertThat(sharedStore.exchangeCleanupCalls).hasValue(0);
    }

    @Test
    void delayedTokenExchange401CannotDeleteReplacementForSameTrustKey() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = requests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"successor-" + request + "\",\"expires_in\":300}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        InMemoryOAuthStore sharedStore = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, sharedStore);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        String jwt = jwt("user-1", "delayed-401");

        GatewayOAuthTokenProvider.ResolvedAccessToken rejected =
                provider.resolveAccessToken(gateway, user, "Bearer " + jwt);
        assertThat(rejected.accessToken()).isEqualTo("successor-1");
        assertThat(provider.invalidateTokenExchange(rejected)).isTrue();
        GatewayOAuthTokenProvider.ResolvedAccessToken replacement =
                provider.resolveAccessToken(gateway, user, "Bearer " + jwt);
        assertThat(replacement.accessToken()).isEqualTo("successor-2");
        assertThat(requests.get()).isEqualTo(2);

        // The delayed duplicate 401 is still recognized as token-exchange, but compare-invalidation must not
        // remove the replacement that now occupies the same hashed exchange key.
        assertThat(provider.invalidateTokenExchange(rejected)).isTrue();
        assertThat(provider.accessToken(gateway, user, "Bearer " + jwt)).isEqualTo("successor-2");
        assertThat(requests.get()).isEqualTo(2);
        assertThat(sharedStore.observedCalls).hasValue(0);
    }

    @Test
    void tokenExchangeRejectsOpaqueOrBootstrapCredentialsWithoutCallingIdentityProvider() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"must-not-be-used\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThatThrownBy(() -> provider.accessToken(gateway, user, "Bearer opaque-api-key"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("verified inbound user JWT");
        assertThatThrownBy(() -> provider.accessToken(gateway, Principal.bootstrap(), "Bearer " + jwt("x", "y")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("verified inbound user JWT");
        assertThat(requests.get()).isZero();
    }

    @Test
    void tokenExchangeCanUseExistingUserOauthTokenAsSubject() throws Exception {
        AtomicReference<Map<String, String>> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            form.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(exchange, 200, "{\"access_token\":\"obo-token\",\"expires_in\":300}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = tokenExchangeConfig(port);
        oauth.put("subject_token_source", "user_oauth_token");
        oauth.put("subject_token_type", "urn:ietf:params:oauth:token-type:access_token");
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer.example",
                        "existing-user-access",
                        "refresh",
                        "Bearer",
                        now + 600,
                        List.of("read"),
                        now,
                        now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThat(provider.accessToken(gateway, user, null)).isEqualTo("obo-token");
        assertThat(form.get())
                .containsEntry("subject_token", "existing-user-access")
                .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:access_token");
    }

    @Test
    void tokenExchangeRejectsNonBearerExchangeResponse() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/token",
                exchange -> json(
                        exchange,
                        200,
                        "{\"access_token\":\"not-forwardable\",\"token_type\":\"N_A\",\"expires_in\":300}"));
        server.start();
        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThatThrownBy(() -> provider(1024 * 1024, 0).accessToken(gateway, user, "Bearer " + jwt("user-1", "sig")))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("unsupported token_type");
    }

    @Test
    void authorizationCodeUsesPkceSingleUseStateAndStoresPerUserToken() throws Exception {
        AtomicReference<Map<String, String>> tokenForm = new AtomicReference<>();
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger movedUpstreamRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            tokenForm.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"user-access\",\"refresh_token\":\"refresh-1\","
                            + "\"token_type\":\"Bearer\",\"expires_in\":3600,\"scope\":\"read write\"}");
        });
        server.createContext("/authorize", exchange -> json(exchange, 404, "{}"));
        server.createContext("/other-mcp", exchange -> {
            movedUpstreamRequests.incrementAndGet();
            json(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[]}}");
        });
        server.start();

        int port = server.getAddress().getPort();
        ObjectNode oauth = authorizationCodeConfig(port);
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(gateway, "user-1");
        Map<String, String> authorizationQuery =
                parseForm(start.authorizationUri().getRawQuery());
        String rawState = authorizationQuery.get("state");
        assertThat(rawState).isNotBlank();
        assertThat(authorizationQuery)
                .containsEntry("response_type", "code")
                .containsEntry("client_id", "client")
                .containsEntry("redirect_uri", "http://localhost:" + port + "/oauth/callback")
                .containsEntry("code_challenge_method", "S256")
                .containsEntry("scope", "read write");
        assertThat(authorizationQuery.get("code_challenge")).isNotBlank();
        assertThat(store.states).hasSize(1).containsKey(GatewayOAuthTokenProvider.stateHash(rawState));
        GatewayOAuthState persistedState = store.states.values().iterator().next();
        assertThat(persistedState.stateHash()).isNotEqualTo(rawState);
        assertThat(persistedState.codeVerifier()).isNotBlank();

        GatewayOAuthState consumed = provider.consumeAuthorizationState(rawState);
        assertThatThrownBy(() -> provider.consumeAuthorizationState(rawState))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("replayed");

        GatewayOAuthToken token = provider.completeAuthorization(gateway, consumed, "authorization-code");
        assertThat(token.userId()).isEqualTo("user-1");
        assertThat(token.accessToken()).isEqualTo("user-access");
        assertThat(token.refreshToken()).isEqualTo("refresh-1");
        assertThat(token.scopes()).containsExactly("read", "write");
        assertThat(tokenForm.get())
                .containsEntry("grant_type", "authorization_code")
                .containsEntry("code", "authorization-code")
                .containsEntry("code_verifier", persistedState.codeVerifier())
                .containsEntry("redirect_uri", persistedState.redirectUri());

        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gateway, user)).isEqualTo("user-access");
        assertThat(tokenRequests.get()).isEqualTo(1);
        GatewayRecord moved = gateway("http://localhost:" + port + "/other-mcp", oauth);
        assertThatThrownBy(() -> provider.accessToken(moved, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization");
        var inbound = new icu.funkye.clever.routing.GatewayRequest(
                        "POST", "/mcp", null, Map.of(), new byte[0], new InetSocketAddress("127.0.0.1", 1000))
                .withPrincipal(user);
        try (var client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(2),
                1024 * 1024,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                provider)) {
            assertThatThrownBy(() -> client.invoke(moved, "tools/list", null, JSON.createObjectNode(), inbound))
                    .isInstanceOf(McpServiceException.class);
        }
        assertThat(movedUpstreamRequests)
                .as("old OAuth token must never reach the new endpoint")
                .hasValue(0);
        ObjectNode changedEndpoint = oauth.deepCopy();
        changedEndpoint.put("token_url", "http://localhost:" + port + "/other-token");
        assertThatThrownBy(() -> provider.accessToken(gateway(gateway.url(), changedEndpoint), user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization");
        assertThat(provider.accessToken(gateway, user)).isEqualTo("user-access");
    }

    @Test
    void authorizationCallbackRejectsGatewayVersionChangeBeforeTokenExchange() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"must-not-be-used\"}");
        });
        server.createContext("/authorize", exchange -> json(exchange, 404, "{}"));
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord original = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(original, "user-1");
        GatewayOAuthState state = provider.consumeAuthorizationState(
                parseForm(start.authorizationUri().getRawQuery()).get("state"));
        GatewayRecord changed = new GatewayRecord(
                original.id(),
                original.name(),
                original.url(),
                original.transport(),
                original.authType(),
                original.oauthConfig(),
                original.enabled(),
                original.visibility(),
                original.teamId(),
                original.ownerId(),
                original.addHeaders(),
                original.removeHeaders(),
                original.createdAt(),
                original.updatedAt() + 1,
                original.version() + 1,
                original.toolCount(),
                original.promptCount(),
                original.resourceCount());

        assertThatThrownBy(() -> provider.completeAuthorization(changed, state, "authorization-code"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("configuration changed");
        assertThat(tokenRequests.get()).isZero();
        assertThat(store.findToken(original.id(), "user-1")).isEmpty();
    }

    @Test
    void authorizationStatusReportsOnlyNonSecretCredentialMetadata() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStatus empty = provider.authorizationStatus(gateway, "user-1");
        assertThat(empty.authorized()).isFalse();
        assertThat(empty.expiresAt()).isNull();
        assertThat(empty.scopes()).isEmpty();

        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "secret-access",
                        "secret-refresh",
                        "Bearer",
                        now - 1,
                        List.of("read", "write"),
                        now - 100,
                        now - 100)));
        GatewayOAuthTokenProvider.AuthorizationStatus status = provider.authorizationStatus(gateway, "user-1");
        assertThat(status.authorized()).isTrue();
        assertThat(status.accessTokenExpired()).isTrue();
        assertThat(status.refreshable()).isTrue();
        assertThat(status.expiresAt()).isEqualTo(now - 1);
        assertThat(status.scopes()).containsExactly("read", "write");
        assertThat(status.toString()).doesNotContain("secret-access", "secret-refresh");
    }

    @Test
    void authorizationCodeCachesUserCredentialOffThreadAndLocalRevocationInvalidatesIt() throws Exception {
        GatewayRecord gateway = gateway("http://localhost:7777/mcp", authorizationCodeConfig(7777));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "valid", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThat(provider.accessToken(gateway, user)).isEqualTo("valid");
        assertThat(provider.accessToken(gateway, user)).isEqualTo("valid");
        assertThat(store.tokenFindCalls).hasValue(1);
        assertThat(store.tokenFindThread.get()).isNotSameAs(Thread.currentThread());
        assertThat(store.tokenFindThread.get().isVirtual()).isTrue();
        assertThat(provider.revokeLocalAuthorization("g1", "user-1")).isTrue();
        assertThatThrownBy(() -> provider.accessToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        assertThat(store.tokenFindCalls).hasValue(2);
    }

    @Test
    void scheduledCacheCleanupKeepsIdleValidCredentialAndRevocationStillDeniesIt() throws Exception {
        GatewayRecord gateway = gateway("http://localhost:7777/mcp", authorizationCodeConfig(7777));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "valid", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (GatewayOAuthTokenProvider provider = new GatewayOAuthTokenProvider(CleverConfig.fromSystem(), store)) {
            assertThat(provider.accessToken(gateway, user)).isEqualTo("valid");
            assertThat(store.tokenFindCalls).hasValue(1);

            OAuthCacheMaintenanceTest.cleanupTask().run();

            assertThat(provider.accessToken(gateway, user)).isEqualTo("valid");
            assertThat(store.tokenFindCalls).hasValue(1);

            assertThat(provider.revokeLocalAuthorization("g1", "user-1")).isTrue();
            assertThatThrownBy(() -> provider.accessToken(gateway, user))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("authorization is required");
            assertThat(store.tokenFindCalls).hasValue(2);
            assertThat(store.findToken("g1", "user-1")).isEmpty();
        }
    }

    @Test
    void dcrRuntimeCacheIsInvalidatedButInteractiveCallbackUsesAuthoritativeRegistration() throws Exception {
        int port = 7777;
        String issuer = "http://localhost:" + port;
        ObjectNode config = authorizationCodeConfig(port);
        config.put("issuer", issuer);
        config.remove("client_id");
        config.remove("client_secret");
        GatewayRecord gateway = gateway(issuer + "/mcp", config);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveRegisteredClient(registeredClient(issuer, "first", now));
        var resolver = new GatewayOAuthClientResolver(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                false,
                true,
                true,
                List.of("read"),
                Set.of(),
                "client_secret_basic",
                false,
                Duration.ofSeconds(300),
                "Clever ({gateway_name})");

        assertThat(resolver.resolve(gateway, config, false, null)
                        .path("client_id")
                        .asText())
                .isEqualTo("first");
        assertThat(resolver.resolve(gateway, config, false, null)
                        .path("client_id")
                        .asText())
                .isEqualTo("first");
        assertThat(store.clientFindCalls).hasValue(1);
        assertThat(store.clientFindThread.get().isVirtual()).isTrue();
        var lease = new AtomicReference<GatewayOAuthCredentialCache.Lease>();
        assertThat(resolver.resolve(gateway, config, false, null, lease::set)
                        .path("client_id")
                        .asText())
                .isEqualTo("first");
        assertThat(lease.get()).isNotNull();
        lease.get().check();
        store.saveRegisteredClient(registeredClient(issuer, "replacement", now));
        assertThat(resolver.resolve(gateway, config, false, null)
                        .path("client_id")
                        .asText())
                .isEqualTo("first");
        assertThat(resolver.resolve(gateway, config, false).path("client_id").asText())
                .isEqualTo("replacement");
        resolver.invalidateRegisteredClient("g1", issuer);
        try {
            assertThatThrownBy(() -> lease.get().check()).isInstanceOf(McpServiceException.class);
        } finally {
            lease.get().close();
        }
        assertThat(resolver.resolve(gateway, config, false, null)
                        .path("client_id")
                        .asText())
                .isEqualTo("replacement");
    }

    private static RegisteredOAuthClient registeredClient(String issuer, String clientId, long now) {
        return new RegisteredOAuthClient(
                "g1",
                issuer,
                clientId,
                "secret",
                List.of(issuer + "/oauth/callback"),
                List.of("authorization_code"),
                List.of("code"),
                List.of("read", "write"),
                "client_secret_basic",
                null,
                null,
                null,
                now,
                now);
    }

    @Test
    void authorizationCodeRefreshesNearExpiryAndPreservesRefreshTokenWhenNotRotated() throws Exception {
        AtomicReference<Map<String, String>> form = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            form.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(exchange, 200, "{\"access_token\":\"refreshed-access\",\"expires_in\":3600}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "old-access",
                        "refresh-1",
                        "Bearer",
                        now + 5,
                        List.of("read"),
                        now - 100,
                        now - 100)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        store.observedRequestThread = Thread.currentThread();
        assertThat(provider.accessToken(gateway, user)).isEqualTo("refreshed-access");
        assertThat(store.lastRefreshLeaseSeconds).isEqualTo(60);
        assertThat(store.observedCalls).hasValueGreaterThanOrEqualTo(4);
        assertThat(store.calledOnRequestThread).isFalse();
        store.observedRequestThread = null;
        assertThat(form.get()).containsEntry("grant_type", "refresh_token").containsEntry("refresh_token", "refresh-1");
        GatewayOAuthToken persisted = store.findToken("g1", "user-1").orElseThrow();
        assertThat(persisted.refreshToken()).isEqualTo("refresh-1");
        assertThat(persisted.scopes()).containsExactly("read");
        assertThat(persisted.expiresAt()).isGreaterThan(now + 3000);
    }

    @Test
    void authorizationCodeFallsBackOnlyWhileTokenIsValidWhenLeaseStoreFails() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "old-access", "refresh", "Bearer", now + 2, List.of(), now, now)));
        store.failRefreshLease = true;
        var provider = provider(1024 * 1024, 0, store);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gateway, user)).isEqualTo("old-access");
        Thread.sleep(2_100);
        assertThatThrownBy(() -> provider.accessToken(gateway, user)).hasMessageContaining("store unavailable");
    }

    @Test
    void authorizationCodeUsesAisixRefreshErrorClassification() throws Exception {
        var error = new AtomicReference<>("temporarily_unavailable");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> json(exchange, 400, "{\"error\":\"" + error.get() + "\"}"));
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        for (String code : List.of("temporarily_unavailable", "invalid_token", "unauthorized_client")) {
            error.set(code);
            var store = new InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            store.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "access", "refresh", "Bearer", now + 30, List.of(), now, now)));
            var provider = provider(1024 * 1024, 0, store);
            if ("temporarily_unavailable".equals(code)) {
                assertThat(provider.accessToken(gateway, principal)).isEqualTo("access");
                assertThat(store.findToken("g1", "user-1")).isPresent();
            } else {
                assertThatThrownBy(() -> provider.accessToken(gateway, principal))
                        .hasMessageContaining("authorization is required");
                assertThat(store.findToken("g1", "user-1")).isEmpty();
            }
        }
    }

    @Test
    void refreshCleanupFailurePreservesOutcome() throws Exception {
        var tokenCalls = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenCalls.incrementAndGet();
            json(exchange, 400, "{\"error\":\"temporarily_unavailable\"}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        long now = Instant.now().getEpochSecond();
        // A still-valid token is returned even though the refresh and its cleanup both fail.
        var valid = new InMemoryOAuthStore();
        valid.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "prior-access", "refresh", "Bearer", now + 30, List.of(), now, now)));
        valid.beforeReleaseRefreshLease = () -> {
            throw new IllegalStateException("cleanup unavailable");
        };
        assertThat(cleanupProvider(valid).accessToken(gateway, principal)).isEqualTo("prior-access");
        assertThat(tokenCalls).hasValue(1);
        assertThat(valid.releaseRefreshLeaseCalls).hasValue(1);
        assertThat(valid.findToken("g1", "user-1")).isPresent();

        // An expired token has nothing to fall back to, so the refresh failure must reach the caller.
        var expired = new InMemoryOAuthStore();
        expired.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "stale-access", "refresh", "Bearer", now - 60, List.of(), now, now)));
        expired.beforeReleaseRefreshLease = () -> {
            throw new IllegalStateException("cleanup unavailable");
        };
        assertThatThrownBy(() -> cleanupProvider(expired).accessToken(gateway, principal))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("OAuth token refresh failed with HTTP 400");
        assertThat(tokenCalls).hasValue(2);
        assertThat(expired.releaseRefreshLeaseCalls).hasValue(1);
        assertThat(expired.findToken("g1", "user-1")).isPresent();
    }

    @Test
    void proactiveRefreshTransportFailureUsesOnlyTheStillValidToken() throws Exception {
        var attempts = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "access", "refresh", "Bearer", now + 30, List.of(), now, now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gateway, principal)).isEqualTo("access");
        assertThat(store.findToken("g1", "user-1")).isPresent();
        assertThat(attempts).hasValue(1);
    }

    @Test
    void authorizationFenceIoFailureIsNeverTreatedAsRefreshTransportFailure() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "access", "refresh", "Bearer", now + 30, List.of(), now, now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var denial = new IOException("authorization fence denied");
        assertThatThrownBy(() -> provider.resolveAccessToken(gateway, principal, null, () -> {
                    if (Thread.currentThread().getName().equals("clever-oauth-refresh")) throw denial;
                }))
                .isSameAs(denial);
    }

    @Test
    void discardedRejectedUserTokenCannotBeRepopulatedDuringDeletion() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "rejected", "refresh", "Bearer", now + 300, List.of(), now, now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gateway, principal)).isEqualTo("rejected");
        store.beforeDeleteTokenIfAccessToken(() -> {
            try {
                assertThat(provider.accessToken(gateway, principal)).isEqualTo("rejected");
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
        try (var credential = provider.resolveAccessToken(gateway, principal, null, null)) {
            provider.discardRejectedUserToken(gateway, principal, credential);
        }
        assertThat(store.findToken("g1", "user-1")).isEmpty();
        assertThatThrownBy(() -> provider.accessToken(gateway, principal))
                .hasMessageContaining("authorization is required");
    }

    @Test
    void delayedUnauthorizedCannotRefreshOrDeleteSameTokenSuccessor() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        var token = bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "same-token", "refresh-a", "Bearer", now + 300, List.of(), now, now));
        store.saveToken(token);
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var rejected = provider.resolveAccessToken(gateway, principal, null, null)) {
            store.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same-token", "refresh-b", "Bearer", now + 300, List.of(), now, now)));
            provider.discardRejectedUserToken(gateway, principal, rejected);
            assertThat(store.findToken("g1", "user-1"))
                    .get()
                    .extracting(GatewayOAuthToken::refreshToken)
                    .isEqualTo("refresh-b");
            try (var retry = provider.resolveUserAfterUnauthorized(gateway, principal, rejected, null)) {
                assertThat(retry.accessToken()).isEqualTo("same-token");
                assertThat(retry.userToken().storageRevision())
                        .isNotEqualTo(rejected.userToken().storageRevision());
            }
            assertThat(store.refreshLeaseAttempts).hasValue(0);
        }
    }

    @Test
    void unauthorizedRetryRefusesUnknownSuccessorRevisionBeforeAndAfterRefreshClaim() throws Exception {
        var tokenRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"unexpected\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        for (String stage : List.of("initial", "claimed", "peer")) {
            for (String successorIssuer : List.of("https://issuer-a.example", "https://issuer-b.example")) {
                var oauth = authorizationCodeConfig(port).put("issuer", "https://issuer-a.example");
                var gateway = gateway("http://localhost:" + port + "/mcp", oauth);
                long now = Instant.now().getEpochSecond();
                var durable = new InMemoryOAuthStore();
                durable.saveToken(bound(
                        gateway,
                        new GatewayOAuthToken(
                                "g1",
                                "user-1",
                                "https://issuer-a.example",
                                "same-token",
                                "old-refresh",
                                "Bearer",
                                now + 3600,
                                List.of(),
                                now,
                                now)));
                var successor = bound(
                        gateway,
                        new GatewayOAuthToken(
                                "g1",
                                "user-1",
                                successorIssuer,
                                "same-token",
                                "new-refresh",
                                "Bearer",
                                now + 3600,
                                List.of(),
                                now,
                                now));
                var stripRevision = new java.util.concurrent.atomic.AtomicBoolean();
                var deletes = new AtomicInteger();
                GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] {GatewayOAuthStore.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("deleteTokenIfCurrent")
                                    || method.getName().equals("deleteTokenIfRefreshLease")) deletes.incrementAndGet();
                            try {
                                if (stage.equals("peer") && method.getName().equals("tryAcquireRefreshLease")) {
                                    durable.saveToken(successor);
                                    stripRevision.set(true);
                                    return false;
                                }
                                Object result = method.invoke(durable, args);
                                if (stage.equals("claimed")
                                        && method.getName().equals("tryAcquireRefreshLease")
                                        && Boolean.TRUE.equals(result)) {
                                    durable.saveToken(successor);
                                    stripRevision.set(true);
                                }
                                if (stripRevision.get() && method.getName().equals("findToken")) {
                                    @SuppressWarnings("unchecked")
                                    var token = (Optional<GatewayOAuthToken>) result;
                                    return token.map(t -> new GatewayOAuthToken(
                                            t.gatewayId(),
                                            t.userId(),
                                            t.issuer(),
                                            t.accessToken(),
                                            t.refreshToken(),
                                            t.tokenType(),
                                            t.expiresAt(),
                                            t.scopes(),
                                            t.createdAt(),
                                            t.updatedAt(),
                                            t.endpointBinding(),
                                            " \t"));
                                }
                                return result;
                            } catch (java.lang.reflect.InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
                var provider = provider(1024 * 1024, 0, store);
                var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
                try (var rejected = provider.resolveAccessToken(gateway, principal, null, null)) {
                    if (stage.equals("initial")) {
                        durable.saveToken(successor);
                        stripRevision.set(true);
                    }
                    assertThatThrownBy(() -> provider.resolveUserAfterUnauthorized(gateway, principal, rejected, null))
                            .isInstanceOf(McpServiceException.class)
                            .hasMessageContaining("revision is unavailable");
                    var persisted = durable.findToken("g1", "user-1").orElseThrow();
                    assertThat(persisted.issuer()).isEqualTo(successorIssuer);
                    assertThat(persisted.refreshToken()).isEqualTo("new-refresh");
                    assertThat(persisted.storageRevision()).isNotBlank();
                    assertThat(deletes).hasValue(0);
                    assertThat(tokenRequests).hasValue(0);
                }
            }
        }
    }

    @Test
    void unauthorizedRetryPinsTheSelectedRevisionAfterAnotherSameTokenAuthorization() throws Exception {
        for (boolean blankRevision : List.of(false, true)) {
            var oauth = authorizationCodeConfig(12345).put("issuer", "https://issuer-a.example");
            var gateway = gateway("http://localhost:12345/mcp", oauth);
            long now = Instant.now().getEpochSecond();
            var durable = new InMemoryOAuthStore();
            var mask = new java.util.concurrent.atomic.AtomicBoolean();
            GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(durable, args);
                            if (mask.get() && method.getName().equals("findToken")) {
                                @SuppressWarnings("unchecked")
                                var token = (Optional<GatewayOAuthToken>) result;
                                return token.map(t -> new GatewayOAuthToken(
                                        t.gatewayId(),
                                        t.userId(),
                                        t.issuer(),
                                        t.accessToken(),
                                        t.refreshToken(),
                                        t.tokenType(),
                                        t.expiresAt(),
                                        t.scopes(),
                                        t.createdAt(),
                                        t.updatedAt(),
                                        t.endpointBinding(),
                                        " "));
                            }
                            return result;
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            durable.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1",
                            "user-1",
                            "https://issuer-a.example",
                            "same-token",
                            "refresh-a",
                            "Bearer",
                            now + 3600,
                            List.of(),
                            now,
                            now)));
            var provider = provider(1024 * 1024, 0, store);
            var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            try (var rejected = provider.resolveAccessToken(gateway, principal, null, null)) {
                durable.saveToken(bound(
                        gateway,
                        new GatewayOAuthToken(
                                "g1",
                                "user-1",
                                "https://issuer-a.example",
                                "same-token",
                                "refresh-b",
                                "Bearer",
                                now + 3600,
                                List.of(),
                                now,
                                now)));
                var checks = new AtomicInteger();
                assertThatThrownBy(() -> provider.resolveUserAfterUnauthorized(gateway, principal, rejected, () -> {
                            if (checks.incrementAndGet() == 2) {
                                durable.saveToken(bound(
                                        gateway,
                                        new GatewayOAuthToken(
                                                "g1",
                                                "user-1",
                                                "https://issuer-a.example",
                                                "same-token",
                                                "refresh-c",
                                                "Bearer",
                                                now + 3600,
                                                List.of(),
                                                now,
                                                now)));
                                mask.set(blankRevision);
                                provider.discardRejectedUserToken(gateway, principal, rejected);
                            }
                        }))
                        .isInstanceOf(McpServiceException.class);
                assertThat(checks).hasValue(2);
                var surviving = durable.findToken("g1", "user-1").orElseThrow();
                assertThat(surviving.refreshToken()).isEqualTo("refresh-c");
                assertThat(surviving.storageRevision()).isNotBlank();
                assertThat(durable.refreshLeaseAttempts).hasValue(0);
            }
        }
    }

    @Test
    void snapshot401QueuesForcedRefreshBehindAnActiveProactiveRefresh() throws Exception {
        var firstEntered = new java.util.concurrent.CountDownLatch(1);
        var releaseFirst = new java.util.concurrent.CountDownLatch(1);
        var secondEntered = new java.util.concurrent.CountDownLatch(1);
        var attempts = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            if (attempts.incrementAndGet() == 1) {
                firstEntered.countDown();
                try {
                    if (!releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        exchange.close();
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    exchange.close();
                    return;
                }
                json(exchange, 500, "{\"error\":\"unavailable\"}");
            } else {
                secondEntered.countDown();
                json(exchange, 200, "{\"access_token\":\"fresh\",\"expires_in\":3600}");
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now + 120, List.of(), now, now)));
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                durable,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180))) {
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            GatewayOAuthTokenProvider.ResolvedAccessToken selected = null;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (selected == null) {
                try {
                    selected = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {});
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            var rejected = selected;
            try (rejected) {
                assertThat(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                provider.markDataPlaneRejectedUserToken(rejected);
                assertThatThrownBy(
                                () -> provider.resolveDataPlaneUserAfterUnauthorized(gateway, user, rejected, () -> {}))
                        .isInstanceOf(McpServiceException.class);
                releaseFirst.countDown();
                assertThat(secondEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .as("the 401 must schedule a forced refresh after the running proactive refresh")
                        .isTrue();
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!durable.findToken("g1", "user-1")
                        .orElseThrow()
                        .accessToken()
                        .equals("fresh")) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            } finally {
                releaseFirst.countDown();
            }
        }
    }

    @Test
    void snapshotRefreshWithDiscoveredClientDoesNotWaitForRegisteredClientJdbc() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer
                                + "/authorize\",\"token_endpoint\":\"" + issuer
                                + "/token\",\"code_challenge_methods_supported\":[\"S256\"],"
                                + "\"token_endpoint_auth_methods_supported\":[\"client_secret_basic\"]}"));
        server.createContext(
                "/token", exchange -> json(exchange, 200, "{\"access_token\":\"new\",\"expires_in\":3600}"));
        server.start();
        var config = authorizationCodeConfig(port).put("issuer", issuer);
        config.remove("client_id");
        config.remove("client_secret");
        var gateway = gateway(issuer + "/mcp", config);
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", issuer, "old", "refresh", "Bearer", now + 120, List.of(), now, now)));
        durable.saveRegisteredClient(registeredClient(issuer, "client", now));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findRegisteredClient")) {
                        entered.countDown();
                        if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            throw new IllegalStateException("registered client read timed out");
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        try (var provider = new GatewayOAuthTokenProvider(
                        ApacheHttpTestClients.bounded(),
                        Duration.ofSeconds(5),
                        64 * 1024,
                        0,
                        new UpstreamTargetPolicy(Set.of("localhost"), false),
                        store,
                        Duration.ofSeconds(300),
                        Duration.ofSeconds(180));
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var request = executor.submit(() -> {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        return credential.accessToken();
                    } catch (McpServiceException pending) {
                        if (System.nanoTime() - deadline >= 0) throw pending;
                        Thread.sleep(10);
                    }
                }
            });
            try {
                assertThat(request.get(2, java.util.concurrent.TimeUnit.SECONDS))
                        .isEqualTo("old");
                assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void snapshotUnknownRevisionIsNotDispatchedAndRecoversAfterAnAuthoritativeReload() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "same", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        var hideRevision = new java.util.concurrent.atomic.AtomicBoolean(true);
        var deletes = new AtomicInteger();
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("deleteToken")) deletes.incrementAndGet();
                    try {
                        Object result = method.invoke(durable, args);
                        if (method.getName().equals("findToken") && hideRevision.get()) {
                            @SuppressWarnings("unchecked")
                            var value = (Optional<GatewayOAuthToken>) result;
                            return value.map(token -> new GatewayOAuthToken(
                                    token.gatewayId(),
                                    token.userId(),
                                    token.issuer(),
                                    token.accessToken(),
                                    token.refreshToken(),
                                    token.tokenType(),
                                    token.expiresAt(),
                                    token.scopes(),
                                    token.createdAt(),
                                    token.updatedAt(),
                                    token.endpointBinding(),
                                    null));
                        }
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60))) {
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    throw new AssertionError("unversioned credential must not be admitted");
                } catch (McpServiceException pending) {
                    if (pending.getMessage().contains("revision is unavailable")) break;
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            hideRevision.set(false);
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var recovered = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    assertThat(recovered.userToken().storageRevision()).isNotBlank();
                    assertThat(recovered.accessToken()).isEqualTo("same");
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(deletes).hasValue(0);
        }
    }

    @Test
    void snapshotUserExchangeRejectsUnknownRevisionBeforeExchangeAndRecovers() throws Exception {
        var exchanges = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            exchanges.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"exchanged\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var oauth = tokenExchangeConfig(port);
        oauth.put("subject_token_source", "user_oauth_token");
        var gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "same", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        var hideRevision = new java.util.concurrent.atomic.AtomicBoolean(true);
        var deletes = new AtomicInteger();
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("deleteToken")) deletes.incrementAndGet();
                    try {
                        Object result = method.invoke(durable, args);
                        if (method.getName().equals("findToken") && hideRevision.get()) {
                            @SuppressWarnings("unchecked")
                            var value = (Optional<GatewayOAuthToken>) result;
                            return value.map(token -> new GatewayOAuthToken(
                                    token.gatewayId(),
                                    token.userId(),
                                    token.issuer(),
                                    token.accessToken(),
                                    token.refreshToken(),
                                    token.tokenType(),
                                    token.expiresAt(),
                                    token.scopes(),
                                    token.createdAt(),
                                    token.updatedAt(),
                                    token.endpointBinding(),
                                    null));
                        }
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60))) {
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    throw new AssertionError("unversioned credential must not be admitted");
                } catch (McpServiceException pending) {
                    if (pending.getMessage().contains("revision is unavailable")) break;
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(exchanges).hasValue(0);
            hideRevision.set(false);
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var recovered = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    recovered.check();
                    assertThat(recovered.accessToken()).isEqualTo("exchanged");
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(exchanges).hasValue(1);
            assertThat(deletes).hasValue(0);
        }
    }

    @Test
    void snapshotUserExchangeRejectsMissingAndExpiredSubjectsWithoutExchange() throws Exception {
        var exchanges = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            exchanges.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"unexpected\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var config = tokenExchangeConfig(port);
        config.put("subject_token_source", "user_oauth_token");
        var gateway = gateway("http://localhost:" + port + "/mcp", config);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        for (boolean expired : List.of(false, true)) {
            var store = new InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            if (expired)
                store.saveToken(bound(
                        gateway,
                        new GatewayOAuthToken(
                                "g1", "user-1", "expired", "refresh", "Bearer", now - 1, List.of(), now, now)));
            try (var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    new UpstreamTargetPolicy(Set.of("localhost"), false),
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60))) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        throw new AssertionError("missing or expired subject must not be admitted");
                    } catch (McpServiceException pending) {
                        if (pending.getMessage().contains("current user OAuth access token")) break;
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
            }
        }
        assertThat(exchanges).hasValue(0);
    }

    @Test
    void snapshotUserExchangeFencesRejectedRevisionAndDoesNotReuseSameTokenSuccessor() throws Exception {
        var exchanges = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            int n = exchanges.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"exchange-" + n + "\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        String url = "http://localhost:" + port + "/mcp";
        var authGateway = gateway(url, authorizationCodeConfig(port));
        var config = tokenExchangeConfig(port);
        config.put("subject_token_source", "user_oauth_token");
        var exchangeGateway = gateway(url, config);
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        var token = bound(
                authGateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "same-subject", "refresh", "Bearer", now + 3600, List.of(), now, now));
        durable.saveToken(token);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                durable,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60))) {
            GatewayOAuthTokenProvider.ResolvedAccessToken authorization = null;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (authorization == null) {
                try {
                    authorization = provider.resolveDataPlaneAccessToken(authGateway, user, null, () -> {});
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            try (var heldAuthorization = authorization;
                    var firstExchange = provider.resolveDataPlaneAccessToken(exchangeGateway, user, null, () -> {})) {
                assertThat(firstExchange.accessToken()).isEqualTo("exchange-1");
                // A concurrent callback may publish identical subject bytes with a new durable revision.
                durable.saveToken(token);
                provider.markDataPlaneRejectedUserToken(heldAuthorization);
                assertThatThrownBy(firstExchange::check).isInstanceOf(McpServiceException.class);
                GatewayOAuthTokenProvider.ResolvedAccessToken successor = null;
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
                while (successor == null) {
                    try {
                        successor = provider.resolveDataPlaneAccessToken(exchangeGateway, user, null, () -> {});
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                try (var accepted = successor) {
                    accepted.check();
                    assertThat(accepted.accessToken()).isEqualTo("exchange-2");
                }
                assertThat(exchanges).hasValue(2);
            }
        }
    }

    @Test
    void sameRevisionDataPlaneTokensShareUntilTheirLastOwnerCloses() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "shared", null, "Bearer", now + 3600, List.of(), now, now)));
        try (var provider = provider(64 * 1024, 0, store)) {
            assertThat(provider.accessToken(gateway, user)).isEqualTo("shared");
            Object shared;
            try (var held = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                held.check();
                shared = held.rejectedUser();
                var peer = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {});
                try (peer) {
                    peer.check();
                    assertThat(shared).isNotNull().isSameAs(peer.rejectedUser());
                }
                // A second close must not release the remaining owner's state.
                peer.close();
                held.check();
                try (var next = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    next.check();
                    assertThat(shared).isSameAs(next.rejectedUser());
                }
            }
            try (var later = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                later.check();
                assertThat((Object) later.rejectedUser()).isNotNull().isNotSameAs(shared);
            }
            assertThat(store.refreshLeaseAttempts).hasValue(0);
        }
    }

    @Test
    void rejectedDataPlaneTokenStaysBlockedWhenBackgroundDeletionFails() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "rejected", null, "Bearer", now + 3600, List.of(), now, now)));
        var original = store.findToken("g1", "user-1").orElseThrow();
        var deletion = new CompletableFuture<Thread>();
        store.beforeDeleteTokenIfAccessToken(new Runnable() {
            @Override
            public void run() {
                // A maintenance retry sees the same outage until the provider closes.
                store.beforeDeleteTokenIfAccessToken(this);
                deletion.complete(Thread.currentThread());
                throw new IllegalStateException("Credential store unavailable");
            }
        });
        try (var provider = provider(64 * 1024, 0, store)) {
            assertThat(provider.accessToken(gateway, user)).isEqualTo("rejected");
            try (var held = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {});
                    var peer = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                held.check();
                peer.check();
                provider.discardDataPlaneRejectedUserToken(held);
                assertThatThrownBy(peer::check)
                        .isInstanceOfSatisfying(McpServiceException.class, denial -> assertThat(denial.code())
                                .isEqualTo(-32001))
                        .hasMessageContaining("rejected");
                var worker = deletion.get(5, TimeUnit.SECONDS);
                assertThat(worker).isNotSameAs(Thread.currentThread());
                assertThat(worker.join(Duration.ofSeconds(5))).isTrue();
                assertThatThrownBy(held::check)
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("rejected");
            }
            assertThat(store.findToken("g1", "user-1")).contains(original);
            assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {}))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("rejected");
            assertThat(store.refreshLeaseAttempts).hasValue(0);
        }
    }

    @Test
    void snapshotRejectedRevisionDoesNotBlockAnotherUserAndIsReclaimedAfterRecovery() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        for (String id : List.of("isolation-a", "isolation-b")) {
            durable.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", id, "token-" + id, "refresh", "Bearer", now + 3600, List.of(), now, now)));
        }
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                durable,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60))) {
            var a = new Principal("isolation-a", CredentialType.SESSION, Set.of(), Set.of(), false);
            var b = new Principal("isolation-b", CredentialType.SESSION, Set.of(), Set.of(), false);
            GatewayOAuthTokenProvider.ResolvedAccessToken first = null;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (first == null) {
                try {
                    first = provider.resolveDataPlaneAccessToken(gateway, a, null, () -> {});
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            var field = GatewayOAuthTokenProvider.class.getDeclaredField("rejectedUserTokens");
            field.setAccessible(true);
            var states = (Map<?, ?>) field.get(provider);
            var reloadField = GatewayOAuthTokenProvider.class.getDeclaredField("rejectedReloadSlots");
            var refreshField = GatewayOAuthTokenProvider.class.getDeclaredField("snapshotRefreshSlots");
            reloadField.setAccessible(true);
            refreshField.setAccessible(true);
            var reload = (java.util.concurrent.Semaphore) reloadField.get(provider);
            var refresh = (java.util.concurrent.Semaphore) refreshField.get(provider);
            int reloadPermits = reload.drainPermits();
            int refreshPermits = refresh.drainPermits();
            try {
                try (var held = first) {
                    provider.markDataPlaneRejectedUserToken(held);
                    assertThatThrownBy(held::check).isInstanceOf(McpServiceException.class);
                }
                assertThat(states).hasSize(1);
                assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gateway, a, null, () -> {}))
                        .isInstanceOf(McpServiceException.class);
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var other = provider.resolveDataPlaneAccessToken(gateway, b, null, () -> {})) {
                        assertThat(other.accessToken()).isEqualTo("token-isolation-b");
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                assertThat(states).as("healthy request state is released").hasSize(1);
            } finally {
                reload.release(reloadPermits);
                refresh.release(refreshPermits);
            }
            durable.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "isolation-a", "new", "refresh", "Bearer", now + 3600, List.of(), now, now)));
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!states.isEmpty()) {
                provider.maintain();
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var recovered = provider.resolveDataPlaneAccessToken(gateway, a, null, () -> {})) {
                    assertThat(recovered.accessToken()).isEqualTo("new");
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(states).isEmpty();
        }
    }

    @Test
    void invalidGrantFencesAlreadySelectedCredentialsBeforeStorageDeletion() throws Exception {
        var reply = new CountDownLatch(1);
        var deleting = new CountDownLatch(1);
        var allowDelete = new CountDownLatch(1);
        var deleted = new CompletableFuture<Boolean>();
        var refreshes = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            refreshes.incrementAndGet();
            try {
                if (reply.await(5, TimeUnit.SECONDS)) json(exchange, 400, "{\"error\":\"invalid_grant\"}");
                else exchange.close();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "near-expiry", "refresh", "Bearer", now + 120, List.of(), now, now)));
        var original = durable.findToken("g1", "user-1").orElseThrow();
        // Keep the old row visible while the refresh worker has recorded the denial. Maintenance
        // must not remove the row through its separate conditional delete during this interval.
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteTokenIfCurrent") && !deleted.isDone()) return false;
                    if (method.getName().equals("deleteTokenIfRefreshLease")) {
                        deleting.countDown();
                        if (!allowDelete.await(5, TimeUnit.SECONDS))
                            throw new AssertionError("Timed out waiting for dispatch checks");
                        boolean removed = durable.deleteTokenIfRefreshLease(
                                (String) args[0], (String) args[1], (String) args[2], (long) args[3]);
                        deleted.complete(removed);
                        return removed;
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        try (var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180))) {
            // The stored-consent read warms and pins the same revision without starting a refresh.
            try (var diagnostic = provider.readStoredAuthorizationCodeToken(gateway, user);
                    var dispatch = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                assertThat(dispatch.accessToken()).isEqualTo(original.accessToken());
                diagnostic.check();
                dispatch.check();
                reply.countDown();
                assertThat(deleting.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(durable.findToken("g1", "user-1")).contains(original);
                for (var held : List.of(diagnostic, dispatch)) {
                    assertThatThrownBy(held::check)
                            .isInstanceOfSatisfying(McpServiceException.class, denial -> assertThat(denial.code())
                                    .isEqualTo(-32001))
                            .hasMessage("OAuth credential was rejected; reauthorization is required");
                }
                assertThat(refreshes).hasValue(1);
            } finally {
                reply.countDown();
                allowDelete.countDown();
            }
            assertThat(deleted.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(durable.findToken("g1", "user-1")).isEmpty();
        }
    }

    @Test
    void rejectedCapacityRecoversWithoutRequestsFromTheRejectedUser() throws Exception {
        var tokenRequests = new AtomicInteger();
        var databaseDown = new java.util.concurrent.atomic.AtomicBoolean();
        var deletionDown = new java.util.concurrent.atomic.AtomicBoolean(true);
        var deleteAttempted = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            int attempt = tokenRequests.incrementAndGet();
            if (attempt == 1) {
                databaseDown.set(true);
                json(exchange, 400, "{\"error\":\"invalid_grant\"}");
            } else {
                json(exchange, 200, "{\"access_token\":\"new-user-b\",\"expires_in\":3600}");
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        long now = Instant.now().getEpochSecond();
        var durable = new InMemoryOAuthStore();
        for (String user : List.of("user-a", "user-b")) {
            durable.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", user, "old-" + user, "refresh-" + user, "Bearer", now + 120, List.of(), now, now)));
        }
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if ((databaseDown.get() && method.getName().equals("findToken"))
                            || (deletionDown.get()
                                    && (method.getName().equals("deleteTokenIfRefreshLease")
                                            || method.getName().equals("deleteTokenIfCurrent")))) {
                        if (method.getName().equals("deleteTokenIfRefreshLease")) deleteAttempted.countDown();
                        throw new java.sql.SQLTransientConnectionException("database unavailable", "08006");
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                policy,
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180),
                Duration.ofSeconds(300),
                1);
        var userA = new Principal("user-a", CredentialType.SESSION, Set.of(), Set.of(), false);
        var userB = new Principal("user-b", CredentialType.SESSION, Set.of(), Set.of(), false);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (deleteAttempted.getCount() != 0) {
            try (var ignored = provider.resolveDataPlaneAccessToken(gateway, userA, null, () -> {})) {
                // The existing unexpired token may be returned before invalid_grant is observed.
            } catch (McpServiceException pending) {
                assertThat(pending.code()).isEqualTo(-32001);
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
        databaseDown.set(false);
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (true) {
            try (var token = provider.resolveDataPlaneAccessToken(gateway, userB, null, () -> {})) {
                assertThat(token.accessToken()).isEqualTo("old-user-b");
                break;
            } catch (McpServiceException pending) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
        }
        Thread.sleep(1_200);
        assertThat(tokenRequests).hasValue(1); // The single denial slot is still occupied by user A.
        deletionDown.set(false);
        // No further user A request: periodic maintenance must retry the failed conditional deletion.
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (tokenRequests.get() < 2) {
            try (var ignored = provider.resolveDataPlaneAccessToken(gateway, userB, null, () -> {})) {
                // Only refresh preparation is exercised; no MCP request is retried.
            } catch (McpServiceException pending) {
                assertThat(pending.code()).isEqualTo(-32001);
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(30);
        }
        assertThat(durable.findToken("g1", "user-a")).isEmpty();
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!durable.findToken("g1", "user-b").orElseThrow().accessToken().equals("new-user-b")) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    @Test
    void snapshotRefreshFastFailureIsCooledDownAndLaterRecovers() throws Exception {
        var tokenRequests = new AtomicInteger();
        var released = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            if (tokenRequests.incrementAndGet() == 1) json(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
            else json(exchange, 200, "{\"access_token\":\"refreshed\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        long now = Instant.now().getEpochSecond();
        var durable = new InMemoryOAuthStore();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now + 120, List.of(), now, now)));
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(durable, args);
                        if (method.getName().equals("releaseRefreshLease")) released.countDown();
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                policy,
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (released.getCount() > 0) {
            try (var ignored = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                // Only credential preparation; no MCP dispatch occurs.
            } catch (McpServiceException pending) {
                assertThat(pending.code()).isEqualTo(-32001);
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
        for (int i = 0; i < 100; i++) {
            try (var token = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                assertThat(token.accessToken()).isEqualTo("old");
            }
        }
        assertThat(tokenRequests).hasValue(1);
        Thread.sleep(1_100);
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (tokenRequests.get() < 2) {
            try (var ignored = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                // A later request can restart refresh after the cooldown.
            } catch (McpServiceException pending) {
                assertThat(pending.code()).isEqualTo(-32001);
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
        deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!durable.findToken("g1", "user-1").orElseThrow().accessToken().equals("refreshed")) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
        assertThat(tokenRequests).hasValue(2);
    }

    @Test
    void noRefreshCredentialDoesNotConsumeCapacityAndIdleCooldownIsReclaimed() throws Exception {
        var tokenRequests = new AtomicInteger();
        var firstEntered = new java.util.concurrent.CountDownLatch(1);
        var firstRelease = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            int number = tokenRequests.incrementAndGet();
            if (number == 1) {
                firstEntered.countDown();
                try {
                    if (!firstRelease.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("test timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
                json(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
            } else {
                json(exchange, 200, "{\"access_token\":\"refreshed-c\",\"expires_in\":3600}");
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        for (String user : List.of("user-a", "user-b", "user-c")) {
            durable.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1",
                            user,
                            "old-" + user,
                            user.equals("user-a") ? null : "refresh-" + user,
                            "Bearer",
                            now + 120,
                            List.of(),
                            now,
                            now)));
        }
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                policy,
                durable,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180),
                Duration.ofSeconds(300),
                10,
                1);
        var a = new Principal("user-a", CredentialType.SESSION, Set.of(), Set.of(), false);
        var b = new Principal("user-b", CredentialType.SESSION, Set.of(), Set.of(), false);
        var c = new Principal("user-c", CredentialType.SESSION, Set.of(), Set.of(), false);
        try {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            for (Principal principal : List.of(a, b, c)) {
                while (true) {
                    try (var token = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                        assertThat(token.accessToken()).startsWith("old-");
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
            }
            assertThat(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    .isTrue();
            assertThat(tokenRequests).hasValue(1);
            for (int i = 0; i < 100; i++) {
                try (var ignored = provider.resolveDataPlaneAccessToken(gateway, a, null, () -> {})) {}
            }
            long started = System.nanoTime();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var calls = new java.util.ArrayList<Future<String>>();
                for (int i = 0; i < 100; i++) {
                    calls.add(executor.submit(() -> {
                        try (var token = provider.resolveDataPlaneAccessToken(gateway, c, null, () -> {})) {
                            token.check();
                            return token.accessToken();
                        }
                    }));
                }
                for (var call : calls)
                    assertThat(call.get(2, java.util.concurrent.TimeUnit.SECONDS))
                            .isEqualTo("old-user-c");
            }
            assertThat(System.nanoTime() - started).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(2));
            assertThat(durable.refreshLeaseAttempts).hasValue(1);
            assertThat(tokenRequests).hasValue(1);
            firstRelease.countDown();
            Thread.sleep(1_200);
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
            while (tokenRequests.get() < 2) {
                try (var ignored = provider.resolveDataPlaneAccessToken(gateway, c, null, () -> {})) {
                } catch (McpServiceException pending) {
                    assertThat(pending.code()).isEqualTo(-32001);
                }
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(20);
            }
            deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (!durable.findToken("g1", "user-c")
                    .orElseThrow()
                    .accessToken()
                    .equals("refreshed-c")) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
        } finally {
            firstRelease.countDown();
        }
    }

    @Test
    void closingProviderStopsMaintenanceAndRejectsHeldCredential() throws Exception {
        var tokenRequests = new AtomicInteger();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            entered.countDown();
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                json(exchange, 200, "{\"access_token\":\"new\",\"expires_in\":3600}");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now + 120, List.of(), now, now)));
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                policy,
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try {
            GatewayOAuthTokenProvider.ResolvedAccessToken held;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    held = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {});
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            try (var credential = held) {
                assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                long started = System.nanoTime();
                provider.close();
                assertThat(System.nanoTime() - started).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(4));
                assertThatThrownBy(credential::check)
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("shutting down");
                provider.maintain();
                assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {}))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("shutting down");
                assertThat(tokenRequests).hasValue(1);
            }
        } finally {
            release.countDown();
            provider.close();
        }
    }

    @Test
    void closingWhileLeaseClaimIgnoresInterruptIsBoundedAndDoesNotDispatch() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var settled = new java.util.concurrent.CountDownLatch(1);
        var requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            json(exchange, 200, "{}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now + 120, List.of(), now, now)));
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("tryAcquireRefreshLease")) {
                        entered.countDown();
                        while (true) {
                            try {
                                release.await();
                                break;
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    } finally {
                        if (method.getName().equals("tryAcquireRefreshLease")) settled.countDown();
                    }
                });
        var policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                policy,
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(180));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try {
            GatewayOAuthTokenProvider.ResolvedAccessToken held;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    held = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {});
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            try (var credential = held) {
                assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                long started = System.nanoTime();
                provider.close();
                assertThat(System.nanoTime() - started).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(4));
                assertThatThrownBy(credential::check).hasMessageContaining("shutting down");
                release.countDown();
                assertThat(settled.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                assertThat(durable.refreshLeaseActive("g1", "user-1", now)).isTrue();
                assertThat(durable.refreshLeaseActive("g1", "user-1", now + 61)).isFalse();
                assertThat(requests).hasValue(0);
            }
        } finally {
            release.countDown();
            provider.close();
        }
    }

    @Test
    void closingWithBlockedCredentialLoadRejectsFurtherUse() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var settled = new java.util.concurrent.CountDownLatch(1);
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        durable.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", null, "Bearer", now + 3600, List.of(), now, now)));
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findToken")) {
                        entered.countDown();
                        while (true) {
                            try {
                                release.await();
                                break;
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    } finally {
                        if (method.getName().equals("findToken")) settled.countDown();
                    }
                });
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try {
            assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {}))
                    .isInstanceOf(McpServiceException.class);
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            provider.close();
            assertThat(System.nanoTime() - started).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(4));
            release.countDown();
            assertThat(settled.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {}))
                    .hasMessageContaining("shutting down");
        } finally {
            release.countDown();
            provider.close();
        }
    }

    @Test
    void closingProviderInvalidatesClientCredentialsAndTokenExchange() throws Exception {
        var requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"fresh\",\"expires_in\":3600}");
        });
        server.start();
        int port = server.getAddress().getPort();
        var provider = provider(1024 * 1024, 0);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var client = gateway("http://localhost:" + port + "/mcp", oauth("http://localhost:" + port + "/token"));
        var exchange = gateway("http://localhost:" + port + "/mcp", tokenExchangeConfig(port));
        try (var first = provider.resolveAccessToken(client, user, null, () -> {});
                var second =
                        provider.resolveAccessToken(exchange, user, "Bearer " + jwt("user-1", "signature"), () -> {})) {
            assertThat(requests).hasValue(2);
            provider.close();
            assertThatThrownBy(first::check).hasMessageContaining("shutting down");
            assertThatThrownBy(second::check).hasMessageContaining("shutting down");
            assertThatThrownBy(() -> provider.resolveAccessToken(client, user, null, () -> {}))
                    .hasMessageContaining("shutting down");
            assertThatThrownBy(() -> provider.resolveAccessToken(
                            exchange, user, "Bearer " + jwt("user-1", "signature"), () -> {}))
                    .hasMessageContaining("shutting down");
            assertThat(requests).hasValue(2);
        } finally {
            provider.close();
        }
    }

    @Test
    void unauthorizedWithoutStorageRevisionDoesNotAutomaticallyRefresh() throws Exception {
        var gateway = gateway("http://localhost:12345/mcp", authorizationCodeConfig(12345));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        var token = bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "same-token", "refresh", "Bearer", now + 300, List.of(), now, now));
        store.saveToken(token);
        var attempts = new AtomicInteger();
        var provider = provider(1024 * 1024, 0, blankRevisionStore(store, attempts));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        var rejected = new GatewayOAuthTokenProvider.ResolvedAccessToken("same-token", null, null, null, token);
        provider.discardRejectedUserToken(gateway, principal, rejected);
        assertThatThrownBy(() -> provider.resolveUserAfterUnauthorized(gateway, principal, rejected, null))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("revision is unavailable");
        assertThat(store.findToken("g1", "user-1")).isPresent();
        assertThat(attempts).hasValue(0);
        assertThat(store.refreshLeaseAttempts).hasValue(0);
    }

    @Test
    void blankRevisionCannotDeleteIssuerMismatchInCustomStore() throws Exception {
        ObjectNode oauth = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-a.example");
        var gateway = gateway("https://resource.example/mcp", oauth);
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-b.example",
                        "same-token",
                        "refresh",
                        "Bearer",
                        now + 300,
                        List.of(),
                        now,
                        now)));
        var attempts = new AtomicInteger();
        var provider = provider(1024 * 1024, 0, blankRevisionStore(store, attempts));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThatThrownBy(() -> provider.accessToken(gateway, principal))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        assertThat(attempts).hasValue(0);
        assertThat(store.findToken("g1", "user-1")).isPresent();
    }

    @Test
    void blankRevisionCannotDeleteChallengeCredentialInCustomStore() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String root = "http://localhost:" + port;
        String resource = root + "/mcp";
        String metadata = root + "/resource-metadata";
        server.createContext(
                "/resource-metadata",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + root + "/new-as\"]}"));
        server.start();
        GatewayRecord gateway = gateway(resource, authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "same-token", "refresh", "Bearer", now + 300, List.of(), now, now)));
        var attempts = new AtomicInteger();
        var provider = provider(1024 * 1024, 0, blankRevisionStore(store, attempts));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        HttpHeaders headers = HttpHeaders.of(
                Map.of(
                        "WWW-Authenticate",
                        List.of("Bearer error=\"invalid_token\", resource_metadata=\"" + metadata + "\"")),
                (a, b) -> true);
        try (var credential = provider.resolveAccessToken(gateway, principal, null, null)) {
            assertThat(credential.userToken().storageRevision()).isNull();
            assertThatThrownBy(
                            () -> provider.handleUnauthorizedChallenge(gateway, principal, headers, credential, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("authorization is required");
        }
        assertThat(attempts).hasValue(0);
        assertThat(store.findToken("g1", "user-1")).isPresent();
    }

    @Test
    void delayedUnauthorizedDoesNotDeleteSuccessorBoundToDifferentIssuer() throws Exception {
        ObjectNode oauth = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-a.example");
        var gateway = gateway("https://resource.example/mcp", oauth);
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-a.example",
                        "same-token",
                        "refresh-a",
                        "Bearer",
                        now + 300,
                        List.of(),
                        now,
                        now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var rejected = provider.resolveAccessToken(gateway, principal, null, null)) {
            store.saveToken(bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1",
                            "user-1",
                            "https://issuer-b.example",
                            "same-token",
                            "refresh-b",
                            "Bearer",
                            now + 300,
                            List.of(),
                            now,
                            now)));
            assertThatThrownBy(() -> provider.resolveUserAfterUnauthorized(gateway, principal, rejected, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("authorization is required");
            assertThat(store.findToken("g1", "user-1"))
                    .get()
                    .extracting(GatewayOAuthToken::issuer)
                    .isEqualTo("https://issuer-b.example");
            assertThat(store.refreshLeaseAttempts).hasValue(0);
        }
    }

    @Test
    void cancellingCallerDoesNotLoseAnInFlightRotatedRefreshToken() throws Exception {
        var arrived = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            arrived.countDown();
            try {
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("test timeout");
                json(
                        exchange,
                        200,
                        "{\"access_token\":\"rotated-access\",\"refresh_token\":\"rotated-refresh\",\"expires_in\":300}");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now - 1, List.of(), now, now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var caller = executor.submit(() -> provider.accessToken(gateway, principal));
            try {
                assertThat(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                caller.cancel(true);
            } finally {
                release.countDown();
            }
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && !"rotated-refresh"
                            .equals(store.findToken("g1", "user-1")
                                    .orElseThrow()
                                    .refreshToken())) Thread.sleep(20);
            assertThat(store.findToken("g1", "user-1").orElseThrow().refreshToken())
                    .isEqualTo("rotated-refresh");
        } finally {
            release.countDown();
        }
    }

    @Test
    void proactiveRefreshContinuesSavingAfterCallerFallsBackOnTimeout() throws Exception {
        var saving = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/token",
                exchange -> json(
                        exchange,
                        200,
                        "{\"access_token\":\"rotated-access\",\"refresh_token\":\"rotated-refresh\",\"expires_in\":300}"));
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now + 30, List.of(), now, now)));
        store.beforeSaveRefreshedToken = () -> {
            saving.countDown();
            try {
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("test timeout");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        };
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofMillis(800),
                1024 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60));
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var caller = executor.submit(() -> provider.accessToken(gateway, principal));
            try {
                assertThat(saving.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                assertThat(caller.get(3, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("old");
            } finally {
                release.countDown();
            }
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && !"rotated-refresh"
                            .equals(store.findToken("g1", "user-1")
                                    .orElseThrow()
                                    .refreshToken())) Thread.sleep(20);
            assertThat(store.findToken("g1", "user-1").orElseThrow().refreshToken())
                    .isEqualTo("rotated-refresh");
        } finally {
            release.countDown();
        }
    }

    @Test
    void sameUserConcurrentRefreshesShareOneLocalFlight() throws Exception {
        var arrived = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            arrived.countDown();
            try {
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("test timeout");
                json(exchange, 200, "{\"access_token\":\"new\",\"refresh_token\":\"new-refresh\",\"expires_in\":300}");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        var gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        var store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken("g1", "user-1", "old", "refresh", "Bearer", now - 1, List.of(), now, now)));
        var provider = provider(1024 * 1024, 0, store);
        var principal = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new java.util.concurrent.CountDownLatch(1);
            var tasks = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(i -> executor.submit(() -> {
                        start.await();
                        return provider.accessToken(gateway, principal);
                    }))
                    .toList();
            start.countDown();
            try {
                assertThat(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                Thread.sleep(300);
                assertThat(store.refreshLeaseAttempts).hasValue(1);
            } finally {
                release.countDown();
            }
            for (var task : tasks)
                assertThat(task.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("new");
        } finally {
            release.countDown();
        }
    }

    @Test
    void invalidGrantDeletesUserTokenAndRequiresNewAuthorization() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> json(exchange, 400, "{\"error\":\"invalid_grant\"}"));
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "old-access",
                        "bad-refresh",
                        "Bearer",
                        now - 1,
                        List.of(),
                        now - 100,
                        now - 100)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThatThrownBy(() -> provider.accessToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        assertThat(store.findToken("g1", "user-1")).isEmpty();
    }

    @Test
    void concurrentExpiredTokenRefreshIsSingleFlightAcrossSharedDurableStore() throws Exception {
        AtomicInteger refreshRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            refreshRequests.incrementAndGet();
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"single-flight\",\"refresh_token\":\"rotated\",\"expires_in\":3600}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "expired", "refresh-1", "Bearer", now - 1, List.of(), now - 100, now - 100)));
        GatewayOAuthTokenProvider first = provider(1024 * 1024, 0, store);
        GatewayOAuthTokenProvider second = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> a = executor.submit(() -> first.accessToken(gateway, user));
            Future<String> b = executor.submit(() -> second.accessToken(gateway, user));
            assertThat(a.get()).isEqualTo("single-flight");
            assertThat(b.get()).isEqualTo("single-flight");
        }
        assertThat(refreshRequests.get()).isEqualTo(1);
        assertThat(store.findToken("g1", "user-1").orElseThrow().refreshToken()).isEqualTo("rotated");
    }

    @Test
    void authorizationCodeDiscoversMetadataAndDcrRegistersClientOnce() throws Exception {
        AtomicInteger discoveryRequests = new AtomicInteger();
        AtomicInteger registrationRequests = new AtomicInteger();
        AtomicReference<JsonNode> registrationBody = new AtomicReference<>();
        AtomicReference<String> tokenAuthorization = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext("/.well-known/oauth-authorization-server", exchange -> {
            discoveryRequests.incrementAndGet();
            json(
                    exchange,
                    200,
                    "{\"issuer\":\"" + issuer + "\","
                            + "\"authorization_endpoint\":\"" + issuer + "/authorize\","
                            + "\"token_endpoint\":\"" + issuer + "/token\","
                            + "\"registration_endpoint\":\"" + issuer + "/register\","
                            + "\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],"
                            + "\"code_challenge_methods_supported\":[\"S256\"],"
                            + "\"token_endpoint_auth_methods_supported\":[\"client_secret_basic\",\"none\"]}");
        });
        server.createContext("/register", exchange -> {
            registrationRequests.incrementAndGet();
            registrationBody.set(JSON.readTree(exchange.getRequestBody()));
            json(
                    exchange,
                    201,
                    "{\"client_id\":\"dcr-client\",\"client_secret\":\"dcr-secret\","
                            + "\"token_endpoint_auth_method\":\"client_secret_basic\","
                            + "\"registration_client_uri\":\"" + issuer + "/register/dcr-client\","
                            + "\"registration_access_token\":\"registration-secret\"}");
        });
        server.createContext("/token", exchange -> {
            tokenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            json(exchange, 200, "{\"access_token\":\"dcr-user-access\",\"expires_in\":3600}");
        });
        server.start();

        ObjectNode oauth = dcrAuthorizationCodeConfig(port);
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(gateway, "user-1");
        Map<String, String> query = parseForm(start.authorizationUri().getRawQuery());
        assertThat(start.authorizationUri().getPath()).isEqualTo("/authorize");
        assertThat(query)
                .containsEntry("client_id", "dcr-client")
                .containsEntry("scope", "read write")
                .containsEntry("code_challenge_method", "S256");
        assertThat(registrationRequests.get()).isEqualTo(1);
        assertThat(registrationBody.get().path("client_name").asText()).isEqualTo("Clever (gateway)");
        assertThat(registrationBody.get().path("application_type").asText()).isEqualTo("native");
        assertThat(registrationBody.get().path("redirect_uris").get(0).asText())
                .isEqualTo("http://localhost:" + port + "/oauth/callback");
        assertThat(registrationBody.get().path("grant_types")).hasSize(2);
        assertThat(registrationBody.get().path("grant_types").get(0).asText()).isEqualTo("authorization_code");
        assertThat(registrationBody.get().path("grant_types").get(1).asText()).isEqualTo("refresh_token");
        assertThat(registrationBody.get().path("response_types").get(0).asText())
                .isEqualTo("code");
        assertThat(registrationBody.get().path("token_endpoint_auth_method").asText())
                .isEqualTo("client_secret_basic");
        assertThat(store.findRegisteredClient("g1", issuer))
                .get()
                .extracting(RegisteredOAuthClient::clientSecret)
                .isEqualTo("dcr-secret");

        GatewayOAuthState state = provider.consumeAuthorizationState(query.get("state"));
        assertThat(state.clientId()).isEqualTo("dcr-client");
        provider.completeAuthorization(gateway, state, "authorization-code");
        assertThat(tokenAuthorization.get()).isEqualTo(GatewayOAuthTokenProvider.basic("dcr-client", "dcr-secret"));

        // Re-authorizing reuses both the in-memory metadata cache and the durable registered client.
        GatewayOAuthTokenProvider.AuthorizationStart second = provider.beginAuthorization(gateway, "user-2");
        assertThat(parseForm(second.authorizationUri().getRawQuery())).containsEntry("client_id", "dcr-client");
        assertThat(discoveryRequests.get()).isEqualTo(1);
        assertThat(registrationRequests.get()).isEqualTo(1);
    }

    @Test
    void cimdIsPreferredOverDcrAndUsesPublicClientTokenAuthentication() throws Exception {
        AtomicInteger registrationRequests = new AtomicInteger();
        AtomicReference<String> tokenAuthorization = new AtomicReference<>();
        AtomicReference<Map<String, String>> tokenForm = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\","
                                + "\"client_id_metadata_document_supported\":true,"
                                + "\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],"
                                + "\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/register", exchange -> {
            registrationRequests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.createContext("/token", exchange -> {
            tokenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            tokenForm.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(exchange, 200, "{\"access_token\":\"cimd-user-access\",\"refresh_token\":\"cimd-refresh\"}");
        });
        server.start();

        ObjectNode oauth = dcrAuthorizationCodeConfig(port);
        String metadataUrl = "https://clever.example/oauth/client-metadata/g1";
        oauth.put("client_metadata_url", metadataUrl);
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(gateway, "user-1");
        Map<String, String> query = parseForm(start.authorizationUri().getRawQuery());
        assertThat(query).containsEntry("client_id", metadataUrl);
        assertThat(registrationRequests.get()).isZero();
        GatewayOAuthState state = provider.consumeAuthorizationState(query.get("state"));
        assertThat(state.clientId()).isEqualTo(metadataUrl);
        provider.completeAuthorization(gateway, state, "authorization-code");
        assertThat(tokenAuthorization.get()).isNull();
        assertThat(tokenForm.get())
                .containsEntry("client_id", metadataUrl)
                .containsEntry("grant_type", "authorization_code");
    }

    @Test
    void authorizationResponseIssuerValidationFollowsRfc9207BeforeTokenExchange() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\","
                                + "\"client_id_metadata_document_supported\":true,"
                                + "\"authorization_response_iss_parameter_supported\":true,"
                                + "\"grant_types_supported\":[\"authorization_code\"],"
                                + "\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"issuer-bound\"}");
        });
        server.start();

        ObjectNode oauth = dcrAuthorizationCodeConfig(port);
        oauth.put("client_metadata_url", "https://clever.example/oauth/client-metadata/g1");
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart first = provider.beginAuthorization(gateway, "user-1");
        GatewayOAuthState missingIss = provider.consumeAuthorizationState(
                parseForm(first.authorizationUri().getRawQuery()).get("state"));
        assertThat(missingIss.expectedIssuer()).isEqualTo(issuer);
        assertThat(missingIss.authorizationResponseIssuerRequired()).isTrue();
        assertThatThrownBy(() -> provider.completeAuthorization(gateway, missingIss, "code", null))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("omitted required iss");

        GatewayOAuthTokenProvider.AuthorizationStart second = provider.beginAuthorization(gateway, "user-1");
        GatewayOAuthState wrongIss = provider.consumeAuthorizationState(
                parseForm(second.authorizationUri().getRawQuery()).get("state"));
        assertThatThrownBy(() -> provider.completeAuthorization(gateway, wrongIss, "code", issuer + "/other"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("issuer does not match");
        assertThat(tokenRequests.get()).isZero();

        GatewayOAuthTokenProvider.AuthorizationStart third = provider.beginAuthorization(gateway, "user-1");
        GatewayOAuthState valid = provider.consumeAuthorizationState(
                parseForm(third.authorizationUri().getRawQuery()).get("state"));
        assertThat(provider.completeAuthorization(gateway, valid, "code", issuer)
                        .accessToken())
                .isEqualTo("issuer-bound");
        assertThat(tokenRequests.get()).isEqualTo(1);
    }

    @Test
    void protectedResourceMetadataDiscoversIssuerAndBindsAuthorizationAndTokenToExactMcpResource() throws Exception {
        AtomicReference<Map<String, String>> tokenForm = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-protected-resource/mcp",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}"));
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\","
                                + "\"grant_types_supported\":[\"authorization_code\",\"refresh_token\"],"
                                + "\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/token", exchange -> {
            tokenForm.set(parseForm(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"prm-user-token\",\"refresh_token\":\"prm-refresh\",\"expires_in\":3600}");
        });
        server.start();

        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("redirect_uri", "http://localhost:" + port + "/oauth/callback");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.putArray("scopes").add("mcp:read");
        GatewayRecord gateway = gateway(resource, oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(gateway, "user-1");
        Map<String, String> authorizationQuery =
                parseForm(start.authorizationUri().getRawQuery());
        assertThat(authorizationQuery)
                .containsEntry("resource", resource)
                .containsEntry("client_id", "client")
                .containsEntry("code_challenge_method", "S256");
        GatewayOAuthState state = provider.consumeAuthorizationState(authorizationQuery.get("state"));
        assertThat(state.expectedIssuer()).isEqualTo(issuer);

        GatewayOAuthToken token = provider.completeAuthorization(gateway, state, "authorization-code");
        assertThat(token.issuer()).isEqualTo(issuer);
        assertThat(token.accessToken()).isEqualTo("prm-user-token");
        assertThat(tokenForm.get())
                .containsEntry("grant_type", "authorization_code")
                .containsEntry("resource", resource);

        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gateway, user)).isEqualTo("prm-user-token");
    }

    @Test
    void issuerBoundTokenFromDifferentAuthorizationServerIsDeletedBeforeReuse() throws Exception {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("issuer", "https://issuer-a.example");
        GatewayRecord gateway = gateway("https://resource.example/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-b.example",
                        "same-as-token",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of("mcp:read"),
                        now,
                        now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThatThrownBy(() -> provider.accessToken(gateway, user))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        assertThat(store.findToken("g1", "user-1")).isEmpty();
    }

    @Test
    void snapshotIssuerMismatchNeverWaitsForDatabaseOrDeletesConcurrentSuccessor() throws Exception {
        var oauthA = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-a.example");
        var oauthB = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-b.example");
        var gatewayA = gateway("https://resource.example/mcp", oauthA);
        var gatewayB = gateway("https://resource.example/mcp", oauthB);
        var durable = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        var stale = bound(
                gatewayB,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-b.example",
                        "same-access",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now));
        var successor = bound(
                gatewayA,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-a.example",
                        "same-access",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now));
        durable.saveToken(stale);
        String staleRevision = durable.findToken("g1", "user-1").orElseThrow().storageRevision();
        assertThat(staleRevision).isNotBlank();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var reads = new AtomicInteger();
        var deletes = new AtomicInteger();
        GatewayOAuthStore store = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteTokenIfAccessToken")) deletes.incrementAndGet();
                    if (method.getName().equals("findToken") && reads.incrementAndGet() == 2) {
                        var old = durable.findToken((String) args[0], (String) args[1]);
                        entered.countDown();
                        if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            throw new IllegalStateException("test timed out");
                        return old;
                    }
                    try {
                        return method.invoke(durable, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var provider = provider(1024, 0, store);
        var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        try {
            assertThat(provider.accessToken(gatewayB, user)).isEqualTo("same-access");
            long start = System.nanoTime();
            for (int i = 0; i < 8; i++) {
                assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gatewayA, user, null, () -> {}))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32004));
            }
            assertThat(System.nanoTime() - start).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(1));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(reads).hasValue(2);
            durable.saveToken(successor); // Another replica publishes a new authorization with the same token.
            release.countDown();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var credential = provider.resolveDataPlaneAccessToken(gatewayA, user, null, () -> {})) {
                    assertThat(credential.accessToken()).isEqualTo("same-access");
                    credential.check();
                    break;
                } catch (McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(deletes).hasValue(0);
            GatewayOAuthToken persisted = durable.findToken("g1", "user-1").orElseThrow();
            assertThat(persisted)
                    .usingRecursiveComparison()
                    .ignoringFields("storageRevision")
                    .isEqualTo(successor);
            assertThat(persisted.storageRevision()).isNotBlank();
            assertThat(persisted.storageRevision()).isNotEqualTo(staleRevision);
            // A same-access-token replacement with a different issuer must revoke the prior dispatch lease.
            try (var lease = provider.resolveDataPlaneAccessToken(gatewayA, user, null, () -> {})) {
                durable.saveToken(stale);
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        provider.resolveDataPlaneAccessToken(gatewayB, user, null, () -> {})
                                .close();
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                assertThatThrownBy(lease::check).isInstanceOf(McpServiceException.class);
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void staleIssuerMismatchCannotDeleteConcurrentCorrectlyBoundAuthorization() throws Exception {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("issuer", "https://issuer-a.example");
        GatewayRecord gateway = gateway("https://resource.example/mcp", oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        GatewayOAuthToken stale = bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-b.example",
                        "same-as-token",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of("mcp:read"),
                        now,
                        now));
        GatewayOAuthToken replacement = bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://issuer-a.example",
                        "same-as-token",
                        "correct-refresh",
                        "Bearer",
                        now + 3600,
                        List.of("mcp:read"),
                        now,
                        now + 1));
        store.saveToken(stale);
        store.beforeDeleteTokenIfAccessToken(() -> store.saveToken(replacement));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);

        assertThat(provider.accessToken(gateway, user)).isEqualTo("same-as-token");
        assertThat(store.findToken("g1", "user-1"))
                .get()
                .usingRecursiveComparison()
                .ignoringFields("storageRevision")
                .isEqualTo(replacement);
    }

    @Test
    void protectedResourceChallengeInvalidatesRejectedAuthorizationCodeToken() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String metadata = "http://localhost:" + port + "/resource-metadata";
        String issuer = "http://localhost:" + port + "/new-as";
        server.createContext(
                "/resource-metadata",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}"));
        server.start();

        GatewayRecord gateway = gateway(resource, authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1", "user-1", "old-token", "refresh", "Bearer", now + 3600, List.of(), now, now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        HttpHeaders headers = HttpHeaders.of(
                Map.of(
                        "WWW-Authenticate",
                        List.of("Bearer error=\"invalid_token\", resource_metadata=\"" + metadata + "\"")),
                (a, b) -> true);

        try (var credential = provider.resolveAccessToken(gateway, user, null, null)) {
            assertThatThrownBy(() -> provider.handleUnauthorizedChallenge(gateway, user, headers, credential, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("authorization is required");
        }
        assertThat(store.findToken("g1", "user-1")).isEmpty();
    }

    @Test
    void delayedProtectedResource401CannotDeleteReplacementAuthorizationCodeToken() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String metadata = "http://localhost:" + port + "/resource-metadata";
        String issuer = "http://localhost:" + port + "/new-as";
        server.createContext(
                "/resource-metadata",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}"));
        server.start();

        GatewayRecord gateway = gateway(resource, authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "replacement-token",
                        "replacement-refresh",
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        HttpHeaders headers = HttpHeaders.of(
                Map.of(
                        "WWW-Authenticate",
                        List.of("Bearer error=\"invalid_token\", resource_metadata=\"" + metadata + "\"")),
                (a, b) -> true);

        assertThatThrownBy(() -> provider.handleUnauthorizedChallenge(gateway, user, headers, "rejected-old-token"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("authorization is required");
        assertThat(store.findToken("g1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("replacement-token");
    }

    @Test
    void protectedResourceChallengeCannotOverrideExplicitIssuerTrustPin() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://localhost:" + port + "/mcp";
        String metadata = "http://localhost:" + port + "/resource-metadata";
        server.createContext(
                "/resource-metadata",
                exchange -> json(
                        exchange,
                        200,
                        "{\"resource\":\"" + resource
                                + "\",\"authorization_servers\":[\"https://new-issuer.example\"]}"));
        server.start();

        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("issuer", "https://pinned-issuer.example");
        GatewayRecord gateway = gateway(resource, oauth);
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        long now = Instant.now().getEpochSecond();
        store.saveToken(bound(
                gateway,
                new GatewayOAuthToken(
                        "g1",
                        "user-1",
                        "https://pinned-issuer.example",
                        "rejected",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now)));
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        Principal user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
        HttpHeaders headers = HttpHeaders.of(
                Map.of("WWW-Authenticate", List.of("Bearer resource_metadata=\"" + metadata + "\"")), (a, b) -> true);

        assertThatThrownBy(() -> provider.handleUnauthorizedChallenge(gateway, user, headers))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("does not match configured oauth_config.issuer");
        assertThat(store.findToken("g1", "user-1")).isPresent();
    }

    @Test
    void clientCredentialsChallengeNeverBecomesInteractiveUserAuthorization() throws Exception {
        GatewayRecord gateway = gateway("http://localhost:1/mcp", oauth("http://localhost:1/token"));
        GatewayOAuthTokenProvider provider = provider(1024, 0, new InMemoryOAuthStore());
        HttpHeaders headers = HttpHeaders.of(
                Map.of("WWW-Authenticate", List.of("Bearer resource_metadata=\"http://localhost:1/metadata\"")),
                (a, b) -> true);

        provider.handleUnauthorizedChallenge(gateway, Principal.anonymous(), headers);
    }

    @Test
    void discoveryRequiresExplicitPkceS256Advertisement() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\"}"));
        server.createContext(
                "/.well-known/openid-configuration",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\"}"));
        server.start();

        assertThatThrownBy(() -> provider(1024 * 1024, 0, new InMemoryOAuthStore())
                        .beginAuthorization(
                                gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port)),
                                "user-1"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("PKCE S256");
    }

    @Test
    void selfHostedCimdDocumentUsesStableHttpsClientIdAndNoSharedSecret() throws Exception {
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        GatewayOAuthClientResolver resolver = new GatewayOAuthClientResolver(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                new InMemoryOAuthStore(),
                true,
                Optional.of("https://clever.example"),
                true,
                true,
                List.of("mcp:read"),
                Set.of(),
                "client_secret_basic",
                false,
                Duration.ofSeconds(3600),
                "Clever ({gateway_name})");
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("redirect_uri", "https://clever.example/oauth/callback");
        oauth.putArray("scopes").add("mcp:read");
        GatewayRecord gateway = gateway("https://upstream.example/mcp", oauth);

        JsonNode document = resolver.selfHostedClientMetadataDocument(gateway);
        assertThat(document.path("client_id").asText()).isEqualTo("https://clever.example/oauth/client-metadata/g1");
        assertThat(document.path("token_endpoint_auth_method").asText()).isEqualTo("none");
        assertThat(document.has("client_secret")).isFalse();
        assertThat(document.path("grant_types").toString()).contains("authorization_code", "refresh_token");
    }

    @Test
    void dcrRefreshGrantIsOnlyRequestedWhenAdvertisedUnlessCompatibilityOverrideEnabled() throws Exception {
        AtomicInteger registrations = new AtomicInteger();
        AtomicReference<JsonNode> conservativeRequest = new AtomicReference<>();
        AtomicReference<JsonNode> compatibilityRequest = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\","
                                + "\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/register", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            int number = registrations.incrementAndGet();
            if (number == 1) conservativeRequest.set(request);
            else compatibilityRequest.set(request);
            json(
                    exchange,
                    201,
                    "{\"client_id\":\"client-" + number + "\",\"client_secret\":\"secret-" + number + "\"}");
        });
        server.start();

        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("localhost"), false);
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));
        GatewayOAuthClientResolver conservative = new GatewayOAuthClientResolver(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                policy,
                new InMemoryOAuthStore(),
                true,
                true,
                true,
                List.of("mcp:read"),
                Set.of(),
                "client_secret_basic",
                false,
                Duration.ofSeconds(3600),
                "Clever ({gateway_name})");
        GatewayOAuthClientResolver compatibility = new GatewayOAuthClientResolver(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                policy,
                new InMemoryOAuthStore(),
                true,
                true,
                true,
                List.of("mcp:read"),
                Set.of(),
                "client_secret_basic",
                true,
                Duration.ofSeconds(3600),
                "Clever ({gateway_name})");

        conservative.resolve(gateway, gateway.oauthConfig(), true);
        compatibility.resolve(gateway, gateway.oauthConfig(), true);

        assertThat(conservativeRequest.get().path("grant_types")).hasSize(1);
        assertThat(conservativeRequest.get().path("grant_types").get(0).asText())
                .isEqualTo("authorization_code");
        assertThat(compatibilityRequest.get().path("grant_types")).hasSize(2);
        assertThat(compatibilityRequest.get().path("grant_types").get(0).asText())
                .isEqualTo("authorization_code");
        assertThat(compatibilityRequest.get().path("grant_types").get(1).asText())
                .isEqualTo("refresh_token");
    }

    @Test
    void oauthDiscoveryFallsBackToOidcMetadata() throws Exception {
        AtomicInteger oauthDiscoveryRequests = new AtomicInteger();
        AtomicInteger oidcDiscoveryRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext("/.well-known/oauth-authorization-server", exchange -> {
            oauthDiscoveryRequests.incrementAndGet();
            json(exchange, 404, "{\"error\":\"not_found\"}");
        });
        server.createContext("/.well-known/openid-configuration", exchange -> {
            oidcDiscoveryRequests.incrementAndGet();
            json(
                    exchange,
                    200,
                    "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                            + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                            + "/register\","
                            + "\"grant_types_supported\":[\"authorization_code\"],\"code_challenge_methods_supported\":[\"S256\"]}");
        });
        server.createContext(
                "/register",
                exchange -> json(exchange, 201, "{\"client_id\":\"oidc-client\",\"client_secret\":\"oidc-secret\"}"));
        server.start();

        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));
        GatewayOAuthTokenProvider.AuthorizationStart start =
                provider(1024 * 1024, 0, new InMemoryOAuthStore()).beginAuthorization(gateway, "user-1");

        assertThat(parseForm(start.authorizationUri().getRawQuery())).containsEntry("client_id", "oidc-client");
        assertThat(oauthDiscoveryRequests.get()).isEqualTo(1);
        assertThat(oidcDiscoveryRequests.get()).isEqualTo(1);
    }

    @Test
    void dcrRegistrationPostIsNotRetriedAfterServerFailure() throws Exception {
        AtomicInteger registrationRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\","
                                + "\"grant_types_supported\":[\"authorization_code\"],\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/register", exchange -> {
            registrationRequests.incrementAndGet();
            json(exchange, 503, "{\"error\":\"temporarily_unavailable\"}");
        });
        server.start();

        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));
        assertThatThrownBy(
                        () -> provider(1024 * 1024, 3, new InMemoryOAuthStore()).beginAuthorization(gateway, "user-1"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("HTTP 503");
        assertThat(registrationRequests.get()).isEqualTo(1);
    }

    @Test
    void concurrentDcrAcrossProvidersRegistersOnlyOneClient() throws Exception {
        AtomicInteger registrationRequests = new AtomicInteger();
        AtomicBoolean peerLeaseRejected = new AtomicBoolean();
        CountDownLatch peerObservedPendingRegistration = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\","
                                + "\"grant_types_supported\":[\"authorization_code\"],\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext("/register", exchange -> {
            registrationRequests.incrementAndGet();
            try {
                if (!peerObservedPendingRegistration.await(10, TimeUnit.SECONDS)) {
                    json(exchange, 503, "{\"error\":\"peer_did_not_compete\"}");
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            json(exchange, 201, "{\"client_id\":\"single-dcr-client\",\"client_secret\":\"single-dcr-secret\"}");
        });
        var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(serverExecutor);
        server.start();

        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthStore observedStore = (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(store, args);
                        if (method.getName().equals("tryAcquireRegistrationLease") && Boolean.FALSE.equals(result))
                            peerLeaseRejected.set(true);
                        if (method.getName().equals("findRegisteredClient")
                                && peerLeaseRejected.get()
                                && result instanceof Optional<?> found
                                && found.isEmpty()) peerObservedPendingRegistration.countDown();
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        GatewayOAuthTokenProvider first = provider(1024 * 1024, 0, observedStore);
        GatewayOAuthTokenProvider second = provider(1024 * 1024, 0, observedStore);
        try (serverExecutor;
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<GatewayOAuthTokenProvider.AuthorizationStart> a =
                    executor.submit(() -> first.beginAuthorization(gateway, "user-1"));
            Future<GatewayOAuthTokenProvider.AuthorizationStart> b =
                    executor.submit(() -> second.beginAuthorization(gateway, "user-2"));
            assertThat(parseForm(a.get().authorizationUri().getRawQuery()))
                    .containsEntry("client_id", "single-dcr-client");
            assertThat(parseForm(b.get().authorizationUri().getRawQuery()))
                    .containsEntry("client_id", "single-dcr-client");
        }
        assertThat(peerLeaseRejected).isTrue();
        assertThat(peerObservedPendingRegistration.getCount()).isZero();
        assertThat(registrationRequests.get()).isEqualTo(1);
    }

    @Test
    void dcrIssuerAllowlistRejectsBeforeDiscoveryRequest() throws Exception {
        AtomicInteger discoveryRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/.well-known/oauth-authorization-server", exchange -> {
            discoveryRequests.incrementAndGet();
            json(exchange, 500, "{}");
        });
        server.start();

        InMemoryOAuthStore store = new InMemoryOAuthStore();
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        GatewayOAuthClientResolver resolver = new GatewayOAuthClientResolver(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                true,
                true,
                true,
                List.of("mcp:read"),
                Set.of("https://trusted.example"),
                "client_secret_basic",
                false,
                Duration.ofSeconds(3600),
                "Clever ({gateway_name})");
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));

        assertThatThrownBy(() -> resolver.resolve(gateway, gateway.oauthConfig(), true))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("issuer is not allowed");
        assertThat(discoveryRequests.get()).isZero();
    }

    @Test
    void authorizationCallbackRejectsDcrClientReplacementBeforeTokenExchange() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String issuer = "http://localhost:" + port;
        server.createContext(
                "/.well-known/oauth-authorization-server",
                exchange -> json(
                        exchange,
                        200,
                        "{\"issuer\":\"" + issuer + "\",\"authorization_endpoint\":\"" + issuer + "/authorize\","
                                + "\"token_endpoint\":\"" + issuer + "/token\",\"registration_endpoint\":\"" + issuer
                                + "/register\","
                                + "\"grant_types_supported\":[\"authorization_code\"],\"code_challenge_methods_supported\":[\"S256\"]}"));
        server.createContext(
                "/register",
                exchange -> json(exchange, 201, "{\"client_id\":\"first-client\",\"client_secret\":\"first-secret\"}"));
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            json(exchange, 200, "{\"access_token\":\"must-not-be-used\"}");
        });
        server.start();

        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", dcrAuthorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);
        GatewayOAuthTokenProvider.AuthorizationStart start = provider.beginAuthorization(gateway, "user-1");
        GatewayOAuthState state = provider.consumeAuthorizationState(
                parseForm(start.authorizationUri().getRawQuery()).get("state"));
        long now = Instant.now().getEpochSecond();
        store.saveRegisteredClient(new RegisteredOAuthClient(
                "g1",
                issuer,
                "replacement-client",
                "replacement-secret",
                List.of("http://localhost:" + port + "/oauth/callback"),
                List.of("authorization_code"),
                List.of("code"),
                List.of("read", "write"),
                "client_secret_basic",
                null,
                null,
                null,
                now,
                now));

        assertThatThrownBy(() -> provider.completeAuthorization(gateway, state, "authorization-code"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("client registration changed");
        assertThat(tokenRequests.get()).isZero();
    }

    @Test
    void newerAuthorizationFencesOlderCallbackAfterRemoteTokenExchange() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = tokenRequests.incrementAndGet();
            json(
                    exchange,
                    200,
                    "{\"access_token\":\"callback-token-" + request + "\",\"refresh_token\":\"callback-refresh-"
                            + request + "\"}");
        });
        server.start();

        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        InMemoryOAuthStore store = new InMemoryOAuthStore();
        GatewayOAuthTokenProvider provider = provider(1024 * 1024, 0, store);

        GatewayOAuthTokenProvider.AuthorizationStart first = provider.beginAuthorization(gateway, "user-1");
        String firstRawState = parseForm(first.authorizationUri().getRawQuery()).get("state");
        GatewayOAuthState firstState = provider.consumeAuthorizationState(firstRawState);
        GatewayOAuthTokenProvider.AuthorizationStart second = provider.beginAuthorization(gateway, "user-1");
        String secondRawState =
                parseForm(second.authorizationUri().getRawQuery()).get("state");

        assertThatThrownBy(() -> provider.completeAuthorization(gateway, firstState, "old-code"))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("superseded");
        assertThat(tokenRequests.get()).isEqualTo(1);
        assertThat(store.findToken("g1", "user-1")).isEmpty();

        GatewayOAuthState secondState = provider.consumeAuthorizationState(secondRawState);
        GatewayOAuthToken winner = provider.completeAuthorization(gateway, secondState, "new-code");
        assertThat(winner.accessToken()).isEqualTo("callback-token-2");
        assertThat(store.findToken("g1", "user-1"))
                .get()
                .extracting(GatewayOAuthToken::accessToken)
                .isEqualTo("callback-token-2");
    }

    @Test
    void authorizationCodeWithoutUserReturnsStructuredAuthorizationRequiredError() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        int port = server.getAddress().getPort();
        GatewayRecord gateway = gateway("http://localhost:" + port + "/mcp", authorizationCodeConfig(port));
        GatewayOAuthTokenProvider provider = provider(1024, 0, new InMemoryOAuthStore());

        try {
            provider.accessToken(gateway, Principal.anonymous());
            throw new AssertionError("Expected McpServiceException");
        } catch (McpServiceException e) {
            assertThat(e.code()).isEqualTo(-32004);
            assertThat(e.data().path("oauth_authorization_required").asBoolean())
                    .isTrue();
            assertThat(e.data().path("gateway_id").asText()).isEqualTo("g1");
            assertThat(e.data().path("authorize_url").asText()).isEqualTo("/oauth/authorize/g1");
        }
    }

    private static GatewayOAuthTokenProvider provider(int maxResponseBytes, int retries) {
        return new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(2),
                maxResponseBytes,
                retries,
                new UpstreamTargetPolicy(Set.of("localhost"), false));
    }

    private static GatewayOAuthTokenProvider provider(int maxResponseBytes, int retries, GatewayOAuthStore store) {
        return new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(2),
                maxResponseBytes,
                retries,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60));
    }

    /** Same as {@link #provider(int, int, GatewayOAuthStore)} with a longer timeout, for use under load. */
    private static GatewayOAuthTokenProvider cleanupProvider(GatewayOAuthStore store) {
        return new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(10),
                1024 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("localhost"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60));
    }

    private static ObjectNode dcrAuthorizationCodeConfig(int port) {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("issuer", "http://localhost:" + port);
        oauth.put("redirect_uri", "http://localhost:" + port + "/oauth/callback");
        oauth.putArray("scopes").add("read").add("write");
        oauth.put("omit_resource", true);
        return oauth;
    }

    private static ObjectNode tokenExchangeConfig(int port) {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "token-exchange");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.put("target_audience", "https://downstream.example/mcp");
        oauth.putArray("scopes").add("mcp.invoke");
        return oauth;
    }

    private static String jwt(String subject, String signature) {
        String header = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(("{\"sub\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(signature.getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + "." + sig;
    }

    private static ObjectNode authorizationCodeConfig(int port) {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("authorization_url", "http://localhost:" + port + "/authorize");
        oauth.put("token_url", "http://localhost:" + port + "/token");
        oauth.put("redirect_uri", "http://localhost:" + port + "/oauth/callback");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        oauth.putArray("scopes").add("read").add("write");
        oauth.put("omit_resource", true);
        return oauth;
    }

    private static ObjectNode oauth(String tokenUrl) {
        ObjectNode oauth = JSON.createObjectNode();
        oauth.put("grant_type", "client_credentials");
        oauth.put("token_url", tokenUrl);
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        return oauth;
    }

    private static GatewayRecord gateway(String url, JsonNode oauth) {
        return new GatewayRecord(
                "g1",
                "gateway",
                url,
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
    }

    static GatewayOAuthStore blankRevisionStore(InMemoryOAuthStore delegate, AtomicInteger attemptedDeletes) {
        return (GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                GatewayOAuthStore.class.getClassLoader(),
                new Class<?>[] {GatewayOAuthStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("deleteTokenIfCurrent")) {
                        attemptedDeletes.incrementAndGet();
                        GatewayOAuthToken token = (GatewayOAuthToken) args[0];
                        return delegate.deleteToken(token.gatewayId(), token.userId());
                    }
                    try {
                        Object result = method.invoke(delegate, args);
                        if (method.getName().equals("findToken")) {
                            @SuppressWarnings("unchecked")
                            var token = (java.util.Optional<GatewayOAuthToken>) result;
                            return token.map(t -> new GatewayOAuthToken(
                                    t.gatewayId(),
                                    t.userId(),
                                    t.issuer(),
                                    t.accessToken(),
                                    t.refreshToken(),
                                    t.tokenType(),
                                    t.expiresAt(),
                                    t.scopes(),
                                    t.createdAt(),
                                    t.updatedAt(),
                                    t.endpointBinding(),
                                    " \t"));
                        }
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    static final class InMemoryOAuthStore implements GatewayOAuthStore {
        private final Map<String, GatewayOAuthState> states = new ConcurrentHashMap<>();
        private final Set<String> consumedStates = ConcurrentHashMap.newKeySet();
        private final Map<String, GatewayOAuthToken> tokens = new ConcurrentHashMap<>();
        private final Map<String, RefreshLease> leases = new ConcurrentHashMap<>();
        private final Map<String, RegisteredOAuthClient> registeredClients = new ConcurrentHashMap<>();
        private final Map<String, RefreshLease> registrationLeases = new ConcurrentHashMap<>();
        private final Map<String, GatewayOAuthExchangeToken> exchangeTokens = new ConcurrentHashMap<>();
        private final Map<String, RefreshLease> exchangeLeases = new ConcurrentHashMap<>();
        private final AtomicInteger exchangeCleanupCalls = new AtomicInteger();
        private final AtomicInteger tokenFindCalls = new AtomicInteger();
        private final AtomicInteger clientFindCalls = new AtomicInteger();
        private final AtomicReference<Thread> tokenFindThread = new AtomicReference<>();
        private final AtomicReference<Thread> clientFindThread = new AtomicReference<>();
        private volatile Thread observedRequestThread;
        private final AtomicInteger observedCalls = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean calledOnRequestThread =
                new java.util.concurrent.atomic.AtomicBoolean();
        private Runnable beforeDeleteTokenIfAccessToken;
        private final AtomicInteger revision = new AtomicInteger();
        private volatile boolean failRefreshLease;
        private volatile Runnable beforeSaveRefreshedToken;
        private volatile long lastRefreshLeaseSeconds;
        private final AtomicInteger refreshLeaseAttempts = new AtomicInteger();
        /** Opt-in: makes the next lease cleanup throw, to prove the caller's outcome survives it. */
        private volatile Runnable beforeReleaseRefreshLease;

        private final AtomicInteger releaseRefreshLeaseCalls = new AtomicInteger();

        void beforeDeleteTokenIfAccessToken(Runnable hook) {
            beforeDeleteTokenIfAccessToken = hook;
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public java.util.Optional<GatewayOAuthToken> findToken(String gatewayId, String userId) {
            observeStoreCall();
            tokenFindCalls.incrementAndGet();
            tokenFindThread.set(Thread.currentThread());
            return java.util.Optional.ofNullable(tokens.get(key(gatewayId, userId)));
        }

        @Override
        public synchronized void saveToken(GatewayOAuthToken token) {
            String key = key(token.gatewayId(), token.userId());
            tokens.put(key, withRevision(token));
            leases.remove(key);
        }

        @Override
        public synchronized boolean saveAuthorizedToken(GatewayOAuthToken token, String stateHash) {
            GatewayOAuthState state = states.get(stateHash);
            if (state == null
                    || !consumedStates.contains(stateHash)
                    || !token.gatewayId().equals(state.gatewayId())
                    || !token.userId().equals(state.userId())) return false;
            String key = key(token.gatewayId(), token.userId());
            tokens.put(key, withRevision(token));
            leases.remove(key);
            states.remove(stateHash);
            consumedStates.remove(stateHash);
            return true;
        }

        @Override
        public synchronized boolean deleteToken(String gatewayId, String userId) {
            String key = key(gatewayId, userId);
            leases.remove(key);
            return tokens.remove(key) != null;
        }

        @Override
        public synchronized boolean deleteTokenIfAccessToken(
                String gatewayId, String userId, String rejectedAccessToken) {
            Runnable hook = beforeDeleteTokenIfAccessToken;
            beforeDeleteTokenIfAccessToken = null;
            if (hook != null) hook.run();
            String key = key(gatewayId, userId);
            GatewayOAuthToken current = tokens.get(key);
            if (current == null || !java.util.Objects.equals(current.accessToken(), rejectedAccessToken)) return false;
            leases.remove(key);
            return tokens.remove(key, current);
        }

        @Override
        public synchronized boolean deleteTokenIfCurrent(GatewayOAuthToken expected) {
            Runnable hook = beforeDeleteTokenIfAccessToken;
            beforeDeleteTokenIfAccessToken = null;
            if (hook != null) hook.run();
            if (expected == null || expected.storageRevision() == null) return false;
            String key = key(expected.gatewayId(), expected.userId());
            GatewayOAuthToken current = tokens.get(key);
            if (current == null || !expected.storageRevision().equals(current.storageRevision())) return false;
            leases.remove(key);
            return tokens.remove(key, current);
        }

        private GatewayOAuthToken withRevision(GatewayOAuthToken t) {
            return new GatewayOAuthToken(
                    t.gatewayId(),
                    t.userId(),
                    t.issuer(),
                    t.accessToken(),
                    t.refreshToken(),
                    t.tokenType(),
                    t.expiresAt(),
                    t.scopes(),
                    t.createdAt(),
                    t.updatedAt(),
                    t.endpointBinding(),
                    Integer.toString(revision.incrementAndGet()));
        }

        @Override
        public synchronized boolean tryAcquireRefreshLease(
                String gatewayId, String userId, String leaseId, long now, long leaseUntil) {
            observeStoreCall();
            refreshLeaseAttempts.incrementAndGet();
            if (failRefreshLease) throw new IllegalStateException("store unavailable");
            lastRefreshLeaseSeconds = leaseUntil - now;
            String key = key(gatewayId, userId);
            if (!tokens.containsKey(key)) return false;
            RefreshLease current = leases.get(key);
            if (current != null && current.until > now) return false;
            leases.put(key, new RefreshLease(leaseId, leaseUntil));
            return true;
        }

        @Override
        public synchronized boolean refreshLeaseActive(String gatewayId, String userId, long now) {
            observeStoreCall();
            RefreshLease lease = leases.get(key(gatewayId, userId));
            return lease != null && lease.until > now;
        }

        @Override
        public synchronized boolean saveRefreshedToken(GatewayOAuthToken token, String leaseId) {
            observeStoreCall();
            Runnable hook = beforeSaveRefreshedToken;
            beforeSaveRefreshedToken = null;
            if (hook != null) hook.run();
            String key = key(token.gatewayId(), token.userId());
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId) || lease.until <= token.updatedAt()) return false;
            tokens.put(key, withRevision(token));
            leases.remove(key);
            return true;
        }

        @Override
        public synchronized boolean deleteTokenIfRefreshLease(
                String gatewayId, String userId, String leaseId, long nowEpochSeconds) {
            observeStoreCall();
            String key = key(gatewayId, userId);
            RefreshLease lease = leases.get(key);
            if (lease == null || !lease.id.equals(leaseId) || lease.until <= nowEpochSeconds) return false;
            leases.remove(key);
            return tokens.remove(key) != null;
        }

        @Override
        public synchronized void releaseRefreshLease(String gatewayId, String userId, String leaseId) {
            observeStoreCall();
            releaseRefreshLeaseCalls.incrementAndGet();
            Runnable hook = beforeReleaseRefreshLease;
            beforeReleaseRefreshLease = null;
            if (hook != null) hook.run();
            String key = key(gatewayId, userId);
            RefreshLease lease = leases.get(key);
            if (lease != null && lease.id.equals(leaseId)) leases.remove(key);
        }

        @Override
        public java.util.List<RegisteredOAuthClientMetadata> listRegisteredClients() {
            return registeredClients.values().stream()
                    .sorted(java.util.Comparator.comparingLong(RegisteredOAuthClient::updatedAt)
                            .reversed()
                            .thenComparing(RegisteredOAuthClient::gatewayId)
                            .thenComparing(RegisteredOAuthClient::issuer))
                    .map(RegisteredOAuthClientMetadata::from)
                    .toList();
        }

        @Override
        public java.util.List<RegisteredOAuthClientMetadata> listRegisteredClients(String gatewayId) {
            return registeredClients.values().stream()
                    .filter(value -> gatewayId.equals(value.gatewayId()))
                    .sorted(java.util.Comparator.comparingLong(RegisteredOAuthClient::updatedAt)
                            .reversed()
                            .thenComparing(RegisteredOAuthClient::issuer))
                    .map(RegisteredOAuthClientMetadata::from)
                    .toList();
        }

        @Override
        public java.util.Optional<RegisteredOAuthClient> findRegisteredClient(String gatewayId, String issuer) {
            clientFindCalls.incrementAndGet();
            clientFindThread.set(Thread.currentThread());
            return java.util.Optional.ofNullable(registeredClients.get(key(gatewayId, issuer)));
        }

        @Override
        public synchronized void saveRegisteredClient(RegisteredOAuthClient client) {
            registeredClients.put(key(client.gatewayId(), client.issuer()), client);
        }

        @Override
        public synchronized boolean saveRegisteredClientIfRegistrationLease(
                RegisteredOAuthClient client, String leaseId) {
            String key = key(client.gatewayId(), client.issuer());
            RefreshLease lease = registrationLeases.get(key);
            if (lease == null || !lease.id.equals(leaseId)) return false;
            registeredClients.put(key, client);
            registrationLeases.remove(key);
            return true;
        }

        @Override
        public synchronized boolean deleteRegisteredClient(String gatewayId, String issuer) {
            String key = key(gatewayId, issuer);
            registrationLeases.remove(key);
            return registeredClients.remove(key) != null;
        }

        @Override
        public synchronized boolean tryAcquireRegistrationLease(
                String gatewayId, String issuer, String leaseId, long now, long leaseUntil) {
            String key = key(gatewayId, issuer);
            RefreshLease current = registrationLeases.get(key);
            if (current != null && current.until > now) return false;
            registrationLeases.put(key, new RefreshLease(leaseId, leaseUntil));
            return true;
        }

        @Override
        public synchronized void releaseRegistrationLease(String gatewayId, String issuer, String leaseId) {
            String key = key(gatewayId, issuer);
            RefreshLease lease = registrationLeases.get(key);
            if (lease != null && lease.id.equals(leaseId)) registrationLeases.remove(key);
        }

        @Override
        public boolean supportsTokenExchangeCache() {
            return true;
        }

        @Override
        public java.util.Optional<GatewayOAuthExchangeToken> findExchangeToken(
                String gatewayId, String userId, String audienceHash, String exchangeKeyHash) {
            observeStoreCall();
            return java.util.Optional.ofNullable(
                    exchangeTokens.get(exchangeKey(gatewayId, userId, audienceHash, exchangeKeyHash)));
        }

        @Override
        public synchronized boolean tryAcquireExchangeLease(
                String gatewayId,
                String userId,
                String audienceHash,
                String exchangeKeyHash,
                String leaseId,
                long now,
                long leaseUntil) {
            observeStoreCall();
            String key = exchangeKey(gatewayId, userId, audienceHash, exchangeKeyHash);
            RefreshLease current = exchangeLeases.get(key);
            if (current != null && current.until > now) return false;
            exchangeLeases.put(key, new RefreshLease(leaseId, leaseUntil));
            return true;
        }

        @Override
        public synchronized boolean saveExchangeTokenIfLease(GatewayOAuthExchangeToken token, String leaseId) {
            observeStoreCall();
            String key = exchangeKey(token.gatewayId(), token.userId(), token.audienceHash(), token.exchangeKeyHash());
            RefreshLease lease = exchangeLeases.get(key);
            if (lease == null || !lease.id.equals(leaseId) || lease.until <= token.updatedAt()) return false;
            exchangeTokens.put(key, token);
            exchangeLeases.remove(key);
            return true;
        }

        @Override
        public synchronized void releaseExchangeLease(
                String gatewayId, String userId, String audienceHash, String exchangeKeyHash, String leaseId) {
            observeStoreCall();
            String key = exchangeKey(gatewayId, userId, audienceHash, exchangeKeyHash);
            RefreshLease lease = exchangeLeases.get(key);
            if (lease != null && lease.id.equals(leaseId)) exchangeLeases.remove(key);
        }

        @Override
        public synchronized boolean deleteExchangeTokenIfAccessToken(
                String gatewayId,
                String userId,
                String audienceHash,
                String exchangeKeyHash,
                String rejectedAccessToken) {
            observeStoreCall();
            String key = exchangeKey(gatewayId, userId, audienceHash, exchangeKeyHash);
            GatewayOAuthExchangeToken current = exchangeTokens.get(key);
            if (current == null || !java.util.Objects.equals(current.accessToken(), rejectedAccessToken)) return false;
            return exchangeTokens.remove(key, current);
        }

        @Override
        public synchronized int deleteExchangeTokens(String gatewayId, String userId, String audienceHash) {
            observeStoreCall();
            String prefix = gatewayId + "\n" + userId + "\n" + audienceHash + "\n";
            exchangeLeases.keySet().removeIf(key -> key.startsWith(prefix));
            int before = exchangeTokens.size();
            exchangeTokens.keySet().removeIf(key -> key.startsWith(prefix));
            return before - exchangeTokens.size();
        }

        @Override
        public synchronized int deleteExpiredExchangeTokens(long now) {
            exchangeCleanupCalls.incrementAndGet();
            exchangeLeases.entrySet().removeIf(entry -> entry.getValue().until <= now);
            int before = exchangeTokens.size();
            exchangeTokens.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
            return before - exchangeTokens.size();
        }

        @Override
        public synchronized void createState(GatewayOAuthState state) {
            states.entrySet().removeIf(entry -> {
                GatewayOAuthState existing = entry.getValue();
                if (!state.gatewayId().equals(existing.gatewayId())
                        || !state.userId().equals(existing.userId())) return false;
                consumedStates.remove(entry.getKey());
                return true;
            });
            states.put(state.stateHash(), state);
        }

        @Override
        public synchronized java.util.Optional<GatewayOAuthState> consumeState(String stateHash, long nowEpochSeconds) {
            GatewayOAuthState state = states.get(stateHash);
            if (state == null || state.expiresAt() <= nowEpochSeconds || !consumedStates.add(stateHash)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(state);
        }

        @Override
        public synchronized int deleteExpiredStates(long nowEpochSeconds) {
            int before = states.size();
            states.entrySet().removeIf(entry -> {
                if (entry.getValue().expiresAt() > nowEpochSeconds) return false;
                consumedStates.remove(entry.getKey());
                return true;
            });
            return before - states.size();
        }

        private static String key(String gatewayId, String userId) {
            return gatewayId + "\n" + userId;
        }

        private void observeStoreCall() {
            Thread request = observedRequestThread;
            if (request != null) {
                observedCalls.incrementAndGet();
                if (request == Thread.currentThread()) calledOnRequestThread.set(true);
            }
        }

        private static String exchangeKey(
                String gatewayId, String userId, String audienceHash, String exchangeKeyHash) {
            return gatewayId + "\n" + userId + "\n" + audienceHash + "\n" + exchangeKeyHash;
        }

        private record RefreshLease(String id, long until) {}
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        Arrays.stream(raw.split("&")).filter(v -> !v.isBlank()).forEach(pair -> {
            String[] pieces = pair.split("=", 2);
            result.put(
                    URLDecoder.decode(pieces[0], StandardCharsets.UTF_8),
                    pieces.length == 1 ? "" : URLDecoder.decode(pieces[1], StandardCharsets.UTF_8));
        });
        return result;
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
