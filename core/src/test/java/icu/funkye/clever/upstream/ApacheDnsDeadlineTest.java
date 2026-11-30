package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheDnsDeadlineTest {
    @Test
    void isolatedLookupsExpireAndInterruptTheResolver() throws Exception {
        var loopback = InetAddress.getByName("127.0.0.1");
        var server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        var entered = new CountDownLatch(20);
        var interrupted = new CountDownLatch(20);
        var deadline = Duration.ofSeconds(5);
        try (var transport = new ApacheAsyncHttpTransport(
                1, Duration.ofMillis(800), SSLContext.getDefault(), null, host -> false, host -> {
                    if ("localhost".equals(host)) return loopback;
                    entered.countDown();
                    try {
                        new CountDownLatch(1).await();
                        throw new AssertionError("lookup must be cancelled");
                    } catch (InterruptedException failure) {
                        interrupted.countDown();
                        throw new InterruptedIOException("lookup cancelled");
                    }
                })) {
            var slow = HttpRequest.newBuilder(URI.create("http://blocked.invalid/"))
                    .GET()
                    .build();
            var requests = new java.util.ArrayList<java.util.concurrent.CompletableFuture<?>>();
            for (int i = 0; i < 20; i++) {
                requests.add(transport.sendAsync(
                        slow,
                        null,
                        deadline,
                        16,
                        () -> {
                            throw new AssertionError("expired DNS lookup reached the fence");
                        },
                        () -> {}));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var fast = HttpRequest.newBuilder(
                            URI.create("http://localhost:" + server.getAddress().getPort() + "/"))
                    .GET()
                    .build();
            assertThat(transport
                            .send(fast, null, deadline, 16, () -> {}, () -> {})
                            .statusCode())
                    .isEqualTo(204);
            for (var pending : requests) {
                assertThatThrownBy(() -> pending.get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
            }
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> transport.send(slow, null, deadline, 16, () -> {}, () -> {}))
                    .isInstanceOf(HttpTimeoutException.class);
        } finally {
            server.stop(0);
        }
    }
}
