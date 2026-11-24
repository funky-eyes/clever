package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.ToolRetryExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.ToolRetryDirective;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class McpToolTransportOutcomeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void bodyDeadlineAndTruncatedBodyAreUnknownAndNeverAutomaticallyRetried() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        AtomicBoolean failSettlement = new AtomicBoolean();
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stall", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                exchange.close();
            }
        });
        server.createContext("/truncated", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
            } finally {
                exchange.close();
            }
        });
        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.start();
        try {
            var client = client(Duration.ofMillis(800), failures, failSettlement);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JSON.createObjectNode().putObject("arguments");
            for (String path : List.of("/stall", "/truncated")) {
                failSettlement.set(path.equals("/truncated"));
                assertThatThrownBy(() -> ToolRetryExecutor.execute(
                                () -> client.invoke(gateway(server, path), "tools/call", "echo", params, inbound),
                                (result, count) -> {
                                    retries.incrementAndGet();
                                    return ToolRetryDirective.retryAfter(0);
                                }))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(McpToolTransportOutcomeTest::unknown);
            }
            assertThat(calls).hasValue(2);
            assertThat(failures).hasValue(2);
            assertThat(retries).hasValue(0);
        } finally {
            release.countDown();
            server.stop(0);
            executor.close();
        }
    }

    @Test
    void interruptedBodyReadPreservesThreadInterruptAndPredispatchFailureSendsNothing() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                reached.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var client = client(Duration.ofSeconds(5), failures, new AtomicBoolean());
            var gateway = gateway(server, "/mcp");
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JSON.createObjectNode().putObject("arguments");
            var rejected = new McpServiceException(-32003, "preflight rejected");
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, () -> {
                        throw rejected;
                    }))
                    .isSameAs(rejected);
            assertThat(calls).hasValue(0);
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread request = Thread.ofVirtual().start(() -> {
                try {
                    client.invoke(gateway, "tools/call", "echo", params, inbound);
                } catch (Throwable e) {
                    thrown.set(e);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            assertThat(reached.await(5, TimeUnit.SECONDS)).isTrue();
            request.interrupt();
            request.join(5000);
            assertThat(request.isAlive()).isFalse();
            assertThat(thrown.get())
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(McpToolTransportOutcomeTest::unknown);
            assertThat(interrupted).isTrue();
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void invalidReceivedEnvelopeAndResponseLimitRemainNonRetryable() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] body = (exchange.getRequestURI().getRawQuery() == null
                                ? "{\"jsonrpc\":\"2.0\",\"id\":\"wrong\",\"result\":{}}"
                                : "x".repeat(70_000))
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
            var client = client(Duration.ofSeconds(3), new AtomicInteger(), new AtomicBoolean());
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JSON.createObjectNode().putObject("arguments");
            assertThatThrownBy(() -> client.invoke(gateway(server, "/mcp"), "tools/call", "echo", params, inbound))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(failure -> {
                        var error = (McpServiceException) failure;
                        assertThat(error.code()).isEqualTo(-32603);
                        assertThat(error.data().path("dispatch_attempted").asBoolean())
                                .isTrue();
                        assertThat(error.data().path("response_received").asBoolean())
                                .isTrue();
                        assertThat(error.data().path("outcome").asText()).isEqualTo("unknown");
                        assertThat(error.data().path("retryable").asBoolean(true))
                                .isFalse();
                        assertThat(error.getCause()).isNull();
                    });
            assertThatThrownBy(() ->
                            client.invoke(gateway(server, "/mcp?oversized=1"), "tools/call", "echo", params, inbound))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(failure -> {
                        var error = (McpServiceException) failure;
                        assertThat(error.code()).isEqualTo(-32001);
                        assertThat(error.getMessage())
                                .isEqualTo("Upstream MCP response exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
                        assertThat(error.data().path("dispatch_attempted").asBoolean())
                                .isTrue();
                        assertThat(error.data().path("outcome").asText()).isEqualTo("unknown");
                        assertThat(error.data().path("retryable").asBoolean(true))
                                .isFalse();
                        assertThat(error.getCause()).isNull();
                    });
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void synchronousTransportFailureAndStaleSettlementOnlyClaimsAttempt() throws Exception {
        AtomicBoolean started = new AtomicBoolean();
        HttpClient http = new ThrowingHttpClient(started);
        var client = client(http, Duration.ofSeconds(2), new AtomicInteger(), new AtomicBoolean());
        var gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:1/mcp",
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
        var empty = new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
        var fast = new McpUpstreamClient.GovernanceFastPath(empty, () -> {
            if (started.get()) throw new IllegalStateException("sensitive-refresh-detail");
            return empty;
        });
        var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        var params = JSON.createObjectNode().putObject("arguments");
        assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast))
                .isInstanceOf(McpServiceException.class)
                .satisfies(failure -> {
                    unknown(failure);
                    var data = ((McpServiceException) failure).data();
                    assertThat(data.has("dispatched")).isFalse();
                    assertThat(data.has("response_received")).isFalse();
                });
        assertThat(started).isTrue();
    }

    private static void unknown(Throwable throwable) {
        var failure = (McpServiceException) throwable;
        assertThat(failure.code()).isEqualTo(-32003);
        assertThat(failure.data().path("dispatch_attempted").asBoolean()).isTrue();
        assertThat(failure.data().path("outcome").asText()).isEqualTo("unknown");
        assertThat(failure.data().path("retryable").asBoolean(true)).isFalse();
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getSuppressed()).isEmpty();
        assertThat(failure.getMessage()).doesNotContain("127.0.0.1");
    }

    private static McpUpstreamClient client(Duration timeout, AtomicInteger failures, AtomicBoolean failSettlement) {
        return client(HttpClient.newHttpClient(), timeout, failures, failSettlement);
    }

    private static McpUpstreamClient client(
            HttpClient http, Duration timeout, AtomicInteger failures, AtomicBoolean failSettlement) {
        GatewayGovernanceStore store = (GatewayGovernanceStore) Proxy.newProxyInstance(
                McpToolTransportOutcomeTest.class.getClassLoader(),
                new Class<?>[] {GatewayGovernanceStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "headerPolicy" -> Optional.empty();
                    case "acquireCircuitPermit" -> GatewayGovernanceStore.CircuitPermit.closed();
                    case "recordCircuitResult" -> {
                        if (!((Boolean) args[2])) failures.incrementAndGet();
                        if (failSettlement.get()) throw new IllegalStateException("secret-jdbc-address");
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var oauth = new GatewayOAuthTokenProvider(http, timeout, 64 * 1024, 0, targets);
        return new McpUpstreamClient(
                http,
                timeout,
                64 * 1024,
                targets,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                new GatewayGovernanceService(store));
    }

    private static final class ThrowingHttpClient extends HttpClient {
        private final HttpClient delegate = HttpClient.newHttpClient();
        private final AtomicBoolean started;

        ThrowingHttpClient(AtomicBoolean started) {
            this.started = started;
        }

        public Optional<java.net.CookieHandler> cookieHandler() {
            return delegate.cookieHandler();
        }

        public Optional<Duration> connectTimeout() {
            return delegate.connectTimeout();
        }

        public Redirect followRedirects() {
            return delegate.followRedirects();
        }

        public Optional<java.net.ProxySelector> proxy() {
            return delegate.proxy();
        }

        public javax.net.ssl.SSLContext sslContext() {
            return delegate.sslContext();
        }

        public javax.net.ssl.SSLParameters sslParameters() {
            return delegate.sslParameters();
        }

        public Optional<java.net.Authenticator> authenticator() {
            return delegate.authenticator();
        }

        public Version version() {
            return delegate.version();
        }

        public Optional<java.util.concurrent.Executor> executor() {
            return delegate.executor();
        }

        public <T> java.net.http.HttpResponse<T> send(
                java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
                java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
            started.set(true);
            throw new IllegalStateException("sensitive-transport-detail");
        }

        public <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(
                java.net.http.HttpRequest request,
                java.net.http.HttpResponse.BodyHandler<T> handler,
                java.net.http.HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, handler);
        }
    }

    private static GatewayRecord gateway(HttpServer server, String path) {
        return new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + path,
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
}
