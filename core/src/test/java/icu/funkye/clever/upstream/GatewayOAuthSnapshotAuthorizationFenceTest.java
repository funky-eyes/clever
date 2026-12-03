package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.oauth.GatewayOAuthToken;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayOAuthSnapshotAuthorizationFenceTest {
    @Test
    void revokedAuthorizationStopsBackgroundRefreshBeforeTokenDispatchAndProtectsSuccessor() throws Exception {
        for (boolean replace : new boolean[] {false, true}) verifyRevocation(replace);
    }

    private static void verifyRevocation(boolean replace) throws Exception {
        var mapper = JsonMapper.builderWithJackson2Defaults().build();
        var upstreamCalls = new AtomicInteger();
        var tokenCalls = new AtomicInteger();
        var leaseEntered = new CountDownLatch(1);
        var releaseLease = new CountDownLatch(1);
        var leaseFinished = new CountDownLatch(1);
        var revoked = new AtomicBoolean();
        var writes = new AtomicInteger();
        var deletes = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(401, -1);
            }
        });
        server.createContext("/token", exchange -> {
            try (exchange) {
                tokenCalls.incrementAndGet();
                byte[] body =
                        "{\"access_token\":\"must-not-persist\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            var config = mapper.createObjectNode()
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
                    config,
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
            var durable = new GatewayOAuthTokenProviderTest.InMemoryOAuthStore();
            durable.saveToken(GatewayOAuthTokenProviderTest.bound(
                    gateway,
                    new GatewayOAuthToken(
                            "g1", "user-1", "original", "refresh", "Bearer", now + 3600, List.of(), now, now)));
            var original = durable.findToken("g1", "user-1").orElseThrow();
            var store = (icu.funkye.clever.oauth.GatewayOAuthStore) java.lang.reflect.Proxy.newProxyInstance(
                    GatewayOAuthSnapshotAuthorizationFenceTest.class.getClassLoader(),
                    new Class<?>[] {icu.funkye.clever.oauth.GatewayOAuthStore.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("tryAcquireRefreshLease")) {
                            leaseEntered.countDown();
                            if (!releaseLease.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("lease timed out");
                        }
                        if (method.getName().equals("saveRefreshedToken")) writes.incrementAndGet();
                        if (method.getName().equals("deleteTokenIfCurrent")
                                || method.getName().equals("deleteTokenIfRefreshLease")) deletes.incrementAndGet();
                        try {
                            return method.invoke(durable, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (method.getName().equals("releaseRefreshLease")) leaseFinished.countDown();
                        }
                    });
            var governanceStore =
                    (icu.funkye.clever.governance.GatewayGovernanceStore) java.lang.reflect.Proxy.newProxyInstance(
                            GatewayOAuthSnapshotAuthorizationFenceTest.class.getClassLoader(),
                            new Class<?>[] {icu.funkye.clever.governance.GatewayGovernanceStore.class},
                            (proxy, method, args) -> {
                                throw new AssertionError("unexpected governance store access");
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
                    Duration.ofMinutes(1));
            var snapshot =
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
            var fast = new McpUpstreamClient.GovernanceFastPath(snapshot, () -> snapshot);
            var user = new Principal("user-1", CredentialType.SESSION, Set.of(), Set.of(), false);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(user);
            McpUpstreamClient.PreDispatchAuthorizationCheck authorization = () -> {
                if (revoked.get()) throw new McpServiceException(-32003, "revoked");
            };
            try (provider;
                    var executor = Executors.newVirtualThreadPerTaskExecutor();
                    var client = new McpUpstreamClient(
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
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try (var current = provider.resolveDataPlaneAccessToken(gateway, user, null, authorization)) {
                        assertThat(current.userToken().storageRevision()).isEqualTo(original.storageRevision());
                        break;
                    } catch (McpServiceException pending) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        Thread.sleep(10);
                    }
                }
                var request = executor.submit(() -> {
                    try {
                        client.invoke(
                                gateway,
                                "tools/call",
                                "echo",
                                mapper.createObjectNode(),
                                inbound,
                                null,
                                authorization,
                                fast);
                        return (Throwable) null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                });
                try {
                    Throwable failure = request.get(2, TimeUnit.SECONDS);
                    assertThat(failure).isInstanceOf(McpServiceException.class);
                    var outcome = (McpServiceException) failure;
                    assertThat(outcome.code()).isEqualTo(-32003);
                    assertThat(outcome.data()
                                    .path("second_attempt_not_dispatched")
                                    .asBoolean())
                            .isTrue();
                    assertThat(outcome.data().path("retryable").asBoolean(true)).isFalse();
                    assertThat(leaseEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(upstreamCalls).hasValue(1);
                    revoked.set(true);
                    GatewayOAuthToken expected = original;
                    if (replace) {
                        durable.saveToken(GatewayOAuthTokenProviderTest.bound(
                                gateway,
                                new GatewayOAuthToken(
                                        "g1",
                                        "user-1",
                                        "original",
                                        "successor-refresh",
                                        "Bearer",
                                        now + 3600,
                                        List.of(),
                                        now,
                                        now)));
                        expected = durable.findToken("g1", "user-1").orElseThrow();
                        assertThat(expected.storageRevision()).isNotEqualTo(original.storageRevision());
                    }
                    releaseLease.countDown();
                    assertThat(leaseFinished.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(tokenCalls).hasValue(0);
                    assertThat(writes).hasValue(0);
                    assertThat(deletes).hasValue(0);
                    assertThat(durable.findToken("g1", "user-1").orElseThrow().storageRevision())
                            .isEqualTo(expected.storageRevision());
                    assertThat(upstreamCalls).hasValue(1);
                } finally {
                    releaseLease.countDown();
                }
            }
        } finally {
            releaseLease.countDown();
            server.stop(0);
        }
    }
}
