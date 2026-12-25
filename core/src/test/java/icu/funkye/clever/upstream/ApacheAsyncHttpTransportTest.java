package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.server.Http2TransportFixture;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheAsyncHttpTransportTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final byte[] BODY = "{\"jsonrpc\":\"2.0\"}".getBytes(StandardCharsets.UTF_8);
    private static final String CERTIFICATES = "/icu/funkye/clever/localcatalog/tls/";

    @Test
    void verifiesTlsHostnameAndNegotiatesHttp2() throws Exception {
        var ssl = trustedFixtureTls();
        try (var server = new Http2TransportFixture(serverTls(), "ok".getBytes(StandardCharsets.UTF_8));
                var client = new ApacheAsyncHttpTransport(1, TIMEOUT, ssl, null, false)) {
            var checks = new AtomicInteger();
            var dispatches = new AtomicInteger();
            var response = client.send(
                    request("https://localhost:" + server.port() + "/mcp"),
                    BODY,
                    TIMEOUT,
                    128,
                    checks::incrementAndGet,
                    dispatches::incrementAndGet);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("ok");
            assertThatThrownBy(() -> client.send(
                            request("https://127.0.0.1:" + server.port() + "/mcp"),
                            BODY,
                            TIMEOUT,
                            128,
                            checks::incrementAndGet,
                            dispatches::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(server.calls()).isEqualTo(1);
            assertThat(checks).hasValue(1);
            assertThat(dispatches).hasValue(1);
        }
    }

    @Test
    void spareWorkerHandlesCleartextWhileExpiredTlsRequestStaysUnsent() throws Exception {
        var checking = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var trust = new javax.net.ssl.X509TrustManager() {
            @Override
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                checking.countDown();
                while (release.getCount() != 0) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        // Simulate a trust provider that doesn't respond to cancellation.
                    }
                }
            }

            @Override
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        };
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new javax.net.ssl.TrustManager[] {trust}, null);
        var plain = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plain.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        plain.start();
        try (var server = new Http2TransportFixture(serverTls(), BODY);
                var client = new ApacheAsyncHttpTransport(2, TIMEOUT, ssl, null, false)) {
            var secure = client.sendAsync(
                    request("https://localhost:" + server.port() + "/"),
                    BODY,
                    Duration.ofSeconds(1),
                    128,
                    () -> {
                        throw new AssertionError("expired TLS must not reach authorization");
                    },
                    () -> {});
            try {
                assertThat(checking.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(client.send(
                                        request("http://127.0.0.1:"
                                                + plain.getAddress().getPort()),
                                        BODY,
                                        TIMEOUT,
                                        128,
                                        () -> {},
                                        () -> {})
                                .statusCode())
                        .isEqualTo(204);
                assertThatThrownBy(() -> secure.get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
            } finally {
                release.countDown();
            }
            assertThat(server.calls()).isZero();
        } finally {
            release.countDown();
            plain.stop(0);
        }
    }

    @Test
    void boundedClientCancelsAStalledTlsHandshakeAtTheConnectDeadline() throws Exception {
        try (var server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
                var executor = Executors.newVirtualThreadPerTaskExecutor();
                var runtime = new ApacheHttpRuntime(1)) {
            server.setSoTimeout(2500);
            var accepted = new CountDownLatch(1);
            var peer = executor.submit(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(2500);
                    accepted.countDown();
                    socket.getInputStream().transferTo(OutputStream.nullOutputStream());
                    return null;
                }
            });
            var client = BoundedHttpClient.open(runtime, Duration.ofMillis(350));
            var attempt = executor.submit(
                    () -> client.send(request("https://127.0.0.1:" + server.getLocalPort()), TIMEOUT, 128));

            assertThat(accepted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> attempt.get(850, TimeUnit.MILLISECONDS))
                    .hasCauseInstanceOf(HttpConnectTimeoutException.class);
            peer.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void sharedRuntimePreservesSeparateTrustPoliciesAndPoolLifetimes() throws Exception {
        try (var server = new Http2TransportFixture(serverTls(), BODY);
                var runtime = new ApacheHttpRuntime(2);
                var trusted =
                        new ApacheAsyncHttpTransport(runtime, TIMEOUT, trustedFixtureTls(), null, host -> false)) {
            var target = request("https://localhost:" + server.port() + "/");
            assertThat(trusted.send(target, BODY, TIMEOUT, 128, () -> {}, () -> {})
                            .statusCode())
                    .isEqualTo(200);
            try (var untrusted =
                    new ApacheAsyncHttpTransport(runtime, TIMEOUT, SSLContext.getDefault(), null, host -> false)) {
                assertThatThrownBy(() -> untrusted.send(target, BODY, TIMEOUT, 128, () -> {}, () -> {}))
                        .isInstanceOf(IOException.class);
                assertThat(server.calls()).isEqualTo(1);
            }
            assertThat(trusted.send(target, BODY, TIMEOUT, 128, () -> {}, () -> {})
                            .statusCode())
                    .isEqualTo(200);
            assertThat(server.calls()).isEqualTo(2);
        }
    }

    private SSLContext trustedFixtureTls() throws Exception {
        var cert = Objects.requireNonNull(getClass().getResource(CERTIFICATES + "dns-cert.pem"));
        var store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null);
        try (var input = cert.openStream()) {
            store.setCertificateEntry(
                    "upstream", CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, trust.getTrustManagers(), null);
        return ssl;
    }

    private io.netty.handler.ssl.SslContext serverTls() throws Exception {
        var cert = Objects.requireNonNull(getClass().getResource(CERTIFICATES + "dns-cert.pem"));
        var key = Objects.requireNonNull(getClass().getResource(CERTIFICATES + "dns-key.pem"));
        return SslContextBuilder.forServer(
                        Path.of(cert.toURI()).toFile(), Path.of(key.toURI()).toFile())
                .sslProvider(SslProvider.JDK)
                .applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        "h2"))
                .build();
    }

    @Test
    void forwardsAbsoluteTargetToHttpProxyAndRetainsResponseHeaderValues() throws Exception {
        var uri = new AtomicReference<URI>();
        var host = new AtomicReference<String>();
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                uri.set(exchange.getRequestURI());
                host.set(exchange.getRequestHeaders().getFirst("Host"));
                exchange.getResponseHeaders().add("X-Test", "one");
                exchange.getResponseHeaders().add("X-Test", "two");
                exchange.sendResponseHeaders(200, BODY.length);
                exchange.getResponseBody().write(BODY);
            }
        });
        proxy.start();
        try (var client = new ApacheAsyncHttpTransport(
                1, TIMEOUT, SSLContext.getDefault(), ProxySelector.of(proxy.getAddress()), false)) {
            String target = "http://upstream.invalid:8080/mcp?fixture=1";
            var response = client.send(request(target), BODY, TIMEOUT, 128, () -> {}, () -> {});
            assertThat(response.body()).isEqualTo(BODY);
            assertThat(response.headers().allValues("x-test")).containsExactly("one", "two");
            assertThat(uri).hasValue(URI.create(target));
            assertThat(host).hasValue("upstream.invalid:8080");
        } finally {
            proxy.stop(0);
        }
    }

    @Test
    void expiredAuthorizationCheckCannotDispatchLater() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var leftFence = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var dispatches = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try (var client = new ApacheAsyncHttpTransport(1, TIMEOUT, SSLContext.getDefault(), null, false)) {
            var request = request("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
            var expired = client.sendAsync(
                    request,
                    BODY,
                    Duration.ofMillis(500),
                    128,
                    () -> {
                        entered.countDown();
                        try {
                            release.await();
                        } finally {
                            leftFence.countDown();
                        }
                    },
                    dispatches::incrementAndGet);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> expired.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(leftFence.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(client.send(request, BODY, TIMEOUT, 128, () -> {}, dispatches::incrementAndGet)
                            .statusCode())
                    .isEqualTo(200);
            assertThat(dispatches).hasValue(1);
            assertThat(calls).hasValue(1);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void rejectsChunkedBodyBeyondBudget() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[65]);
            }
        });
        server.start();
        try (var client = new ApacheAsyncHttpTransport(1, TIMEOUT, SSLContext.getDefault(), null, false)) {
            assertThatThrownBy(() -> client.send(
                            request("http://127.0.0.1:" + server.getAddress().getPort()),
                            BODY,
                            TIMEOUT,
                            64,
                            () -> {},
                            () -> {}))
                    .isInstanceOf(IOException.class)
                    .matches(ApacheAsyncHttpTransport::isResponseLimitFailure);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void proxyAndFenceFailuresLeaveNextExchangeUsable() throws Exception {
        var hits = new AtomicInteger();
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            hits.incrementAndGet();
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        proxy.start();
        try (var client = new ApacheAsyncHttpTransport(
                TIMEOUT,
                SSLContext.getDefault(),
                ProxySelector.of(proxy.getAddress()),
                host -> host.equalsIgnoreCase("h2c.invalid"))) {
            var checks = new AtomicInteger();
            var dispatches = new AtomicInteger();
            // An h2c prior-knowledge host cannot use an HTTP proxy, so the exchange fails before any fence.
            assertThatThrownBy(() -> client.send(
                            request("http://h2c.invalid/"),
                            BODY,
                            TIMEOUT,
                            128,
                            checks::incrementAndGet,
                            dispatches::incrementAndGet))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("direct upstream");
            assertThat(checks).hasValue(0);
            assertThat(dispatches).hasValue(0);
            assertThat(hits).hasValue(0);

            // A fence failure must reach the caller as the same object and stop before dispatch.
            var sentinel = new AssertionError("fence sentinel");
            assertThatThrownBy(() -> client.send(
                            request("http://ordinary.invalid/"),
                            BODY,
                            TIMEOUT,
                            128,
                            () -> {
                                throw sentinel;
                            },
                            dispatches::incrementAndGet))
                    .isSameAs(sentinel);
            assertThat(dispatches).hasValue(0);
            assertThat(hits).hasValue(0);

            // The next exchange on the same transport reaches the proxy exactly once.
            assertThat(client.send(
                                    request("http://ordinary.invalid/"),
                                    BODY,
                                    TIMEOUT,
                                    128,
                                    checks::incrementAndGet,
                                    dispatches::incrementAndGet)
                            .statusCode())
                    .isEqualTo(204);
            assertThat(checks).hasValue(1);
            assertThat(dispatches).hasValue(1);
            assertThat(hits).hasValue(1);
        } finally {
            proxy.stop(0);
        }
    }

    private static HttpRequest request(String target) {
        return HttpRequest.newBuilder(URI.create(target))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(BODY))
                .build();
    }
}
