package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.oauth.GatewayOAuthExchangeToken;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.oauth.RegisteredOAuthClient;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayOAuthStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real encrypted JDBC credentials shared by two independent cache instances. */
class GatewayOAuthCredentialCacheCrossDatabaseTest {
    @Test
    void h2() throws Exception {
        exercise(
                "jdbc:h2:mem:oauth-cache-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1",
                "sa",
                "",
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgres() throws Exception {
        external("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        external("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void external(String engine, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "disposable database required");
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null && !url.isBlank(), "disposable database URL required");
        exercise(
                url,
                System.getenv("CLEVER_TEST_" + engine + "_USER"),
                System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"),
                dialect);
    }

    private static HikariDataSource pool(String url, String user, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    private static void exercise(String url, String user, String password, StandardDatabaseDialect dialect)
            throws Exception {
        try (var first = pool(url, user, password);
                var second = pool(url, user, password)) {
            new JdbcSchemaMigrator(first, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var writer = new JdbcGatewayOAuthStore(first, cipher);
            var reader = new JdbcGatewayOAuthStore(second, cipher);
            String userId = UUID.randomUUID().toString();
            String gatewayId = UUID.randomUUID().toString();
            try {
                try (var connection = first.getConnection()) {
                    try (var statement = connection.prepareStatement(
                            "INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,NULL,NULL,NULL,TRUE,FALSE,1,1,0)")) {
                        statement.setString(1, userId);
                        statement.setString(2, "oauth-cache-" + userId);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement(
                            "INSERT INTO clever_gateway(id,name,url,transport,auth_type,oauth_config_enc,enabled,visibility,team_id,owner_id,add_headers_enc,remove_headers_json,created_at,updated_at,version) VALUES (?,?,?,'STREAMABLEHTTP','oauth',NULL,TRUE,'private',NULL,?,NULL,'[]',1,1,0)")) {
                        statement.setString(1, gatewayId);
                        statement.setString(2, "oauth-cache-" + gatewayId);
                        statement.setString(3, "https://example.invalid/mcp");
                        statement.setString(4, userId);
                        statement.executeUpdate();
                    }
                }
                long now = Instant.now().getEpochSecond();
                writer.saveToken(new GatewayOAuthToken(
                        gatewayId, userId, "access", "refresh", "Bearer", now + 60, List.of(), now, now));
                exerciseNonBlockingReadDuringRealSqlLock(first, second, reader, gatewayId, userId);
                exerciseCorruptCiphertext(first, writer, reader, gatewayId, userId);
                exerciseIssuerMismatchWithConcurrentSuccessor(first, second, writer, reader, gatewayId, userId);
                exerciseSnapshotRefreshDuringRealSqlLock(first, writer, reader, gatewayId, userId);
                exerciseSnapshot401WithConcurrentAuthorization(writer, reader, gatewayId, userId, false);
                exerciseSnapshot401WithConcurrentAuthorization(writer, reader, gatewayId, userId, true);
                exerciseSnapshotUserExchangeRevision(writer, reader, gatewayId, userId);
                AtomicLong cacheClock = new AtomicLong(now);
                var expiring = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                        writer::findToken,
                        Duration.ofMinutes(5),
                        10,
                        token -> !GatewayOAuthTokenProvider.hasExpired(token, cacheClock.get()),
                        token -> GatewayOAuthTokenProvider.hasExpired(token, cacheClock.get()));
                assertThat(expiring.find(gatewayId, userId)).isPresent();
                expiring.evictExpired();
                assertThat(expiring.retainedEntryCount()).isEqualTo(1);
                cacheClock.set(now + 60);
                long evictionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (expiring.retainedEntryCount() != 0 && System.nanoTime() - evictionDeadline < 0) {
                    expiring.evictExpired();
                    Thread.sleep(10);
                }
                assertThat(expiring.retainedEntryCount()).isZero();
                var reads = new AtomicInteger();
                var local = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                        (gateway, userKey) -> {
                            reads.incrementAndGet();
                            return writer.findToken(gateway, userKey);
                        },
                        Duration.ofSeconds(4),
                        10);
                var peer = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                        reader::findToken, Duration.ofSeconds(2), 10);
                assertThat(local.find(gatewayId, userId)).isPresent();
                Thread.sleep(2_100);
                assertThat(local.find(gatewayId, userId)).isPresent();
                assertThat(reads).hasValue(1);
                assertThat(peer.find(gatewayId, userId)).isPresent();
                assertThat(writer.deleteToken(gatewayId, userId)).isTrue();
                local.invalidate(gatewayId, userId);
                assertThat(local.find(gatewayId, userId)).isEmpty();
                assertThat(peer.find(gatewayId, userId)).isPresent();
                Thread.sleep(2_100);
                assertThat(peer.find(gatewayId, userId)).isEmpty();
                exerciseConcurrentRefresh(writer, reader, gatewayId, userId, false);
                exerciseConcurrentRefresh(writer, reader, gatewayId, userId, true);
                exerciseExpiredLeasePublication(first, cipher, gatewayId, userId);
            } finally {
                writer.deleteToken(gatewayId, userId);
                try (var connection = first.getConnection()) {
                    try (var statement = connection.prepareStatement(
                            "DELETE FROM clever_oauth_state WHERE gateway_id=? AND user_id=?")) {
                        statement.setString(1, gatewayId);
                        statement.setString(2, userId);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                        statement.setString(1, gatewayId);
                        statement.executeUpdate();
                    }
                    try (var statement = connection.prepareStatement("DELETE FROM clever_user WHERE id=?")) {
                        statement.setString(1, userId);
                        statement.executeUpdate();
                    }
                }
            }
        }
    }

    private static void exerciseIssuerMismatchWithConcurrentSuccessor(
            HikariDataSource first,
            HikariDataSource second,
            JdbcGatewayOAuthStore writer,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId)
            throws Exception {
        var original = reader.findToken(gatewayId, userId).orElseThrow();
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var oauthA = json.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-a.example");
        var oauthB = json.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("issuer", "https://issuer-b.example");
        var gatewayA = issuerGateway(gatewayId, userId, oauthA);
        var gatewayB = issuerGateway(gatewayId, userId, oauthB);
        long now = Instant.now().getEpochSecond();
        var stale = GatewayOAuthTokenProviderTest.bound(
                gatewayB,
                new GatewayOAuthToken(
                        gatewayId,
                        userId,
                        "https://issuer-b.example",
                        "same-access",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now));
        var successor = GatewayOAuthTokenProviderTest.bound(
                gatewayA,
                new GatewayOAuthToken(
                        gatewayId,
                        userId,
                        "https://issuer-a.example",
                        "same-access",
                        null,
                        "Bearer",
                        now + 3600,
                        List.of(),
                        now,
                        now));
        writer.saveToken(stale);
        var reads = new AtomicInteger();
        var deletes = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("deleteTokenIfAccessToken")) deletes.incrementAndGet();
                    if (method.getName().equals("findToken") && reads.incrementAndGet() == 2) {
                        try (var connection = second.getConnection()) {
                            connection.setAutoCommit(false);
                            try (var statement =
                                    connection.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
                                statement.setString(1, userId);
                                entered.countDown();
                                try (var rows = statement.executeQuery()) {
                                    assertThat(rows.next()).isTrue();
                                }
                            } finally {
                                connection.rollback();
                            }
                        }
                    }
                    try {
                        return method.invoke(reader, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var provider = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of(), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60));
        var principal = new Principal(userId, CredentialType.SESSION, Set.of(), Set.of(), false);
        assertThat(provider.accessToken(gatewayB, principal)).isEqualTo("same-access");
        try (var locked = first.getConnection()) {
            locked.setAutoCommit(false);
            try (var statement = locked.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
                statement.setString(1, userId);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            try {
                long started = System.nanoTime();
                for (int i = 0; i < 8; i++) {
                    assertThatThrownBy(() -> provider.resolveDataPlaneAccessToken(gatewayA, principal, null, () -> {}))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                            .satisfies(error -> assertThat(((icu.funkye.clever.mcp.McpServiceException) error).code())
                                    .isEqualTo(-32004));
                }
                assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(2));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(reads).hasValue(2);
            } finally {
                locked.rollback();
            }
        }
        writer.saveToken(successor);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (true) {
            try (var credential = provider.resolveDataPlaneAccessToken(gatewayA, principal, null, () -> {})) {
                assertThat(credential.accessToken()).isEqualTo("same-access");
                credential.check();
                break;
            } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
        }
        assertThat(deletes).hasValue(0);
        var stored = reader.findToken(gatewayId, userId).orElseThrow();
        assertThat(stored.issuer()).isEqualTo(successor.issuer());
        assertThat(stored.accessToken()).isEqualTo(successor.accessToken());
        assertThat(stored.endpointBinding()).isEqualTo(successor.endpointBinding());
        writer.saveToken(original);
    }

