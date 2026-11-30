package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.localcatalog.SingleAttemptHttpClient;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpSingleAttemptTransportTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @ParameterizedTest
    @EnumSource(
            value = ApacheMcpToolTransport.Mode.class,
            names = {"REACTOR", "APACHE"})
    void successfulFederatedCallUsesTheSharedTransport(ApacheMcpToolTransport.Mode mode) throws Exception {
        var calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                var body = JSON.createObjectNode().put("jsonrpc", "2.0");
                body.set("id", request.get("id"));
                var result = body.putObject("result");
                result.put("resultType", "complete").put("isError", false);
                result.putArray("content").addObject().put("type", "text").put("text", "ok");
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (var client = client(PlatformRuntimeMetrics.disabled(), mode)) {
            var checks = new AtomicInteger();
            var result = client.invoke(
                    gateway(server.getAddress().getPort()),
                    "tools/call",
                    "echo",
                    JSON.createObjectNode(),
                    request(),
                    null,
                    checks::incrementAndGet);
            assertThat(result.path("content").get(0).path("text").asText()).isEqualTo("ok");
            assertThat(calls).hasValue(1);
            assertThat(checks).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ApacheMcpToolTransport.Mode.class,
            names = {"REACTOR", "APACHE"})
    void upstreamTimingExcludesFinalAuthorizationWork(ApacheMcpToolTransport.Mode mode) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                var request = JSON.readTree(exchange.getRequestBody());
                Thread.sleep(120);
                var body = JSON.createObjectNode().put("jsonrpc", "2.0");
                body.set("id", request.get("id"));
                var result = body.putObject("result");
                result.put("resultType", "complete").put("isError", false);
                result.putArray("content").addObject().put("type", "text").put("text", "ok");
                byte[] bytes = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        var metrics = new PlatformRuntimeMetrics();
        try (var client = client(metrics, mode);
                var scope = metrics.beginBusiness(PlatformRuntimeMetrics.Protocol.HTTP1)) {
            var checks = new AtomicInteger();
            long started = System.nanoTime();
            client.invoke(
                    gateway(server.getAddress().getPort()),
                    "tools/call",
                    "echo",
                    JSON.createObjectNode(),
                    request(),
                    null,
                    () -> {
                        if (checks.incrementAndGet() == 2) Thread.sleep(120);
                    });
            long elapsed = System.nanoTime() - started;
            assertThat(scope.upstreamNanos())
                    .isGreaterThan(Duration.ofMillis(100).toNanos());
            assertThat(elapsed - scope.upstreamNanos())
                    .isGreaterThan(Duration.ofMillis(100).toNanos());
            assertThat(checks).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ApacheMcpToolTransport.Mode.class,
            names = {"REACTOR", "APACHE"})
    void finalFenceRunsOnVirtualThreadAndDenialSendsNoRequest(ApacheMcpToolTransport.Mode mode) throws Exception {
        var calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            calls.incrementAndGet();
            exchange.close();
        });
        server.start();
        var metrics = new PlatformRuntimeMetrics();
        try (var client = client(metrics, mode)) {
            var checks = new AtomicInteger();
            var denied = new McpServiceException(-32003, "registration changed");
            assertThatThrownBy(() -> client.invoke(
                            gateway(server.getAddress().getPort()),
                            "tools/call",
                            "echo",
                            JSON.createObjectNode(),
                            request(),
                            null,
                            () -> {
                                if (checks.incrementAndGet() == 2) {
                                    assertThat(Thread.currentThread().isVirtual())
                                            .isTrue();
                                    throw denied;
                                }
                            }))
                    .isSameAs(denied);
            assertThat(checks).hasValue(2);
            assertThat(calls).hasValue(0);
            assertThat(metrics.prometheus())
                    .doesNotContain(
                            "clever_upstream_mcp_requests_total{method=\"tools/call\",status_class=\"other\",outcome=\"upstream_error\"} 1");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ApacheMcpToolTransport.Mode.class,
            names = {"REACTOR", "APACHE"})
    void acceptedPostClosedWithoutResponseIsNotReplayed(ApacheMcpToolTransport.Mode mode) throws Exception {
        var calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.close();
        });
        server.start();
        try (var client = client(PlatformRuntimeMetrics.disabled(), mode)) {
            var checks = new AtomicInteger();
            assertThatThrownBy(() -> client.invoke(
                            gateway(server.getAddress().getPort()),
                            "tools/call",
                            "echo",
                            JSON.createObjectNode(),
                            request(),
                            null,
                            checks::incrementAndGet))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error -> {
                        var mcp = (McpServiceException) error;
                        assertThat(mcp.data().path("dispatch_attempted").asBoolean())
                                .isTrue();
                        assertThat(mcp.data().path("outcome").asText()).isEqualTo("unknown");
                    });
            assertThat(calls).hasValue(1);
            assertThat(checks).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ApacheMcpToolTransport.Mode.class,
            names = {"REACTOR", "APACHE_H2C"})
    void refusedHttp2StreamIsNotReplayed(ApacheMcpToolTransport.Mode mode) throws Exception {
        var calls = new AtomicInteger();
        var protocol = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(reactor.netty.http.HttpProtocol.HTTP11, reactor.netty.http.HttpProtocol.H2C)
                .httpRequestDecoder(spec -> spec.h2cMaxContentLength(65536))
                .handle((request, response) -> {
                    calls.incrementAndGet();
                    protocol.set(request.version().text());
                    response.withConnection(connection -> connection
                            .channel()
                            .writeAndFlush(new io.netty.handler.codec.http2.DefaultHttp2ResetFrame(
                                    io.netty.handler.codec.http2.Http2Error.REFUSED_STREAM)));
                    return reactor.core.publisher.Mono.never();
                })
                .bindNow(Duration.ofSeconds(3));
        try (var client = client(PlatformRuntimeMetrics.disabled(), mode)) {
            var checks = new AtomicInteger();
            assertThatThrownBy(() -> client.invoke(
                            gateway(server.port()),
                            "tools/call",
                            "echo",
                            JSON.createObjectNode(),
                            request(),
                            null,
                            checks::incrementAndGet))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error -> assertThat(((McpServiceException) error)
                                    .data()
                                    .path("outcome")
                                    .asText())
                            .isEqualTo("unknown"));
            assertThat(calls).hasValue(1);
            assertThat(protocol).hasValue("HTTP/2.0");
            assertThat(checks).hasValue(2);
        } finally {
            server.disposeNow();
        }
    }

    private static McpUpstreamClient client(PlatformRuntimeMetrics metrics, ApacheMcpToolTransport.Mode mode)
            throws Exception {
        var jdk = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var oauth = new GatewayOAuthTokenProvider(jdk, Duration.ofSeconds(3), 65536, 0, targets);
        var transport = mode == ApacheMcpToolTransport.Mode.REACTOR
                ? new SingleAttemptHttpClient(1, Duration.ofSeconds(2), jdk.sslContext(), null)
                : null;
        var apache = mode == ApacheMcpToolTransport.Mode.REACTOR
                ? null
                : new ApacheMcpToolTransport(
                        1,
                        Duration.ofSeconds(2),
                        jdk.sslContext(),
                        null,
                        mode == ApacheMcpToolTransport.Mode.APACHE_H2C);
        return new McpUpstreamClient(
                jdk,
                Duration.ofSeconds(3),
                65536,
                targets,
                oauth,
                metrics,
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                null,
                transport,
                apache);
    }

    private static GatewayRequest request() {
        return new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
    }

    private static GatewayRecord gateway(int port) {
        return new GatewayRecord(
                "g",
                "gateway",
                "http://127.0.0.1:" + port + "/mcp",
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
