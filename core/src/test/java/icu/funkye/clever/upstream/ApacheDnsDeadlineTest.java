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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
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

    @Test
    void closingTransportFailsPendingLookup() throws Exception {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var resolverThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var fence = new java.util.concurrent.atomic.AtomicInteger();
        var dispatched = new java.util.concurrent.atomic.AtomicInteger();
        var longDeadline = Duration.ofSeconds(20);
        var transport =
                new ApacheAsyncHttpTransport(1, longDeadline, SSLContext.getDefault(), null, host -> false, host -> {
                    resolverThread.set(Thread.currentThread());
                    entered.countDown();
                    // A resolver that ignores interruption must not keep a closed transport's request pending.
                    boolean released = false;
                    while (!released) {
                        try {
                            release.await();
                            released = true;
                        } catch (InterruptedException ignored) {
                            // Keep waiting until the test releases the lookup.
                        }
                    }
                    return InetAddress.getByName("127.0.0.1");
                });
        try {
            var target = HttpRequest.newBuilder(URI.create(
                            "http://blocked.invalid:" + server.getAddress().getPort() + "/"))
                    .GET()
                    .build();
            var pending = transport.sendAsync(
                    target, null, longDeadline, 16, fence::incrementAndGet, dispatched::incrementAndGet);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // A caller callback may wait for shutdown to finish; the close thread must not run it inline.
            var returned = new java.util.concurrent.CompletableFuture<Void>();
            var callback = pending.handle((response, failure) ->
                    returned.orTimeout(4, TimeUnit.SECONDS).join());
            transport.close();
            returned.complete(null);
            callback.get(2, TimeUnit.SECONDS);
            // The 20 s deadline is far away, so only the close can complete the request within 1 s.
            assertThatThrownBy(() -> pending.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(InterruptedIOException.class);
            assertThatThrownBy(() -> transport.sendAsync(
                            target, null, longDeadline, 16, fence::incrementAndGet, dispatched::incrementAndGet))
                    .isInstanceOf(RejectedExecutionException.class);
        } finally {
            release.countDown();
            transport.close();
            server.stop(0);
        }
        // The late lookup finishes after the close; it must reach neither the fence nor the loopback server.
        var resolver = resolverThread.get();
        assertThat(resolver).isNotNull();
        assertThat(resolver.join(Duration.ofSeconds(5))).isTrue();
        assertThat(fence).hasValue(0);
        assertThat(dispatched).hasValue(0);
        assertThat(requests).hasValue(0);
    }
}
