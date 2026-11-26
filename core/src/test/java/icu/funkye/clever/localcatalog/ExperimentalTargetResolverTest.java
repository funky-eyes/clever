package icu.funkye.clever.localcatalog;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalTargetResolverTest {
    @Test
    void allowedTargetYieldsResolvedPeersAndPreservesOriginalAuthority() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("localhost"));
                ExperimentalTargetResolver resolver =
                        new ExperimentalTargetResolver(new UpstreamTargetPolicy(Set.of("localhost"), false), 1, 1)) {
            URI uri = URI.create("http://localhost:" + server.getLocalPort() + "/tool?value=1");
            ExperimentalTargetResolver.Target target = resolver.resolve(uri, Duration.ofSeconds(2));
            assertThat(target.uri()).isEqualTo(uri);
            assertThat(target.peers()).isNotEmpty().allMatch(address -> !address.isUnresolved());
            InetSocketAddress peer = target.peers().stream()
                    .filter(address -> address.getAddress().equals(server.getInetAddress()))
                    .findFirst()
                    .orElseThrow();
            try (Socket client = new Socket()) {
                client.connect(peer, 1000);
                try (Socket accepted = server.accept()) {
                    assertThat(accepted.isConnected()).isTrue();
                }
            }
        }
    }

    @Test
    void validatedPeerCanBeUsedForNettyDispatchWithoutChangingHost() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("localhost"));
                ExperimentalTargetResolver resolver =
                        new ExperimentalTargetResolver(new UpstreamTargetPolicy(Set.of("localhost"), false), 1, 1);
                ExperimentalHttp1SingleAttemptTransport transport = new ExperimentalHttp1SingleAttemptTransport();
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setSoTimeout(2500);
            var observed = callers.submit(() -> {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(2000);
                    byte[] buffer = new byte[8192];
                    int used = 0;
                    while (used < buffer.length) {
                        int read = client.getInputStream().read(buffer, used, buffer.length - used);
                        if (read < 0) throw new IOException("Incomplete request");
                        used += read;
                        String headers = new String(buffer, 0, used, StandardCharsets.US_ASCII);
                        if (headers.contains("\r\n\r\n")) {
                            client.getOutputStream()
                                    .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"
                                            .getBytes(StandardCharsets.US_ASCII));
                            return headers;
                        }
                    }
                    throw new IOException("Request headers too large");
                }
            });
            URI uri = URI.create("http://localhost:" + server.getLocalPort() + "/tool");
            ExperimentalTargetResolver.Target target = resolver.resolve(uri, Duration.ofSeconds(2));
            InetSocketAddress peer = target.peers().stream()
                    .filter(address -> address.getAddress().equals(server.getInetAddress()))
                    .findFirst()
                    .orElseThrow();
            var request = new ExperimentalOutboundExchange.Request(
                    peer,
                    uri.getRawAuthority(),
                    "GET",
                    uri.getRawPath(),
                    Map.of(),
                    new byte[0],
                    Duration.ofSeconds(2),
                    64,
                    64);
            var response = transport.send(request, () -> {}, () -> {}).get(3, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(200);
            assertThat(observed.get(2, TimeUnit.SECONDS)).containsIgnoringCase("host: " + uri.getRawAuthority());
        }
    }

    @Test
    void rejectsPrivateTargetsAndMalformedUrisBeforeReturningPeers() {
        try (ExperimentalTargetResolver resolver =
                new ExperimentalTargetResolver(new UpstreamTargetPolicy(Set.of(), false), 1, 1)) {
            assertThatThrownBy(() -> resolver.resolve(URI.create("http://127.0.0.1:80"), Duration.ofSeconds(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String value : List.of("file:///etc/passwd", "http://user@localhost/", "http://localhost/#fragment")) {
                assertThatThrownBy(() -> resolver.resolve(URI.create(value), Duration.ofSeconds(1)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void stalledLookupTimesOutAndCapacityRemainsBoundedEvenIfLookupIgnoresInterrupt() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExperimentalTargetResolver.Lookup stalled = (host, port) -> {
            started.countDown();
            while (release.getCount() != 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // Simulate a native resolver that cannot be interrupted.
                }
            }
            return new UpstreamTargetPolicy.ValidatedHostPort(host, port, List.of(InetAddress.getLoopbackAddress()));
        };
        try (ExperimentalTargetResolver resolver = new ExperimentalTargetResolver(stalled, 1, 1);
                var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            URI target = URI.create("http://example.test/tool");
            var first = callers.submit(() -> resolver.resolve(target, Duration.ofMillis(300)));
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> first.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(HttpTimeoutException.class);
            var queued = callers.submit(() -> resolver.resolve(target, Duration.ofSeconds(5)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (resolver.queuedCount() != 1 && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(resolver.queuedCount()).isEqualTo(1);
            assertThatThrownBy(() -> resolver.resolve(target, Duration.ofSeconds(1)))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Upstream DNS resolution capacity exhausted");
            queued.cancel(true);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (resolver.queuedCount() != 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(resolver.queuedCount()).isZero();
            assertThatThrownBy(() -> resolver.resolve(target, Duration.ofMillis(100)))
                    .isInstanceOf(HttpTimeoutException.class);
            // A timed-out queued lookup is removed, so another caller is not blocked by stale work.
            assertThatThrownBy(() -> resolver.resolve(target, Duration.ofMillis(100)))
                    .isInstanceOf(HttpTimeoutException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void closeCancelsAnInFlightResolutionPromptly() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExperimentalTargetResolver resolver = new ExperimentalTargetResolver(
                (host, port) -> {
                    started.countDown();
                    while (release.getCount() != 0) {
                        try {
                            release.await();
                        } catch (InterruptedException ignored) {
                            // Simulate uninterruptible DNS; the caller must still be released.
                        }
                    }
                    return new UpstreamTargetPolicy.ValidatedHostPort(
                            host, port, List.of(InetAddress.getLoopbackAddress()));
                },
                1,
                1);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending =
                    callers.submit(() -> resolver.resolve(URI.create("https://example.test"), Duration.ofSeconds(30)));
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            resolver.close();
            assertThatThrownBy(() -> pending.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        } finally {
            release.countDown();
            resolver.close();
        }
    }
}
