package icu.funkye.clever.upstream;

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
import icu.funkye.clever.routing.ForwardedForContext;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamClientTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void closeOnlyClosesInternallyOwnedOAuthProvider() throws Exception {
        var config = icu.funkye.clever.config.CleverConfig.fromSystem();
        var field = McpUpstreamClient.class.getDeclaredField("oauthTokenProvider");
        field.setAccessible(true);
        var ownedClient = new McpUpstreamClient(config, (icu.funkye.clever.oauth.GatewayOAuthStore) null);
        var owned = (GatewayOAuthTokenProvider) field.get(ownedClient);
        ownedClient.close();
        assertThatThrownBy(() -> owned.accessToken(null)).hasMessageContaining("shutting down");
        var shared = new GatewayOAuthTokenProvider(config, null);
        try {
            var client = new McpUpstreamClient(config, shared);
            client.close();
            assertThatThrownBy(() -> shared.accessToken(null)).isInstanceOf(NullPointerException.class);
        } finally {
            shared.close();
        }
    }

    @Test
    void preparedFederatedToolCallOwnsAnIsolatedSingleUseSnapshot() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<tools.jackson.databind.JsonNode> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                received.set(request);
                byte[] payload = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (var client = clientForLoopback()) {
            ObjectNode params = JSON.createObjectNode().put("name", "echo");
            params.putObject("arguments").put("value", "original");
            params.putObject("extra").put("nested", "before");
            params.putObject("_meta").put("io.clever/identity", "forged");
            ObjectNode effective = JSON.createObjectNode();
            effective.putObject("nested").put("value", "validated");
            var prepared = McpUpstreamClient.prepareFederatedToolCall(params, effective);
            ((ObjectNode) params.path("extra")).put("nested", "changed");
            ((ObjectNode) effective.path("nested")).put("value", "changed");
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var result = client.invokePreparedFederatedTool(
                    gateway(server),
                    "echo",
                    prepared,
                    inbound,
                    () -> {
                        ((ObjectNode) params.path("_meta")).put("late", true);
                        ((ObjectNode) effective.path("nested")).put("value", "changed-again");
                    },
                    null);
            assertThat(result.path("resultType").asText()).isEqualTo("complete");
            assertThat(calls).hasValue(1);
            var forwarded = received.get().path("params");
            assertThat(forwarded.path("arguments").path("nested").path("value").asText())
                    .isEqualTo("validated");
            assertThat(forwarded.path("extra").path("nested").asText()).isEqualTo("before");
            assertThat(forwarded.path("_meta").has("io.clever/identity")).isFalse();
            assertThat(forwarded.path("_meta").has("late")).isFalse();
            assertThat(params.path("_meta").path("io.clever/identity").asText()).isEqualTo("forged");
            assertThat(params.path("_meta").has("io.modelcontextprotocol/protocolVersion"))
                    .isFalse();
            assertThatThrownBy(() -> client.invokePreparedFederatedTool(
                            gateway(server), "echo", prepared, inbound, () -> {}, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already consumed");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void snapshotOAuthColdLookupDoesNotWaitForStorageOrDispatchUpstream() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var corrupt = new java.util.concurrent.atomic.AtomicBoolean();
        var corruptRead = new java.util.concurrent.CountDownLatch(1);
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                byte[] payload = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = JSON.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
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
            var durable = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            durable.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "valid", "refresh", "Bearer", now + 3600, List.of(), now, now)));
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("findToken")) {
                            if (corrupt.get()) {
                                corruptRead.countDown();
                                throw new IllegalArgumentException("invalid encrypted token");
                            }
                            entered.countDown();
                            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                throw new IllegalStateException("timeout");
                        }
                        try {
                            return method.invoke(durable, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var governanceStore =
                    (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                            getClass().getClassLoader(),
                            new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                            (proxy, method, args) -> {
                                throw new AssertionError("unexpected governance store access: " + method.getName());
                            });
            var http = HttpClient.newHttpClient();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60),
                    Duration.ofSeconds(2));
            var snapshot =
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
            var fast = new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
            try (var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    provider,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore))) {
                var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
                var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
                var params = JSON.createObjectNode().putObject("arguments");
                long start = System.nanoTime();
                assertThatThrownBy(() ->
                                client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {}, fast))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32001))
                        .hasMessageContaining("retry");
                assertThat(System.nanoTime() - start).isLessThan(java.util.concurrent.TimeUnit.SECONDS.toNanos(2));
                assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                assertThat(calls).hasValue(0);
                release.countDown();
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(credential.accessToken()).isEqualTo("valid");
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(pending.code()).isEqualTo(-32001);
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                assertThat(client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {}, fast)
                                .path("resultType")
                                .asText())
                        .isEqualTo("complete");
                assertThat(calls).hasValue(1);
                corrupt.set(true);
                Thread.sleep(1_100);
                try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                    // This warm lookup starts background revalidation without an upstream request. It can
                    // succeed before the loader reports corruption, or fail closed when that report wins
                    // the race against the credential pin.
                } catch (McpServiceException deniedDuringPin) {
                    assertThat(deniedDuringPin.code()).isEqualTo(-32001);
                }
                assertThat(corruptRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    } catch (McpServiceException denied) {
                        assertThat(denied.code()).isEqualTo(-32001);
                        break;
                    }
                }
                assertThatThrownBy(() ->
                                client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {}, fast))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(1);
                corrupt.set(false);
                Thread.sleep(2_100);
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {}, fast);
                assertThat(calls).hasValue(2);
            }
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void snapshotUser401DoesNotWaitForJdbcAndCannotDeleteConcurrentSameTokenSuccessor() throws Exception {
        var blockStore = new java.util.concurrent.atomic.AtomicBoolean();
        var blocked = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new AtomicInteger();
        var backingStore = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (calls.incrementAndGet() == 1) {
                    blockStore.set(true);
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                byte[] payload = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            var gateway = snapshotOAuthGateway(server);
            long now = Instant.now().getEpochSecond();
            backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same", "old-refresh", "Bearer", now + 3600, List.of(), now, now)));
            String rejectedRevision =
                    backingStore.findToken("g1", "user-1").orElseThrow().storageRevision();
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (blockStore.get()
                                && (method.getName().equals("findToken")
                                        || method.getName().equals("tryAcquireRefreshLease")
                                        || method.getName().equals("deleteTokenIfCurrent"))) {
                            blocked.countDown();
                            if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                                throw new IllegalStateException("test storage block timed out");
                        }
                        try {
                            return method.invoke(backingStore, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var provider = snapshotOAuthProvider(store);
            var fast = snapshotOAuthFastPath();
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
            try (provider;
                    var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                    var client = snapshotOAuthClient(provider)) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(credential.userToken().storageRevision()).isEqualTo(rejectedRevision);
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                var request = executor.submit(() -> {
                    try {
                        client.invoke(
                                gateway, "tools/call", "echo", JSON.createObjectNode(), inbound, null, () -> {}, fast);
                        return (Throwable) null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });
                try {
                    Throwable failure = request.get(2, java.util.concurrent.TimeUnit.SECONDS);
                    assertThat(failure).isInstanceOf(McpServiceException.class);
                    var outcome = (McpServiceException) failure;
                    assertThat(outcome.code()).isEqualTo(-32003);
                    assertThat(outcome.data().path("first_response_received").asBoolean())
                            .isTrue();
                    assertThat(outcome.data()
                                    .path("second_attempt_not_dispatched")
                                    .asBoolean())
                            .isTrue();
                    assertThat(outcome.data().path("retryable").asBoolean(true)).isFalse();
                    assertThat(blocked.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    assertThat(calls).hasValue(1);
                    var second = executor.submit(() -> {
                        try {
                            client.invoke(
                                    gateway,
                                    "tools/call",
                                    "echo",
                                    JSON.createObjectNode(),
                                    inbound,
                                    null,
                                    () -> {},
                                    fast);
                            return (Throwable) null;
                        } catch (Throwable rejected) {
                            return rejected;
                        }
                    });
                    assertThat(second.get(2, java.util.concurrent.TimeUnit.SECONDS))
                            .isInstanceOf(McpServiceException.class);
                    assertThat(calls)
                            .as("rejected token revision must never be replayed")
                            .hasValue(1);
                    backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                            gateway,
                            new GatewayOAuthToken(
                                    "g1", "user-1", "same", "new-refresh", "Bearer", now + 3600, List.of(), now, now)));
                    var successor = backingStore.findToken("g1", "user-1").orElseThrow();
                    assertThat(successor.storageRevision()).isNotEqualTo(rejectedRevision);
                    release.countDown();
                    deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                            if (successor
                                    .storageRevision()
                                    .equals(credential.userToken().storageRevision())) break;
                        } catch (McpServiceException pending) {
                            // A rejected snapshot remains unavailable until the successor is observed.
                        }
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                    assertThat(backingStore
                                    .findToken("g1", "user-1")
                                    .orElseThrow()
                                    .storageRevision())
                            .isEqualTo(successor.storageRevision());
                    assertThat(client.invoke(
                                            gateway,
                                            "tools/call",
                                            "echo",
                                            JSON.createObjectNode(),
                                            inbound,
                                            null,
                                            () -> {},
                                            fast)
                                    .path("resultType")
                                    .asText())
                            .isEqualTo("complete");
                    assertThat(calls).hasValue(2);
                    assertThat(backingStore
                                    .findToken("g1", "user-1")
                                    .orElseThrow()
                                    .refreshToken())
                            .isEqualTo("new-refresh");
                } finally {
                    release.countDown();
                }
            }
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void snapshotSecond401ReturnsWithoutWaitingForConditionalDeleteAndPreservesNewAuthorization() throws Exception {
        var firstReceived = new java.util.concurrent.CountDownLatch(1);
        var releaseFirst = new java.util.concurrent.CountDownLatch(1);
        var secondReceived = new java.util.concurrent.CountDownLatch(1);
        var deleteEntered = new java.util.concurrent.CountDownLatch(1);
        var deleteFinished = new java.util.concurrent.CountDownLatch(1);
        var releaseStorage = new java.util.concurrent.CountDownLatch(1);
        var blockReads = new java.util.concurrent.atomic.AtomicBoolean();
        var blockDelete = new java.util.concurrent.atomic.AtomicBoolean();
        var calls = new AtomicInteger();
        var backingStore = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (calls.incrementAndGet() == 1) {
                    firstReceived.countDown();
                    if (!releaseFirst.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("first response timed out");
                } else {
                    blockDelete.set(true);
                    secondReceived.countDown();
                }
                exchange.sendResponseHeaders(401, -1);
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
                        "{\"access_token\":\"same\",\"refresh_token\":\"third-refresh\",\"token_type\":\"Bearer\",\"expires_in\":3600}"
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            var gateway = snapshotOAuthGateway(server);
            long now = Instant.now().getEpochSecond();
            backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same", "old-refresh", "Bearer", now + 3600, List.of(), now, now)));
            String firstRevision =
                    backingStore.findToken("g1", "user-1").orElseThrow().storageRevision();
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        boolean deleting = blockDelete.get() && method.getName().equals("deleteTokenIfCurrent");
                        if (deleting) deleteEntered.countDown();
                        if (deleting || (blockReads.get() && method.getName().equals("findToken"))) {
                            if (!releaseStorage.await(10, java.util.concurrent.TimeUnit.SECONDS))
                                throw new IllegalStateException("test storage block timed out");
                        }
                        try {
                            return method.invoke(backingStore, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (deleting) deleteFinished.countDown();
                        }
                    });
            var provider = snapshotOAuthProvider(store);
            var fast = snapshotOAuthFastPath();
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
            try (provider;
                    var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                    var client = snapshotOAuthClient(provider)) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(credential.userToken().storageRevision()).isEqualTo(firstRevision);
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                var request = executor.submit(() -> {
                    try {
                        client.invoke(
                                gateway, "tools/call", "echo", JSON.createObjectNode(), inbound, null, () -> {}, fast);
                        return (Throwable) null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });
                try {
                    assertThat(firstReceived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                            gateway,
                            new GatewayOAuthToken(
                                    "g1",
                                    "user-1",
                                    "same",
                                    "second-refresh",
                                    "Bearer",
                                    now + 3600,
                                    List.of(),
                                    now,
                                    now)));
                    String secondRevision =
                            backingStore.findToken("g1", "user-1").orElseThrow().storageRevision();
                    assertThat(secondRevision).isNotEqualTo(firstRevision);
                    var invalidate = GatewayOAuthTokenProvider.class.getDeclaredMethod(
                            "invalidateUserToken", String.class, String.class);
                    invalidate.setAccessible(true);
                    invalidate.invoke(provider, "g1", "user-1");
                    deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                            if (secondRevision.equals(credential.userToken().storageRevision())) break;
                        } catch (McpServiceException pending) {
                            // Wait for the successor to be observed before allowing the first 401.
                        }
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                    blockReads.set(true);
                    releaseFirst.countDown();
                    assertThat(secondReceived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    assertThat(deleteEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    Throwable failure = request.get(2, java.util.concurrent.TimeUnit.SECONDS);
                    assertThat(failure).isInstanceOf(McpServiceException.class);
                    var outcome = (McpServiceException) failure;
                    assertThat(outcome.code()).isEqualTo(-32003);
                    assertThat(outcome.data().path("second_response_received").asBoolean())
                            .isTrue();
                    assertThat(outcome.data().path("retryable").asBoolean(true)).isFalse();
                    assertThat(calls).hasValue(2);
                    var start = provider.beginAuthorization(gateway, "user-1");
                    String rawState = java.util.Arrays.stream(
                                    start.authorizationUri().getRawQuery().split("&"))
                            .filter(field -> field.startsWith("state="))
                            .map(field -> java.net.URLDecoder.decode(field.substring(6), StandardCharsets.UTF_8))
                            .findFirst()
                            .orElseThrow();
                    var consumed = provider.consumeAuthorizationState(rawState);
                    provider.completeAuthorization(gateway, consumed, "callback-code");
                    assertThat(callbackTokens).hasValue(1);
                    var successor = backingStore.findToken("g1", "user-1").orElseThrow();
                    assertThat(successor.storageRevision()).isNotEqualTo(secondRevision);
                    releaseStorage.countDown();
                    assertThat(deleteFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    assertThat(backingStore
                                    .findToken("g1", "user-1")
                                    .orElseThrow()
                                    .storageRevision())
                            .isEqualTo(successor.storageRevision());
                    assertThat(backingStore
                                    .findToken("g1", "user-1")
                                    .orElseThrow()
                                    .refreshToken())
                            .isEqualTo("third-refresh");
                    assertThat(calls).hasValue(2);
                } finally {
                    releaseFirst.countDown();
                    releaseStorage.countDown();
                }
            }
        } finally {
            releaseFirst.countDown();
            releaseStorage.countDown();
            server.stop(0);
        }
    }

    @Test
    void snapshot401DoesNotDispatchWhenSuccessorLosesRevisionBeforePin() throws Exception {
        var firstReceived = new java.util.concurrent.CountDownLatch(1);
        var releaseFirst = new java.util.concurrent.CountDownLatch(1);
        var retryResolved = new java.util.concurrent.CountDownLatch(1);
        var releaseRetry = new java.util.concurrent.CountDownLatch(1);
        var releaseBackground = new java.util.concurrent.CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var blankRevision = new java.util.concurrent.atomic.AtomicBoolean();
        var guardChecks = new AtomicInteger();
        var calls = new AtomicInteger();
        var backingStore = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
        var blankStore = GatewayOAuthTokenProviderTest.blankRevisionStore(backingStore, new AtomicInteger());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (calls.incrementAndGet() == 1) {
                    firstReceived.countDown();
                    if (!releaseFirst.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("first response timed out");
                    exchange.sendResponseHeaders(401, -1);
                } else {
                    exchange.sendResponseHeaders(500, -1);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        });
        server.start();
        try {
            var gateway = snapshotOAuthGateway(server);
            long now = Instant.now().getEpochSecond();
            backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same", "first-refresh", "Bearer", now + 3600, List.of(), now, now)));
            String firstRevision =
                    backingStore.findToken("g1", "user-1").orElseThrow().storageRevision();
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (armed.get()
                                && method.getName().equals("findToken")
                                && Thread.currentThread().getName().startsWith("clever-oauth-snapshot-")) {
                            if (!releaseBackground.await(10, java.util.concurrent.TimeUnit.SECONDS))
                                throw new IllegalStateException("background read timed out");
                        }
                        try {
                            return method.invoke(
                                    blankRevision.get() && method.getName().equals("findToken")
                                            ? blankStore
                                            : backingStore,
                                    args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var provider = snapshotOAuthProvider(store);
            var fast = snapshotOAuthFastPath();
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
            McpUpstreamClient.PreDispatchAuthorizationCheck guard = () -> {
                if (armed.get() && guardChecks.incrementAndGet() == 2) {
                    retryResolved.countDown();
                    if (!releaseRetry.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("retry guard timed out");
                }
            };
            try (provider;
                    var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
                    var client = snapshotOAuthClient(provider)) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(credential.userToken().storageRevision()).isEqualTo(firstRevision);
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                var request = executor.submit(() -> {
                    try {
                        client.invoke(
                                gateway, "tools/call", "echo", JSON.createObjectNode(), inbound, null, guard, fast);
                        return (Throwable) null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });
                try {
                    assertThat(firstReceived.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                            gateway,
                            new GatewayOAuthToken(
                                    "g1",
                                    "user-1",
                                    "same",
                                    "second-refresh",
                                    "Bearer",
                                    now + 3600,
                                    List.of(),
                                    now,
                                    now)));
                    String secondRevision =
                            backingStore.findToken("g1", "user-1").orElseThrow().storageRevision();
                    assertThat(secondRevision).isNotEqualTo(firstRevision);
                    var invalidate = GatewayOAuthTokenProvider.class.getDeclaredMethod(
                            "invalidateUserToken", String.class, String.class);
                    invalidate.setAccessible(true);
                    invalidate.invoke(provider, "g1", "user-1");
                    deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                            if (secondRevision.equals(credential.userToken().storageRevision())) break;
                        } catch (McpServiceException pending) {
                            // Wait for the successor before the first 401 is observed.
                        }
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                    armed.set(true);
                    releaseFirst.countDown();
                    assertThat(retryResolved.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isTrue();
                    backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                            gateway,
                            new GatewayOAuthToken(
                                    "g1",
                                    "user-1",
                                    "same",
                                    "third-refresh",
                                    "Bearer",
                                    now + 3600,
                                    List.of(),
                                    now,
                                    now)));
                    blankRevision.set(true);
                    invalidate.invoke(provider, "g1", "user-1");
                    var cacheField = GatewayOAuthTokenProvider.class.getDeclaredField("userTokenCache");
                    cacheField.setAccessible(true);
                    var cache = (GatewayOAuthCredentialCache<?>) cacheField.get(provider);
                    deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                    while (true) {
                        try {
                            var cached = cache.findNonBlocking("g1", "user-1");
                            if (cached.isPresent()) {
                                var tokenAccessor =
                                        cached.orElseThrow().getClass().getDeclaredMethod("token");
                                tokenAccessor.setAccessible(true);
                                var token = (GatewayOAuthToken) tokenAccessor.invoke(cached.orElseThrow());
                                if (token.storageRevision() == null) break;
                            }
                        } catch (McpServiceException pending) {
                            // Wait for the replacement to become the active cache entry.
                        }
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                    releaseRetry.countDown();
                    Throwable failure = request.get(5, java.util.concurrent.TimeUnit.SECONDS);
                    assertThat(failure).isInstanceOf(McpServiceException.class);
                    var outcome = (McpServiceException) failure;
                    assertThat(outcome.code()).isEqualTo(-32003);
                    assertThat(outcome.data()
                                    .path("second_attempt_not_dispatched")
                                    .asBoolean())
                            .isTrue();
                    assertThat(outcome.data().path("retryable").asBoolean(true)).isFalse();
                    assertThat(calls).hasValue(1);
                    assertThat(backingStore
                                    .findToken("g1", "user-1")
                                    .orElseThrow()
                                    .refreshToken())
                            .isEqualTo("third-refresh");
                } finally {
                    releaseFirst.countDown();
                    releaseRetry.countDown();
                    releaseBackground.countDown();
                }
            }
        } finally {
            releaseFirst.countDown();
            releaseRetry.countDown();
            releaseBackground.countDown();
            server.stop(0);
        }
    }

    @Test
    void snapshotUserCredentialWithoutRevisionNeverDispatchesAndRecoversAfterValidRevision() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                byte[] response = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var gateway = snapshotOAuthGateway(server);
            var backing = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            backing.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "valid", "refresh", "Bearer", now + 3600, List.of(), now, now)));
            var blank = GatewayOAuthTokenProviderTest.blankRevisionStore(backing, new AtomicInteger());
            var useBlank = new java.util.concurrent.atomic.AtomicBoolean(true);
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        try {
                            return method.invoke(
                                    useBlank.get() && method.getName().equals("findToken") ? blank : backing, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            var provider = snapshotOAuthProvider(store);
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
            try (provider;
                    var client = snapshotOAuthClient(provider)) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var ignored = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        throw new AssertionError("revisionless credential was accepted");
                    } catch (McpServiceException rejected) {
                        if (rejected.getMessage().contains("revision")) break;
                    }
                    assertThat(System.nanoTime()).isLessThan(deadline);
                    Thread.sleep(10);
                }
                assertThatThrownBy(() -> client.invoke(
                                gateway,
                                "tools/call",
                                "echo",
                                JSON.createObjectNode(),
                                inbound,
                                null,
                                () -> {},
                                snapshotOAuthFastPath()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("revision");
                assertThat(calls).hasValue(0);
                useBlank.set(false);
                var invalidate = GatewayOAuthTokenProvider.class.getDeclaredMethod(
                        "invalidateUserToken", String.class, String.class);
                invalidate.setAccessible(true);
                invalidate.invoke(provider, "g1", "user-1");
                deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var credential = provider.resolveDataPlaneAccessToken(gateway, user, null, () -> {})) {
                        assertThat(credential.userToken().storageRevision()).isNotBlank();
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                assertThat(client.invoke(
                                        gateway,
                                        "tools/call",
                                        "echo",
                                        JSON.createObjectNode(),
                                        inbound,
                                        null,
                                        () -> {},
                                        snapshotOAuthFastPath())
                                .path("resultType")
                                .asText())
                        .isEqualTo("complete");
                assertThat(calls).hasValue(1);
            }
        } finally {
            server.stop(0);
        }
    }

    private static GatewayRecord snapshotOAuthGateway(HttpServer server) {
        String root = "http://127.0.0.1:" + server.getAddress().getPort();
        var oauth = JSON.createObjectNode()
                .put("grant_type", "authorization_code")
                .put("authorization_url", root + "/authorize")
                .put("token_url", root + "/token")
                .put("redirect_uri", root + "/callback")
                .put("client_id", "client")
                .put("client_secret", "secret")
                .put("omit_resource", true);
        return new GatewayRecord(
                "g1",
                "gateway",
                root + "/mcp",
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
    }

    private static GatewayOAuthTokenProvider snapshotOAuthProvider(icu.funkye.clever.oauth.GatewayOAuthStore store) {
        return new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(HttpClient.newHttpClient()),
                Duration.ofSeconds(5),
                64 * 1024,
                0,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                store,
                Duration.ofSeconds(300),
                Duration.ofSeconds(60),
                Duration.ofMinutes(1));
    }

    private static McpUpstreamClient.GovernanceFastPath snapshotOAuthFastPath() {
        var snapshot = new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
        return new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
    }

    private static McpUpstreamClient snapshotOAuthClient(GatewayOAuthTokenProvider provider) {
        var governanceStore =
                (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                        McpUpstreamClientTest.class.getClassLoader(),
                        new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                        (proxy, method, args) -> {
                            throw new AssertionError("unexpected governance store access");
                        });
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(HttpClient.newHttpClient()),
                Duration.ofSeconds(5),
                64 * 1024,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                provider,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore));
    }

    @Test
    void delayed401RetriesSameTokenSuccessorWithoutRefreshingOrDeletingIt() throws Exception {
        exerciseSameTokenSuccessorAfter401(false);
    }

    @Test
    void blankRevisionStoreDoesNotReplayOrDeleteSameTokenSuccessorAfter401() throws Exception {
        exerciseSameTokenSuccessorAfter401(true);
    }

    private void exerciseSameTokenSuccessorAfter401(boolean blankRevision) throws Exception {
        var calls = new AtomicInteger();
        var backingStore = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
        var deleteCalls = new AtomicInteger();
        var store = blankRevision
                ? GatewayOAuthTokenProviderTest.blankRevisionStore(backingStore, deleteCalls)
                : backingStore;
        var successor = new AtomicReference<GatewayOAuthToken>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (calls.incrementAndGet() == 1) {
                    backingStore.saveToken(successor.get());
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                byte[] payload = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = JSON.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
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
            long now = Instant.now().getEpochSecond();
            backingStore.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same", "old-refresh", "Bearer", now + 3600, List.of(), now, now)));
            successor.set(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "same", "new-refresh", "Bearer", now + 3600, List.of(), now, now)));
            HttpClient http = HttpClient.newHttpClient();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            try (var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    provider,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    null,
                    null)) {
                var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
                var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
                if (blankRevision) {
                    assertThatThrownBy(() -> client.invoke(
                                    gateway, "tools/call", "echo", JSON.createObjectNode(), inbound, null, () -> {}))
                            .isInstanceOf(McpServiceException.class)
                            .hasMessageContaining("second Tool attempt not dispatched");
                    assertThat(calls).hasValue(1);
                    assertThat(deleteCalls).hasValue(0);
                } else {
                    assertThat(client.invoke(
                                            gateway,
                                            "tools/call",
                                            "echo",
                                            JSON.createObjectNode(),
                                            inbound,
                                            null,
                                            () -> {})
                                    .path("resultType")
                                    .asText())
                            .isEqualTo("complete");
                    assertThat(calls).hasValue(2);
                }
                assertThat(backingStore.findToken("g1", "user-1"))
                        .get()
                        .extracting(GatewayOAuthToken::refreshToken)
                        .isEqualTo("new-refresh");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localOAuthRevocationAfterPreparationPreventsUpstreamDispatch() throws Exception {
        exerciseOAuthRevocationFence(false);
    }

    @Test
    void localOAuthRevocationBeforeSingleAttemptTransportPreventsUpstreamDispatch() throws Exception {
        exerciseOAuthRevocationFence(true);
    }

    @Test
    void snapshotIssuerRotationWithSameTokenRejectsAtFinalTransportFence() throws Exception {
        var calls = new AtomicInteger();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("authorization"));
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                byte[] payload = completeResponse(request.path("id").asText());
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauthA = JSON.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("issuer", "https://issuer-a.example")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            var oauthB = oauthA.deepCopy().put("issuer", "https://issuer-b.example");
            var gatewayA = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
                    "streamable-http",
                    "oauth",
                    oauthA,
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
            var gatewayB = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
                    "streamable-http",
                    "oauth",
                    oauthB,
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
            var store = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            var issuerA = GatewayOAuthTokenProviderTest.bound(
                    gatewayA,
                    new GatewayOAuthToken(
                            "g1",
                            "user-1",
                            "https://issuer-a.example",
                            "same-token",
                            null,
                            "Bearer",
                            now + 3600,
                            List.of(),
                            now,
                            now));
            var issuerB = GatewayOAuthTokenProviderTest.bound(
                    gatewayB,
                    new GatewayOAuthToken(
                            "g1",
                            "user-1",
                            "https://issuer-b.example",
                            "same-token",
                            null,
                            "Bearer",
                            now + 3600,
                            List.of(),
                            now,
                            now));
            store.saveToken(issuerA);
            var http = HttpClient.newHttpClient();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            assertThat(provider.accessToken(gatewayA, user)).isEqualTo("same-token");
            var governanceStore =
                    (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                            getClass().getClassLoader(),
                            new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                            (proxy, method, args) -> {
                                throw new AssertionError("unexpected governance store access");
                            });
            var snapshot =
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
            var fast = new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
            try (var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    provider,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    new icu.funkye.clever.governance.GatewayGovernanceService(governanceStore))) {
                var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
                var params = JSON.createObjectNode().putObject("arguments");
                var checks = new AtomicInteger();
                assertThatThrownBy(() -> client.invoke(
                                gatewayA,
                                "tools/call",
                                "echo",
                                params,
                                inbound,
                                null,
                                () -> {
                                    // The first check occurs before resolution, the second after pinning, and the third
                                    // runs at the actual transport fence immediately before request bytes are sent.
                                    if (checks.incrementAndGet() != 3) return;
                                    store.saveToken(issuerB);
                                    long deadline =
                                            System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
                                    while (true) {
                                        try (var replacement =
                                                provider.resolveDataPlaneAccessToken(gatewayB, user, null, () -> {})) {
                                            assertThat(replacement.accessToken())
                                                    .isEqualTo("same-token");
                                            replacement.check();
                                            break;
                                        } catch (McpServiceException pending) {
                                            assertThat(System.nanoTime()).isLessThan(deadline);
                                            Thread.sleep(10);
                                        }
                                    }
                                },
                                fast))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("snapshot");
                assertThat(checks).hasValue(3);
                assertThat(calls).hasValue(0);
                assertThat(client.invoke(gatewayB, "tools/call", "echo", params, inbound, null, () -> {}, fast)
                                .path("resultType")
                                .asText())
                        .isEqualTo("complete");
                assertThat(calls).hasValue(1);
                assertThat(authorization.get()).isEqualTo("Bearer same-token");
            }
        } finally {
            server.stop(0);
        }
    }

    private void exerciseOAuthRevocationFence(boolean singleAttempt) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("authorization"));
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").put("resultType", "complete").putArray("content");
                byte[] payload = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            ObjectNode oauthConfig = JSON.createObjectNode()
                    .put("grant_type", "authorization_code")
                    .put("authorization_url", root + "/authorize")
                    .put("token_url", root + "/token")
                    .put("redirect_uri", root + "/callback")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("omit_resource", true);
            GatewayRecord gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
                    "streamable-http",
                    "oauth",
                    oauthConfig,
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
            var store = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
            long now = Instant.now().getEpochSecond();
            store.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "old", "refresh", "Bearer", now + 3600, List.of(), now, now)));
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    0,
                    policy,
                    store,
                    Duration.ofSeconds(300),
                    Duration.ofSeconds(60));
            var transport = singleAttempt
                    ? new ApacheAsyncHttpTransport(1, Duration.ofSeconds(2), http.sslContext(), null, false)
                    : null;
            try (var client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    provider,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSettings.disabled(),
                    icu.funkye.clever.auth.IdentityPropagationSigner.disabled(),
                    null,
                    transport)) {
                var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
                GatewayRequest inbound =
                        new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
                ObjectNode params = JSON.createObjectNode().putObject("arguments");
                AtomicInteger checks = new AtomicInteger();
                assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {
                            if (checks.incrementAndGet() == 2) provider.revokeLocalAuthorization("g1", "user-1");
                        }))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("snapshot");
                assertThat(calls).hasValue(0);
                store.saveToken(GatewayOAuthTokenProviderTest.bound(
                        gateway,
                        new GatewayOAuthToken(
                                "g1", "user-1", "new", "refresh", "Bearer", now + 3600, List.of(), now, now)));
                assertThat(client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {})
                                .path("resultType")
                                .asText())
                        .isEqualTo("complete");
                assertThat(calls).hasValue(1);
                assertThat(authorization.get()).isEqualTo("Bearer new");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oauthCredentialRotationDuringPreparationRejectsTokenAndMcpDispatch() throws Exception {
        AtomicInteger tokens = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokens.incrementAndGet();
            byte[] payload = "{\"access_token\":\"fresh\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.createContext("/mcp", exchange -> {
            calls.incrementAndGet();
            var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", request.get("id"));
            response.putObject("result").put("resultType", "complete").putArray("content");
            byte[] payload = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            ObjectNode oauth = JSON.createObjectNode()
                    .put("grant_type", "client_credentials")
                    .put("token_url", root + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            GatewayRecord gateway = new GatewayRecord(
                    "g1",
                    "gateway",
                    root + "/mcp",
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
            GatewayRequest inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            ObjectNode params = JSON.createObjectNode().putObject("arguments");
            AtomicInteger checks = new AtomicInteger();
            var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
            var client = clientForLoopback();
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {
                        if (checks.incrementAndGet() == 2) throw rejection;
                    }))
                    .isSameAs(rejection);
            assertThat(tokens).hasValue(0);
            assertThat(calls).hasValue(0);
            assertThat(client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {})
                            .path("resultType")
                            .asText())
                    .isEqualTo("complete");
            assertThat(tokens).hasValue(1);
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preDispatchCheckRunsAfterPreparingRequestAndBeforeAnyNetworkBytes() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                network.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                ObjectNode envelope = JSON.createObjectNode().put("jsonrpc", "2.0");
                envelope.set("id", request.get("id").deepCopy());
                envelope.putObject("result").put("resultType", "complete").putArray("content");
                byte[] payload = envelope.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            McpUpstreamClient client = clientForLoopback();
            GatewayRecord gateway = gateway(server);
            GatewayRequest inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            ObjectNode arguments = JSON.createObjectNode().putObject("arguments");

            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", arguments, inbound, null, () -> {
                        checks.incrementAndGet();
                        throw new McpServiceException(-32003, "Federated registration revoked");
                    }))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("revoked");
            assertThat(checks).hasValue(1);
            assertThat(network).hasValue(0);

            // #464: a runtime failure thrown by the pre-transport check must surface unchanged.
            AtomicInteger lateChecks = new AtomicInteger();
            IllegalStateException sentinel = new IllegalStateException("revoked before transport");
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", arguments, inbound, null, () -> {
                        if (lateChecks.incrementAndGet() == 2) throw sentinel;
                    }))
                    .isSameAs(sentinel);
            assertThat(lateChecks).hasValue(2);
            assertThat(network).hasValue(0);

            assertThat(client.invoke(gateway, "tools/call", "echo", arguments, inbound, null, checks::incrementAndGet)
                            .path("resultType")
                            .asText())
                    .isEqualTo("complete");
            // The successful JDK transport checks once during preparation and again immediately before send.
            assertThat(checks).hasValue(3);
            assertThat(network).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void boundedReaderAcceptsExactLimitAndRejectsOverflow() throws Exception {
        byte[] exact = "12345678".getBytes(StandardCharsets.UTF_8);
        assertThat(McpUpstreamClient.readBounded(new ByteArrayInputStream(exact), exact.length))
                .isEqualTo("12345678");

        assertThatThrownBy(() -> McpUpstreamClient.readBounded(new ByteArrayInputStream(exact), exact.length - 1))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
    }

    @Test
    void appBridgeNonToolCallsDropMcpParameterHeadersBeforeUpstream() throws Exception {
        AtomicReference<String> mirroredTenant = new AtomicReference<>();
        AtomicReference<String> traceparent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                mirroredTenant.set(exchange.getRequestHeaders().getFirst("Mcp-Param-Tenant"));
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                byte[] response = cacheableCompleteResponse("1");
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            McpUpstreamClient client = clientForLoopback();
            GatewayRecord gateway = gateway(server);
            GatewayRequest appBridge = new GatewayRequest(
                    "POST",
                    "/appbridge/sessions/bridge-1/rpc",
                    null,
                    Map.of(
                            "mcp-param-tenant", List.of("caller-controlled"),
                            "traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")),
                    new byte[0],
                    null);
            ObjectNode params = JSON.createObjectNode().put("uri", "ui://widgets/main");

            assertThat(client.invoke(gateway, "resources/read", "ui://widgets/main", params, appBridge))
                    .isNotNull();

            assertThat(mirroredTenant.get()).isNull();
            assertThat(traceparent.get()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void appBridgeToolCallsPreserveHostDerivedMcpParameterHeaders() throws Exception {
        AtomicReference<String> mirroredTenant = new AtomicReference<>();
        AtomicReference<String> traceparent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                mirroredTenant.set(exchange.getRequestHeaders().getFirst("Mcp-Param-Tenant"));
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                byte[] response = completeResponse("1");
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            McpUpstreamClient client = clientForLoopback();
            GatewayRecord gateway = gateway(server);
            GatewayRequest appBridge = new GatewayRequest(
                    "POST",
                    "/appbridge/sessions/bridge-1/rpc",
                    null,
                    Map.of(
                            "mcp-param-tenant", List.of("policy-derived"),
                            "traceparent", List.of("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")),
                    new byte[0],
                    null);
            ObjectNode params = JSON.createObjectNode().put("name", "helper");
            params.set("arguments", JSON.createObjectNode().put("tenant", "policy-derived"));

            assertThat(client.invoke(gateway, "tools/call", "helper", params, appBridge))
                    .isNotNull();

            assertThat(mirroredTenant.get()).isEqualTo("policy-derived");
            assertThat(traceparent.get()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tracingOverridesInboundTraceHeadersForEachMcpHttpAttempt() throws Exception {
        AtomicReference<String> traceparent = new AtomicReference<>();
        AtomicReference<String> tracestate = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                tracestate.set(exchange.getRequestHeaders().getFirst("tracestate"));
                byte[] response =
                        "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"tools\":[],\"ttlMs\":0,\"cacheScope\":\"private\"}}"
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    tracer);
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
            String incomingTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
            GatewayRequest incoming = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of("traceparent", List.of(incomingTraceparent), "tracestate", List.of("vendor=value")),
                    new byte[0],
                    null);

            try (TelemetryTracer.SpanScope ignored = tracer.startServerSpan(incoming, "POST", "/mcp")) {
                assertThat(client.invoke(gateway, "tools/list", null, null, incoming))
                        .isNotNull();
            }

            assertThat(traceparent.get())
                    .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-")
                    .endsWith("-01");
            assertThat(traceparent.get()).isNotEqualTo(incomingTraceparent);
            assertThat(tracestate.get()).isEqualTo("vendor=value");
            assertThat(spans).hasSize(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failedHttpAttemptAddsOnlyLowCardinalityExceptionTypeEvent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response = ("{\"padding\":\"" + "x".repeat(256) + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64, 0, policy);
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    tracer);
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

            assertThatThrownBy(() -> client.invoke(gateway, "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");

            assertThat(spans).hasSize(1);
            SpanData span = spans.getFirst();
            assertThat(span.error()).isTrue();
            assertThat(span.events()).hasSize(1);
            assertThat(span.events().getFirst().name()).isEqualTo("exception");
            assertThat(span.events().getFirst().attributes())
                    .containsExactlyInAnyOrderEntriesOf(Map.of("exception.type", McpServiceException.class.getName()));
        } finally {
            server.stop(0);
        }
    }

    private static McpUpstreamClient clientForLoopback() {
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
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
    }

    @Test
    void addsCapturedForwardingChainOnlyWhenGatewayAllowsIt() throws Exception {
        var seen = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
                seen.add(forwarded == null ? "" : forwarded);
                var input = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", input.get("id"));
                response.putObject("result")
                        .put("resultType", "complete")
                        .put("ttlMs", 0)
                        .put("cacheScope", "private")
                        .putArray("tools");
                byte[] bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var netty = new McpUpstreamClient(icu.funkye.clever.config.CleverConfig.fromSystem());
                var jdk = clientForLoopback()) {
            var gateway = gateway(server);
            var removed = new GatewayRecord(
                    gateway.id(),
                    gateway.name(),
                    gateway.url(),
                    gateway.transport(),
                    gateway.authType(),
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of("X-Forwarded-For"),
                    0,
                    0,
                    0,
                    0,
                    0,
                    0);
            var inbound = new GatewayRequest(
                    "POST", "/mcp", null, Map.of("X-Forwarded-For", List.of("192.0.2.250")), new byte[0], null);
            for (var client : List.of(netty, jdk)) {
                ForwardedForContext.call("8.8.8.8, 127.0.0.1", () -> client.invoke(gateway, "tools/list", inbound));
                ForwardedForContext.call("8.8.8.8, 127.0.0.1", () -> client.invoke(removed, "tools/list", inbound));
            }
            assertThat(seen).containsExactly("8.8.8.8, 127.0.0.1", "", "8.8.8.8, 127.0.0.1", "");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void productionInvokeStillRequiresModernResultType() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                byte[] response =
                        "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"tools\":[]}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (McpUpstreamClient client = clientForLoopback()) {
            assertThatThrownBy(() -> client.invoke(gateway(server), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("resultType");
        } finally {
            server.stop(0);
        }
    }

    private static GatewayRecord gateway(HttpServer server) {
        return new GatewayRecord(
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
    }

    private static byte[] cacheableCompleteResponse(String id) {
        return ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id
                        + "\",\"result\":{\"resultType\":\"complete\",\"contents\":[],\"ttlMs\":0,\"cacheScope\":\"private\"}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] completeResponse(String id) {
        return ("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{\"resultType\":\"complete\",\"content\":[]}}")
                .getBytes(StandardCharsets.UTF_8);
    }
}