    private static void exerciseSnapshotUserExchangeRevision(
            JdbcGatewayOAuthStore writer, JdbcGatewayOAuthStore reader, String gatewayId, String userId)
            throws Exception {
        var previous = reader.findToken(gatewayId, userId).orElseThrow();
        var exchanges = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] body = ("{\"access_token\":\"exchange-" + exchanges.incrementAndGet()
                                + "\",\"expires_in\":3600}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var json = JsonMapper.builderWithJackson2Defaults().build();
            var auth = json.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("token_url", root + "/token")
                    .put("authorization_url", root + "/authorize")
                    .put("redirect_uri", root + "/callback")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var config = json.createObjectNode()
                    .put("grant_type", "token-exchange")
                    .put("subject_token_source", "user_oauth_token")
                    .put("token_url", root + "/token")
                    .put("target_audience", "https://audience.example/mcp")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            var authGateway = new GatewayRecord(
                    gatewayId,
                    "gateway",
                    root + "/mcp",
                    "STREAMABLEHTTP",
                    "oauth",
                    auth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    userId,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            var exchangeGateway = new GatewayRecord(
                    gatewayId,
                    "gateway",
                    root + "/mcp",
                    "STREAMABLEHTTP",
                    "oauth",
                    config,
                    true,
                    Visibility.PRIVATE,
                    null,
                    userId,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            long now = Instant.now().getEpochSecond();
            var subject = GatewayOAuthTokenProviderTest.bound(
                    authGateway,
                    new GatewayOAuthToken(
                            gatewayId, userId, "same-subject", "refresh", "Bearer", now + 3600, List.of(), now, now));
            writer.saveToken(subject);
            var principal = new Principal(userId, CredentialType.SESSION, Set.of(), Set.of(), false);
            try (var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    reader,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60))) {
                GatewayOAuthTokenProvider.ResolvedAccessToken held = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (held == null) {
                    try {
                        held = provider.resolveDataPlaneAccessToken(authGateway, principal, null, () -> {});
                    } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                try (var authorization = held;
                        var first = provider.resolveDataPlaneAccessToken(exchangeGateway, principal, null, () -> {})) {
                    assertThat(first.accessToken()).isEqualTo("exchange-1");
                    writer.saveToken(subject);
                    provider.markDataPlaneRejectedUserToken(authorization);
                    assertThatThrownBy(first::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    GatewayOAuthTokenProvider.ResolvedAccessToken successor = null;
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (successor == null) {
                        try {
                            var candidate =
                                    provider.resolveDataPlaneAccessToken(exchangeGateway, principal, null, () -> {});
                            try {
                                // A concurrent rejection reload may invalidate the old cache cell after
                                // resolution. The dispatch fence must reject it, then a fresh lookup recovers.
                                candidate.check();
                                successor = candidate;
                            } catch (icu.funkye.clever.mcp.McpServiceException stale) {
                                candidate.close();
                                throw stale;
                            }
                        } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(10);
                        }
                    }
                    try (var accepted = successor) {
                        assertThat(accepted.accessToken()).isEqualTo("exchange-2");
                    }
                    assertThat(exchanges).hasValue(2);
                }
            }
        } finally {
            server.stop(0);
            writer.saveToken(previous);
        }
    }

