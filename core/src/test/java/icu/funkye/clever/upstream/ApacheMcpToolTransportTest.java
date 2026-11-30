package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheMcpToolTransportTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final byte[] BODY = "{\"jsonrpc\":\"2.0\"}".getBytes(StandardCharsets.UTF_8);
    private static final String CERTIFICATES = "/icu/funkye/clever/localcatalog/tls/";

    @Test
    void transportModeIsExplicit() {
        assertThat(ApacheMcpToolTransport.Mode.parse(null)).isEqualTo(ApacheMcpToolTransport.Mode.REACTOR);
        assertThat(ApacheMcpToolTransport.Mode.parse("apache")).isEqualTo(ApacheMcpToolTransport.Mode.APACHE);
        assertThat(ApacheMcpToolTransport.Mode.parse("apache-h2c")).isEqualTo(ApacheMcpToolTransport.Mode.APACHE_H2C);
        assertThatThrownBy(() -> ApacheMcpToolTransport.Mode.parse("unexpected"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifiesTlsHostnameAndNegotiatesHttp2() throws Exception {
        var cert = Objects.requireNonNull(getClass().getResource(CERTIFICATES + "dns-cert.pem"));
        var key = Objects.requireNonNull(getClass().getResource(CERTIFICATES + "dns-key.pem"));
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
        var tls = Http2SslContextSpec.forServer(
                Path.of(cert.toURI()).toFile(), Path.of(key.toURI()).toFile());

        var calls = new AtomicInteger();
        var protocol = new AtomicReference<String>();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2)
                .secure(spec -> spec.sslContext(tls))
                .handle((request, response) -> {
                    calls.incrementAndGet();
                    protocol.set(request.version().text());
                    return response.sendString(Mono.just("ok"));
                })
                .bindNow(TIMEOUT);
        try (var client = new ApacheMcpToolTransport(1, TIMEOUT, ssl, null, false)) {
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
            assertThat(protocol).hasValue("HTTP/2.0");
            assertThatThrownBy(() -> client.send(
                            request("https://127.0.0.1:" + server.port() + "/mcp"),
                            BODY,
                            TIMEOUT,
                            128,
                            checks::incrementAndGet,
                            dispatches::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(calls).hasValue(1);
            assertThat(checks).hasValue(1);
            assertThat(dispatches).hasValue(1);
        } finally {
            server.disposeNow();
        }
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
        try (var client = new ApacheMcpToolTransport(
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
        try (var client = new ApacheMcpToolTransport(1, TIMEOUT, SSLContext.getDefault(), null, false)) {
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
        try (var client = new ApacheMcpToolTransport(1, TIMEOUT, SSLContext.getDefault(), null, false)) {
            assertThatThrownBy(() -> client.send(
                            request("http://127.0.0.1:" + server.getAddress().getPort()),
                            BODY,
                            TIMEOUT,
                            64,
                            () -> {},
                            () -> {}))
                    .isInstanceOf(IOException.class)
                    .matches(ApacheMcpToolTransport::isResponseLimitFailure);
        } finally {
            server.stop(0);
        }
    }

    private static HttpRequest request(String target) {
        return HttpRequest.newBuilder(URI.create(target))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(BODY))
                .build();
    }
}
