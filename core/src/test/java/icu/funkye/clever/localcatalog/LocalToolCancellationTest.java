package icu.funkye.clever.localcatalog;

import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalToolCancellationTest {
    @Test
    void timedOutAuthorizationCannotDispatchAfterItCompletes() throws Exception {
        try (var server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client = new ApacheAsyncHttpTransport(
                        1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false)) {
            server.setSoTimeout(3000);
            var upstreamByte = new CompletableFuture<Integer>();
            Thread.ofVirtual().start(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    try {
                        upstreamByte.complete(socket.getInputStream().read());
                    } catch (java.net.SocketException reset) {
                        // Apache hard cancellation may reset the connected socket instead of writing FIN.
                        upstreamByte.complete(-1);
                    }
                } catch (Exception e) {
                    upstreamByte.completeExceptionally(e);
                }
            });
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"))
                    .GET()
                    .build();
            try {
                assertThatThrownBy(() -> client.send(
                                request,
                                null,
                                Duration.ofSeconds(2),
                                1024,
                                () -> {
                                    entered.countDown();
                                    try {
                                        while (true) {
                                            try {
                                                release.await();
                                                break;
                                            } catch (InterruptedException ignored) {
                                                // Model a database operation that cannot be interrupted promptly.
                                            }
                                        }
                                    } finally {
                                        finished.countDown();
                                    }
                                },
                                () -> {}))
                        .isInstanceOf(HttpTimeoutException.class);
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(upstreamByte.get(3, TimeUnit.SECONDS)).isEqualTo(-1);
        }
    }
}