    private static GatewayRecord issuerGateway(String gatewayId, String userId, tools.jackson.databind.JsonNode oauth) {
        return new GatewayRecord(
                gatewayId,
                "gateway",
                "https://resource.example/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                userId,
                Map.of(),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
    }

    private static void exerciseSnapshotRefreshDuringRealSqlLock(
            HikariDataSource first,
            JdbcGatewayOAuthStore writer,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId)
            throws Exception {
        GatewayOAuthToken original = reader.findToken(gatewayId, userId).orElseThrow();
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var upstreamCalls = new AtomicInteger();
        var refreshCalls = new AtomicInteger();
        var invalidGrant = new java.util.concurrent.atomic.AtomicBoolean();
        var raceRefresh = new java.util.concurrent.atomic.AtomicBoolean();
        var tokenEntered = new CountDownLatch(1);
        var allowInvalidGrant = new CountDownLatch(1);
        var raceEntered = new CountDownLatch(1);
        var allowRace = new CountDownLatch(1);
        var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                var request = json.readTree(exchange.getRequestBody().readAllBytes());
                var responseObject = json.createObjectNode().put("jsonrpc", "2.0");
                responseObject.set("id", request.path("id"));
                var result = responseObject.putObject("result").put("resultType", "complete");
                result.putArray("content");
                byte[] response = json.writeValueAsBytes(responseObject);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/token", exchange -> {
            try (exchange) {
                refreshCalls.incrementAndGet();
                if (raceRefresh.get()) {
                    raceEntered.countDown();
                    try {
                        if (!allowRace.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                }
                if (invalidGrant.get()) {
                    tokenEntered.countDown();
                    try {
                        if (!allowInvalidGrant.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                }
                byte[] body = (invalidGrant.get()
                                ? "{\"error\":\"invalid_grant\"}"
                                : "{\"access_token\":\"new-access\",\"expires_in\":3600}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(invalidGrant.get() ? 400 : 200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = json.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var gateway = new GatewayRecord(
                    gatewayId,
                    "gateway",
                    root + "/mcp",
                    "STREAMABLEHTTP",
                    "oauth",
                    oauth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    userId,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            long now = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId, userId, "old-access", "refresh", "Bearer", now + 120, List.of(), now, now)));
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var refreshLeases = new AtomicInteger();
            var leaseStarted = new CountDownLatch(1);
            var wrapped = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("tryAcquireRefreshLease")) {
                            refreshLeases.incrementAndGet();
                            leaseStarted.countDown();
                        }
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    wrapped,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            var principal = new Principal(userId, CredentialType.SESSION, Set.of(), Set.of(), false);
            var snapshot =
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
            var fast = new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
            var governanceStore =
                    (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                            GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                            new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                            (proxy, method, args) -> {
                                throw new AssertionError("unexpected governance store access");
                            });
            try (var client = new McpUpstreamClient(
                            ApacheHttpTestClients.bounded(),
                            Duration.ofSeconds(5),
                            64 * 1024,
                            policy,
                            provider,
                            icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                            icu.funkye.clever.observability.TelemetryTracer.disabled(),
                            PerUserCredentialProvider.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                            new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore));
                    var lock = first.getConnection()) {
                lock.setAutoCommit(false);
                try (var query = lock.prepareStatement(
                        "SELECT gateway_id FROM clever_oauth_token WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
                    query.setString(1, gatewayId);
                    query.setString(2, userId);
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                }
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try (var ready = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                            assertThat(ready.accessToken()).isEqualTo("old-access");
                            break;
                        } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(10);
                        }
                    }
                    var inbound = new icu.funkye.clever.routing.GatewayRequest(
                                    "POST", "/mcp", null, Map.of(), new byte[0], null)
                            .withPrincipal(principal);
                    assertThat(leaseStarted.await(5, TimeUnit.SECONDS)).isTrue();
                    try (var concurrent = Executors.newVirtualThreadPerTaskExecutor()) {
                        var work = new java.util.ArrayList<java.util.concurrent.Future<String>>();
                        for (int i = 0; i < 100; i++) {
                            work.add(concurrent.submit(() -> {
                                try (var current =
                                        provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                                    current.check();
                                    return current.accessToken();
                                }
                            }));
                        }
                        for (var call : work)
                            assertThat(call.get(2, TimeUnit.SECONDS)).isEqualTo("old-access");
                    }
                    assertThat(refreshLeases).hasValue(1);
                    long started = System.nanoTime();
                    client.invoke(
                            gateway, "tools/call", "echo", json.createObjectNode(), inbound, null, () -> {}, fast);
                    assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(2));
                    assertThat(upstreamCalls).hasValue(1);
                    assertThat(refreshCalls).hasValue(0);
                } finally {
                    lock.rollback();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!reader.findToken(gatewayId, userId)
                        .orElseThrow()
                        .accessToken()
                        .equals("new-access")) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
                assertThat(refreshCalls).hasValue(1);
            }
            long raceNow = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "same-race-token",
                            "old-refresh",
                            "Bearer",
                            raceNow + 120,
                            List.of(),
                            raceNow,
                            raceNow)));
            var publicationAttempted = new CountDownLatch(1);
            var publicationResult = new java.util.concurrent.atomic.AtomicReference<Boolean>();
            var raceStore = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(reader, args);
                            if (method.getName().equals("saveRefreshedToken")) {
                                publicationResult.set((Boolean) result);
                                publicationAttempted.countDown();
                            }
                            return result;
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            raceRefresh.set(true);
            var raceProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    raceStore,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            long raceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            GatewayOAuthTokenProvider.ResolvedAccessToken stale;
            while (true) {
                try {
                    stale = raceProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {});
                    break;
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(raceDeadline);
                    Thread.sleep(10);
                }
            }
            var staleLease = stale;
            try (staleLease) {
                assertThat(raceEntered.await(5, TimeUnit.SECONDS)).isTrue();
                writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                        gateway,
                        new GatewayOAuthToken(
                                gatewayId,
                                userId,
                                "same-race-token",
                                "successor-refresh",
                                "Bearer",
                                raceNow + 3600,
                                List.of(),
                                raceNow,
                                raceNow)));
                String successorRevision =
                        reader.findToken(gatewayId, userId).orElseThrow().storageRevision();
                allowRace.countDown();
                assertThat(publicationAttempted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(publicationResult.get()).isFalse();
                raceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        staleLease.check();
                    } catch (icu.funkye.clever.mcp.McpServiceException fenced) {
                        break;
                    }
                    assertThat(System.nanoTime()).isLessThan(raceDeadline);
                    Thread.sleep(10);
                }
                var survivor = reader.findToken(gatewayId, userId).orElseThrow();
                assertThat(survivor.accessToken()).isEqualTo("same-race-token");
                assertThat(survivor.refreshToken()).isEqualTo("successor-refresh");
                assertThat(survivor.storageRevision()).isEqualTo(successorRevision);
            }
            raceRefresh.set(false);
            long expiredAt = Instant.now().getEpochSecond() - 1;
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId, userId, "expired-access", "refresh", "Bearer", expiredAt, List.of(), now, now)));
            var expiredRefreshStarted = new CountDownLatch(1);
            var expiredStore = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("tryAcquireRefreshLease")) expiredRefreshStarted.countDown();
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var expiredProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    expiredStore,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            try (var client = new McpUpstreamClient(
                            ApacheHttpTestClients.bounded(),
                            Duration.ofSeconds(5),
                            64 * 1024,
                            policy,
                            expiredProvider,
                            icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                            icu.funkye.clever.observability.TelemetryTracer.disabled(),
                            PerUserCredentialProvider.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                            new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore));
                    var lock = first.getConnection()) {
                lock.setAutoCommit(false);
                try (var query = lock.prepareStatement(
                        "SELECT gateway_id FROM clever_oauth_token WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
                    query.setString(1, gatewayId);
                    query.setString(2, userId);
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                    }
                }
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (expiredRefreshStarted.getCount() > 0) {
                        assertThatThrownBy(() ->
                                        expiredProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {}))
                                .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                    var inbound = new icu.funkye.clever.routing.GatewayRequest(
                                    "POST", "/mcp", null, Map.of(), new byte[0], null)
                            .withPrincipal(principal);
                    long started = System.nanoTime();
                    assertThatThrownBy(() -> client.invoke(
                                    gateway,
                                    "tools/call",
                                    "echo",
                                    json.createObjectNode(),
                                    inbound,
                                    null,
                                    () -> {},
                                    fast))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                            .satisfies(error -> assertThat(((icu.funkye.clever.mcp.McpServiceException) error).code())
                                    .isEqualTo(-32001));
                    assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(2));
                    assertThat(upstreamCalls).hasValue(1);
                } finally {
                    lock.rollback();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!reader.findToken(gatewayId, userId)
                        .orElseThrow()
                        .accessToken()
                        .equals("new-access")) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            invalidGrant.set(true);
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId, userId, "same-access", "refresh", "Bearer", now + 120, List.of(), now, now)));
            var deleteAttempted = new CountDownLatch(1);
            var rejectDeletes = new java.util.concurrent.atomic.AtomicBoolean(true);
            var failingDelete = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (rejectDeletes.get()
                                && (method.getName().equals("deleteTokenIfRefreshLease")
                                        || method.getName().equals("deleteTokenIfCurrent"))) {
                            if (method.getName().equals("deleteTokenIfRefreshLease")) deleteAttempted.countDown();
                            throw new java.sql.SQLTransientConnectionException("database unavailable", "08006");
                        }
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var deniedProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    failingDelete,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            try (var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    deniedProvider,
                    icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                    icu.funkye.clever.observability.TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore))) {
                GatewayOAuthTokenProvider.ResolvedAccessToken held;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        held = deniedProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {});
                        break;
                    } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                var heldToken = held;
                try (heldToken) {
                    assertThat(tokenEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    var inbound = new icu.funkye.clever.routing.GatewayRequest(
                                    "POST", "/mcp", null, Map.of(), new byte[0], null)
                            .withPrincipal(principal);
                    client.invoke(
                            gateway, "tools/call", "echo", json.createObjectNode(), inbound, null, () -> {}, fast);
                    assertThat(upstreamCalls).hasValue(2);
                    allowInvalidGrant.countDown();
                    assertThat(deleteAttempted.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(heldToken::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    assertThatThrownBy(() -> deniedProvider.accessToken(gateway, principal))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    assertThatThrownBy(() -> deniedProvider.readStoredAuthorizationCodeToken(gateway, principal))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    assertThatThrownBy(() -> client.invoke(
                                    gateway,
                                    "tools/call",
                                    "echo",
                                    json.createObjectNode(),
                                    inbound,
                                    null,
                                    () -> {},
                                    fast))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    assertThat(upstreamCalls).hasValue(2);
                    assertThat(reader.findToken(gatewayId, userId).orElseThrow().accessToken())
                            .isEqualTo("same-access");
                    // A concurrent callback may return the same token text; its encrypted revision is different.
                    long next = Instant.now().getEpochSecond();
                    writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                            gateway,
                            new GatewayOAuthToken(
                                    gatewayId,
                                    userId,
                                    "same-access",
                                    "new-refresh",
                                    "Bearer",
                                    next + 3600,
                                    List.of(),
                                    next,
                                    next)));
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        try (var fresh =
                                deniedProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                            fresh.check();
                            break;
                        } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                            assertThat(System.nanoTime()).isLessThan(deadline);
                            Thread.sleep(20);
                        }
                    }
                    client.invoke(
                            gateway, "tools/call", "echo", json.createObjectNode(), inbound, null, () -> {}, fast);
                    assertThat(upstreamCalls).hasValue(3);
                }
            }
            long retryNow = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "retry-delete",
                            "refresh",
                            "Bearer",
                            retryNow + 120,
                            List.of(),
                            retryNow,
                            retryNow)));
            var recoveryFailures = new AtomicInteger();
            var recoveryStore = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (rejectDeletes.get()
                                && (method.getName().equals("deleteTokenIfRefreshLease")
                                        || method.getName().equals("deleteTokenIfCurrent"))) {
                            recoveryFailures.incrementAndGet();
                            throw new java.sql.SQLTransientConnectionException("database unavailable", "08006");
                        }
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var recoveryProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    recoveryStore,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            long retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (recoveryFailures.get() == 0) {
                try (var ignored = recoveryProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                    // No MCP dispatch; permit the asynchronous refresh to observe invalid_grant.
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    assertThat(pending.code()).isEqualTo(-32001);
                }
                assertThat(System.nanoTime()).isLessThan(retryDeadline);
                Thread.sleep(10);
            }
            assertThat(reader.findToken(gatewayId, userId)).isPresent();
            rejectDeletes.set(false);
            // Do not issue any more requests for this user: background maintenance retries the durable delete.
            retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (reader.findToken(gatewayId, userId).isPresent()) {
                assertThat(System.nanoTime()).isLessThan(retryDeadline);
                Thread.sleep(20);
            }
            long noRefreshNow = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "no-refresh",
                            null,
                            "Bearer",
                            noRefreshNow + 120,
                            List.of(),
                            noRefreshNow,
                            noRefreshNow)));
            var noRefreshAttempts = new AtomicInteger();
            var noRefreshStore = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("tryAcquireRefreshLease")) noRefreshAttempts.incrementAndGet();
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var noRefreshProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    noRefreshStore,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var token = noRefreshProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                    assertThat(token.accessToken()).isEqualTo("no-refresh");
                    break;
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            int endpointCount = refreshCalls.get();
            for (int i = 0; i < 100; i++) {
                try (var token = noRefreshProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                    token.check();
                }
                Thread.sleep(15);
            }
            assertThat(noRefreshAttempts).hasValue(0);
            assertThat(refreshCalls).hasValue(endpointCount);
            long alreadyExpired = Instant.now().getEpochSecond() - 1;
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "expired-no-refresh",
                            null,
                            "Bearer",
                            alreadyExpired,
                            List.of(),
                            alreadyExpired,
                            alreadyExpired)));
            var expiredNoRefreshProvider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    noRefreshStore,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(180));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    expiredNoRefreshProvider
                            .resolveDataPlaneAccessToken(gateway, principal, null, () -> {})
                            .close();
                    throw new AssertionError("expired token was accepted");
                } catch (icu.funkye.clever.mcp.McpServiceException denied) {
                    assertThat(denied.code()).isEqualTo(-32001);
                    if (denied.getMessage().contains("access token expired")) break;
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
            }
            assertThat(noRefreshAttempts).hasValue(0);
            assertThat(refreshCalls).hasValue(endpointCount);
            long successorNow = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "expired-no-refresh",
                            null,
                            "Bearer",
                            successorNow + 3600,
                            List.of(),
                            successorNow,
                            successorNow)));
            String successorRevision =
                    reader.findToken(gatewayId, userId).orElseThrow().storageRevision();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (true) {
                try (var token =
                        expiredNoRefreshProvider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                    assertThat(token.userToken().storageRevision()).isEqualTo(successorRevision);
                    token.check();
                    break;
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    assertThat(pending.code()).isEqualTo(-32001);
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(20);
                }
            }
            assertThat(noRefreshAttempts).hasValue(0);
            assertThat(refreshCalls).hasValue(endpointCount);
        } finally {
            allowInvalidGrant.countDown();
            allowRace.countDown();
            server.stop(0);
            serverExecutor.close();
            writer.saveToken(original);
        }
    }

    private static void exerciseCorruptCiphertext(
            HikariDataSource dataSource,
            JdbcGatewayOAuthStore writer,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId)
            throws Exception {
        GatewayOAuthToken original = reader.findToken(gatewayId, userId).orElseThrow();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                reader::findToken, Duration.ofSeconds(2), 10, ignored -> true);
        cache.find(gatewayId, userId);
        var pinned = cache.findAndPinNonBlocking(gatewayId, userId, ignored -> true);
        var lease = pinned.orElseThrow().lease();
        try {
            try (var connection = dataSource.getConnection();
                    var update = connection.prepareStatement(
                            "UPDATE clever_oauth_token SET access_token_enc=? WHERE gateway_id=? AND user_id=?")) {
                update.setString(1, "invalid-ciphertext");
                update.setString(2, gatewayId);
                update.setString(3, userId);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            Thread.sleep(1_050);
            cache.findNonBlocking(gatewayId, userId);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!cache.servedDuringStoreFailure(gatewayId, userId, original)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            assertThat(cache.servedDuringStoreFailure(gatewayId, userId, original, true))
                    .isFalse();
            assertThatThrownBy(() -> cache.findNonBlocking(gatewayId, userId))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            assertThatThrownBy(lease::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            writer.saveToken(original);
            Thread.sleep(2_100);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    if (cache.findNonBlocking(gatewayId, userId).isPresent()) break;
                } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                    // Recovery reload is asynchronous.
                }
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            // Re-encryption creates a distinct durable revision, even for the same token text.
            assertThatThrownBy(lease::check).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
            try (var currentLease = cache.findAndPinNonBlocking(gatewayId, userId, ignored -> true)
                    .orElseThrow()
                    .lease()) {
                currentLease.check();
            }
        } finally {
            writer.saveToken(original);
            lease.close();
        }
    }

    private static void exerciseNonBlockingReadDuringRealSqlLock(
            HikariDataSource first,
            HikariDataSource second,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId)
            throws Exception {
        var entered = new CountDownLatch(1);
        var loads = new AtomicInteger();
        var cache = new GatewayOAuthCredentialCache<GatewayOAuthToken>(
                (gateway, user) -> {
                    loads.incrementAndGet();
                    try (var connection = second.getConnection()) {
                        connection.setAutoCommit(false);
                        try (var statement =
                                connection.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
                            statement.setString(1, user);
                            entered.countDown();
                            try (var rows = statement.executeQuery()) {
                                assertThat(rows.next()).isTrue();
                            }
                        } finally {
                            connection.rollback();
                        }
                    }
                    return reader.findToken(gateway, user);
                },
                Duration.ofSeconds(4),
                10,
                token -> !GatewayOAuthTokenProvider.hasExpired(
                        token, Instant.now().getEpochSecond()));
        try (var locked = first.getConnection()) {
            locked.setAutoCommit(false);
            try (var statement = locked.prepareStatement("SELECT id FROM clever_user WHERE id=? FOR UPDATE")) {
                statement.setString(1, userId);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            try {
                long started = System.nanoTime();
                assertThatThrownBy(() -> cache.findNonBlocking(gatewayId, userId))
                        .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                        .hasMessageContaining("retry");
                assertThat(System.nanoTime() - started).isLessThan(TimeUnit.SECONDS.toNanos(2));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 8; i++) {
                    assertThatThrownBy(() -> cache.findNonBlocking(gatewayId, userId))
                            .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                }
                assertThat(loads).hasValue(1);
            } finally {
                locked.rollback();
            }
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            try {
                var value = cache.findNonBlocking(gatewayId, userId);
                if (value.isPresent()) {
                    assertThat(value.orElseThrow().accessToken()).isEqualTo("access");
                    break;
                }
            } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                // Retry after the in-flight database query completes.
            }
            assertThat(System.nanoTime()).isLessThan(until);
            Thread.sleep(10);
        }
        assertThat(loads).hasValue(1);
    }

    private static void exerciseExpiredLeasePublication(
            HikariDataSource dataSource, SecretCipher cipher, String gatewayId, String userId) throws Exception {
        var clock = new MutableClock(1_000);
        var store = new JdbcGatewayOAuthStore(dataSource, cipher, clock);
        String issuer = "https://issuer.invalid";
        String audience = "a".repeat(64);
        String exchangeKey = "b".repeat(64);
        try {
            store.saveToken(new GatewayOAuthToken(
                    gatewayId, userId, issuer, "old", "refresh", "Bearer", 5_000L, List.of(), 1_000, 1_000));
            assertThat(store.tryAcquireRefreshLease(gatewayId, userId, "user-lease", 1_000, 1_001))
                    .isTrue();
            assertThat(store.tryAcquireExchangeLease(
                            gatewayId, userId, audience, exchangeKey, "exchange-lease", 1_000, 1_001))
                    .isTrue();
            assertThat(store.tryAcquireRegistrationLease(gatewayId, issuer, "dcr-lease", 1_000, 1_001))
                    .isTrue();
            clock.seconds.set(1_002);
            var refreshed = new GatewayOAuthToken(
                    gatewayId, userId, issuer, "stale", "refresh", "Bearer", 5_000L, List.of(), 1_000, 1_000);
            assertThat(store.saveRefreshedToken(refreshed, "user-lease")).isFalse();
            assertThat(store.deleteTokenIfRefreshLease(gatewayId, userId, "user-lease", 1_000))
                    .isFalse();
            assertThat(store.findToken(gatewayId, userId).orElseThrow().accessToken())
                    .isEqualTo("old");
            var exchanged = new GatewayOAuthExchangeToken(
                    gatewayId, userId, audience, exchangeKey, "stale", 5_000, 1_000, 1_000);
            assertThat(store.saveExchangeTokenIfLease(exchanged, "exchange-lease"))
                    .isFalse();
            assertThat(store.findExchangeToken(gatewayId, userId, audience, exchangeKey))
                    .isEmpty();
            var registered = new RegisteredOAuthClient(
                    gatewayId,
                    issuer,
                    "stale-client",
                    "secret",
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    "client_secret_basic",
                    null,
                    null,
                    null,
                    1_000,
                    1_000);
            assertThat(store.saveRegisteredClientIfRegistrationLease(registered, "dcr-lease"))
                    .isFalse();
            assertThat(store.findRegisteredClient(gatewayId, issuer)).isEmpty();
        } finally {
            store.releaseRefreshLease(gatewayId, userId, "user-lease");
            store.releaseExchangeLease(gatewayId, userId, audience, exchangeKey, "exchange-lease");
            store.releaseRegistrationLease(gatewayId, issuer, "dcr-lease");
        }
        clock.seconds.set(1_000);
        assertThat(store.tryAcquireRefreshLease(gatewayId, userId, "waiting-lease", 1_000, 1_001))
                .isTrue();
        try (var connection = dataSource.getConnection();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement(
                    "SELECT refresh_lease_id FROM clever_oauth_token WHERE gateway_id=? AND user_id=? FOR UPDATE")) {
                statement.setString(1, gatewayId);
                statement.setString(2, userId);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
            }
            var started = new CountDownLatch(1);
            var waiting = executor.submit(() -> {
                started.countDown();
                return store.saveRefreshedToken(
                        new GatewayOAuthToken(
                                gatewayId, userId, issuer, "late", "refresh", "Bearer", 5_000L, List.of(), 1_000,
                                1_000),
                        "waiting-lease");
            });
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(100);
                assertThat(waiting.isDone()).isFalse();
                clock.seconds.set(1_002);
            } finally {
                connection.commit();
            }
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isFalse();
            assertThat(store.findToken(gatewayId, userId).orElseThrow().accessToken())
                    .isEqualTo("old");
        } finally {
            store.releaseRefreshLease(gatewayId, userId, "waiting-lease");
        }
    }

    private static final class MutableClock extends Clock {
        final AtomicLong seconds;

        MutableClock(long seconds) {
            this.seconds = new AtomicLong(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(seconds.get());
        }
    }

    private static void exerciseSnapshot401WithConcurrentAuthorization(
            JdbcGatewayOAuthStore writer,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId,
            boolean second401)
            throws Exception {
        GatewayOAuthToken original = reader.findToken(gatewayId, userId).orElseThrow();
        var firstReceived = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var leaseEntered = new CountDownLatch(1);
        var releaseLease = new CountDownLatch(1);
        var refreshFinished = new CountDownLatch(1);
        var deleteEntered = new CountDownLatch(1);
        var deleteFinished = new CountDownLatch(1);
        var releaseDelete = new CountDownLatch(1);
        var releaseReads = new CountDownLatch(1);
        var blockLease = new java.util.concurrent.atomic.AtomicBoolean();
        var blockDelete = new java.util.concurrent.atomic.AtomicBoolean();
        var blockReads = new java.util.concurrent.atomic.AtomicBoolean();
        var calls = new AtomicInteger();
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var httpThreads = Executors.newVirtualThreadPerTaskExecutor();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(httpThreads);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                var request = json.readTree(exchange.getRequestBody().readAllBytes());
                int attempt = calls.incrementAndGet();
                if (attempt == 1) {
                    firstReceived.countDown();
                    if (second401 && !releaseFirst.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("first response timed out");
                    if (!second401) blockLease.set(true);
                    exchange.sendResponseHeaders(401, -1);
                } else if (second401) {
                    blockDelete.set(true);
                    exchange.sendResponseHeaders(401, -1);
                } else {
                    var body = json.createObjectNode().put("jsonrpc", "2.0");
                    body.set("id", request.path("id"));
                    body.putObject("result").put("resultType", "complete").putArray("content");
                    byte[] payload = json.writeValueAsBytes(body);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        });
        var callbackTokens = new AtomicInteger();
        server.createContext("/token", exchange -> {
            try (exchange) {
                callbackTokens.incrementAndGet();
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(form).contains("grant_type=authorization_code").contains("code=callback-code");
                byte[] payload =
                        "{\"access_token\":\"same-access\",\"refresh_token\":\"successor-refresh\",\"token_type\":\"Bearer\",\"expires_in\":3600}"
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = json.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("redirect_uri", root + "/callback")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var gateway = new GatewayRecord(
                    gatewayId,
                    "gateway",
                    root + "/mcp",
                    "STREAMABLEHTTP",
                    "oauth",
                    oauth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    userId,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            long now = Instant.now().getEpochSecond();
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "same-access",
                            "first-refresh",
                            "Bearer",
                            now + 3600,
                            List.of(),
                            now,
                            now)));
            String firstRevision =
                    reader.findToken(gatewayId, userId).orElseThrow().storageRevision();
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        boolean leasing = blockLease.get() && method.getName().equals("tryAcquireRefreshLease");
                        boolean deleting = blockDelete.get() && method.getName().equals("deleteTokenIfCurrent");
                        boolean reading = blockReads.get()
                                && method.getName().equals("findToken")
                                && Thread.currentThread().getName().startsWith("clever-oauth-snapshot-");
                        if (leasing) leaseEntered.countDown();
                        if (deleting) deleteEntered.countDown();
                        if (leasing && !releaseLease.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("refresh lease timed out");
                        if (deleting && !releaseDelete.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("conditional delete timed out");
                        if (reading && !releaseReads.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("background read timed out");
                        try {
                            return method.invoke(reader, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (deleting) deleteFinished.countDown();
                            if (method.getName().equals("releaseRefreshLease")
                                    || method.getName().equals("saveRefreshedToken")) refreshFinished.countDown();
                        }
                    });
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            var principal = new Principal(userId, CredentialType.SESSION, Set.of(), Set.of(), false);
            var snapshot =
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
            var fast = new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
            var governanceStore =
                    (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                            GatewayOAuthCredentialCacheCrossDatabaseTest.class.getClassLoader(),
                            new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                            (proxy, method, args) -> {
                                throw new AssertionError("unexpected governance store access");
                            });
            var inbound = new icu.funkye.clever.routing.GatewayRequest(
                            "POST", "/mcp", null, Map.of(), new byte[0], null)
                    .withPrincipal(principal);
            try (provider;
                    var executor = Executors.newVirtualThreadPerTaskExecutor();
                    var client = new McpUpstreamClient(
                            ApacheHttpTestClients.bounded(),
                            Duration.ofSeconds(5),
                            64 * 1024,
                            policy,
                            provider,
                            icu.funkye.clever.observability.PlatformRuntimeMetrics.disabled(),
                            icu.funkye.clever.observability.TelemetryTracer.disabled(),
                            PerUserCredentialProvider.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                            icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                            new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore))) {
                awaitSnapshotRevision(provider, gateway, principal, firstRevision);
                var request = executor.submit(() -> {
                    try {
                        client.invoke(
                                gateway, "tools/call", "echo", json.createObjectNode(), inbound, null, () -> {}, fast);
                        return (Throwable) null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });
                try {
                    assertThat(firstReceived.await(5, TimeUnit.SECONDS)).isTrue();
                    String rejectedRevision = firstRevision;
                    if (second401) {
                        writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                                gateway,
                                new GatewayOAuthToken(
                                        gatewayId,
                                        userId,
                                        "same-access",
                                        "second-refresh",
                                        "Bearer",
                                        now + 3600,
                                        List.of(),
                                        now,
                                        now)));
                        rejectedRevision = reader.findToken(gatewayId, userId)
                                .orElseThrow()
                                .storageRevision();
                        assertThat(rejectedRevision).isNotEqualTo(firstRevision);
                        var invalidate = GatewayOAuthTokenProvider.class.getDeclaredMethod(
                                "invalidateUserToken", String.class, String.class);
                        invalidate.setAccessible(true);
                        invalidate.invoke(provider, gatewayId, userId);
                        awaitSnapshotRevision(provider, gateway, principal, rejectedRevision);
                        blockReads.set(true);
                        releaseFirst.countDown();
                        assertThat(deleteEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    } else {
                        assertThat(leaseEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    }
                    Throwable failure = request.get(2, TimeUnit.SECONDS);
                    assertThat(failure).isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class);
                    var outcome = (icu.funkye.clever.mcp.McpServiceException) failure;
                    assertThat(outcome.code()).isEqualTo(-32003);
                    assertThat(outcome.data()
                                    .path(second401 ? "second_response_received" : "second_attempt_not_dispatched")
                                    .asBoolean())
                            .isTrue();
                    assertThat(outcome.data().path("retryable").asBoolean(true)).isFalse();
                    assertThat(calls).hasValue(second401 ? 2 : 1);
                    if (second401) {
                        var start = provider.beginAuthorization(gateway, userId);
                        String rawState = java.util.Arrays.stream(
                                        start.authorizationUri().getRawQuery().split("&"))
                                .filter(field -> field.startsWith("state="))
                                .map(field -> java.net.URLDecoder.decode(field.substring(6), StandardCharsets.UTF_8))
                                .findFirst()
                                .orElseThrow();
                        var consumed = provider.consumeAuthorizationState(rawState);
                        provider.completeAuthorization(gateway, consumed, "callback-code");
                        assertThat(callbackTokens).hasValue(1);
                    } else {
                        writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                                gateway,
                                new GatewayOAuthToken(
                                        gatewayId,
                                        userId,
                                        "same-access",
                                        "successor-refresh",
                                        "Bearer",
                                        now + 3600,
                                        List.of(),
                                        now,
                                        now)));
                    }
                    GatewayOAuthToken successor =
                            reader.findToken(gatewayId, userId).orElseThrow();
                    assertThat(successor.storageRevision()).isNotEqualTo(rejectedRevision);
                    releaseLease.countDown();
                    releaseReads.countDown();
                    releaseDelete.countDown();
                    if (second401)
                        assertThat(deleteFinished.await(5, TimeUnit.SECONDS)).isTrue();
                    else assertThat(refreshFinished.await(5, TimeUnit.SECONDS)).isTrue();
                    awaitSnapshotRevision(provider, gateway, principal, successor.storageRevision());
                    var persisted = reader.findToken(gatewayId, userId).orElseThrow();
                    assertThat(persisted.storageRevision()).isEqualTo(successor.storageRevision());
                    assertThat(persisted.refreshToken()).isEqualTo("successor-refresh");
                    assertThat(calls).hasValue(second401 ? 2 : 1);
                } finally {
                    releaseFirst.countDown();
                    releaseLease.countDown();
                    releaseReads.countDown();
                    releaseDelete.countDown();
                }
            }
        } finally {
            releaseFirst.countDown();
            releaseLease.countDown();
            releaseReads.countDown();
            releaseDelete.countDown();
            server.stop(0);
            httpThreads.shutdownNow();
            writer.saveToken(original);
        }
    }

    private static void awaitSnapshotRevision(
            GatewayOAuthTokenProvider provider, GatewayRecord gateway, Principal principal, String revision)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try (var current = provider.resolveDataPlaneAccessToken(gateway, principal, null, () -> {})) {
                if (revision.equals(current.userToken().storageRevision())) return;
            } catch (icu.funkye.clever.mcp.McpServiceException pending) {
                // Wait until the protected snapshot observes the durable authorization.
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static void exerciseConcurrentRefresh(
            JdbcGatewayOAuthStore writer,
            JdbcGatewayOAuthStore reader,
            String gatewayId,
            String userId,
            boolean proactive)
            throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            try {
                calls.incrementAndGet();
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = "{\"access_token\":\"rotated\",\"refresh_token\":\"rotated-refresh\",\"expires_in\":3600}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            long now = Instant.now().getEpochSecond();
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = JsonMapper.builderWithJackson2Defaults()
                    .build()
                    .createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("redirect_uri", root + "/callback")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var gateway = new GatewayRecord(
                    gatewayId,
                    "gateway",
                    root + "/mcp",
                    "STREAMABLEHTTP",
                    "oauth",
                    oauth,
                    true,
                    Visibility.PRIVATE,
                    null,
                    userId,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            writer.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            gatewayId,
                            userId,
                            "expired",
                            "refresh",
                            "Bearer",
                            proactive ? now + 10 : now - 1,
                            List.of(),
                            now - 10,
                            now - 10)));
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient http = HttpClient.newHttpClient();
            var first = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(10),
                    64 * 1024,
                    0,
                    policy,
                    writer,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            var second = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(10),
                    64 * 1024,
                    0,
                    policy,
                    reader,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            var principal = new Principal(userId, CredentialType.SESSION, Set.of(), Set.of(), false);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var a = executor.submit(() -> first.accessToken(gateway, principal));
                var b = executor.submit(() -> second.accessToken(gateway, principal));
                assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo("rotated");
                assertThat(b.get(15, TimeUnit.SECONDS)).isEqualTo("rotated");
            }
            assertThat(calls).hasValue(1);
            assertThat(reader.findToken(gatewayId, userId).orElseThrow().refreshToken())
                    .isEqualTo("rotated-refresh");
        } finally {
            server.stop(0);
        }
    }
}
