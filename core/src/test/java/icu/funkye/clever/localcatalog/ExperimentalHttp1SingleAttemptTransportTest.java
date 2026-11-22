package icu.funkye.clever.localcatalog;

import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalHttp1SingleAttemptTransportTest {
    @Test
    void readsHttp10AndHttp11WithoutRepeatingTheRequest() throws Exception {
        for (String version : List.of("HTTP/1.0", "HTTP/1.1")) {
            byte[] wire = (version + " 200 OK\r\nContent-Length: 2\r\nX-Test: yes\r\n\r\n{}")
                    .getBytes(StandardCharsets.US_ASCII);
            try (Fixture server = new Fixture(wire, false);
                    var transport = new ExperimentalHttp1SingleAttemptTransport()) {
                AtomicInteger checks = new AtomicInteger();
                var response = transport
                        .send(request(server, Duration.ofSeconds(2), 64), checks::incrementAndGet, () -> {})
                        .get(3, TimeUnit.SECONDS);
                assertThat(response.status()).isEqualTo(200);
                assertThat(response.body()).isEqualTo("{}".getBytes(StandardCharsets.US_ASCII));
                assertThat(server.requests).hasValue(1);
                assertThat(checks).hasValue(1);
            }
        }
    }

    @Test
    void blockedUserCompletionDoesNotBlockOtherRequestsOrDeadlines() throws Exception {
        byte[] success = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.US_ASCII);
        byte[] stalled = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n01".getBytes(StandardCharsets.US_ASCII);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        try (Fixture firstServer = new Fixture(success, false, releaseResponse);
                Fixture secondServer = new Fixture(success, false);
                Fixture stalledServer = new Fixture(stalled, true);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            CountDownLatch callbackStarted = new CountDownLatch(1);
            CountDownLatch releaseCallback = new CountDownLatch(1);
            var first = transport.send(request(firstServer, Duration.ofSeconds(4), 64), () -> {}, () -> {});
            assertThat(firstServer.received.await(2, TimeUnit.SECONDS)).isTrue();
            first.thenRun(() -> {
                callbackStarted.countDown();
                try {
                    releaseCallback.await(4, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            releaseResponse.countDown();
            try {
                assertThat(callbackStarted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(transport
                                .send(request(secondServer, Duration.ofSeconds(1), 64), () -> {}, () -> {})
                                .get(2, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                var stalledCall =
                        transport.send(request(stalledServer, Duration.ofMillis(300), 64), () -> {}, () -> {});
                assertThatThrownBy(() -> stalledCall.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
            } finally {
                releaseCallback.countDown();
            }
        }
    }

    @Test
    void readsCloseDelimitedHttp10AndInformationalResponses() throws Exception {
        for (String wire : List.of(
                "HTTP/1.0 200 OK\r\n\r\n{}",
                "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 103 Early Hints\r\nX-Test: x\r\n\r\n"
                        + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")) {
            try (Fixture server = new Fixture(wire.getBytes(StandardCharsets.US_ASCII), false);
                    var transport = new ExperimentalHttp1SingleAttemptTransport()) {
                var response = transport
                        .send(request(server, Duration.ofSeconds(2), 64), () -> {}, () -> {})
                        .get(3, TimeUnit.SECONDS);
                assertThat(response.status()).isEqualTo(200);
                assertThat(response.body()).isEqualTo("{}".getBytes(StandardCharsets.US_ASCII));
                assertThat(server.requests).hasValue(1);
            }
        }
    }

    @Test
    void closedWithoutHeadersIsNotRetriedEvenWhenTheToolWasExecuted() throws Exception {
        try (Fixture server = new Fixture(new byte[0], false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> transport
                            .send(request(server, Duration.ofSeconds(2), 64), checks::incrementAndGet, () -> {})
                            .get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(server.requests).hasValue(1);
            assertThat(checks).hasValue(1);
        }
    }

    @Test
    void deniedFenceWritesNoRequestBytes() throws Exception {
        try (Fixture server = new Fixture(new byte[0], false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            assertThatThrownBy(() -> transport
                            .send(
                                    request(server, Duration.ofSeconds(2), 64),
                                    () -> {
                                        throw new McpServiceException(-32003, "denied");
                                    },
                                    () -> {})
                            .get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(McpServiceException.class);
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(server.requests).hasValue(0);
        }
    }

    @Test
    void responseLimitAndFullBodyDeadlineAreEnforced() throws Exception {
        byte[] tooLarge = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n0123456789".getBytes(StandardCharsets.US_ASCII);
        try (Fixture server = new Fixture(tooLarge, false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            assertThatThrownBy(() -> transport
                            .send(request(server, Duration.ofSeconds(2), 4), () -> {}, () -> {})
                            .get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
        byte[] chunked = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        try (Fixture server = new Fixture(chunked, false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            assertThatThrownBy(() -> transport
                            .send(request(server, Duration.ofSeconds(2), 4), () -> {}, () -> {})
                            .get(3, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
        byte[] stalled = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n01".getBytes(StandardCharsets.US_ASCII);
        try (Fixture server = new Fixture(stalled, true);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            long start = System.nanoTime();
            assertThatThrownBy(() -> transport
                            .send(request(server, Duration.ofMillis(250), 64), () -> {}, () -> {})
                            .get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(HttpTimeoutException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
        }
    }

    @Test
    void cancellationClosesAnInFlightConnection() throws Exception {
        byte[] stalled = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n01".getBytes(StandardCharsets.US_ASCII);
        try (Fixture server = new Fixture(stalled, true);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            var result = transport.send(request(server, Duration.ofSeconds(5), 64), () -> {}, () -> {});
            assertThat(server.received.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isTrue();
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                    .isInstanceOfAny(ExecutionException.class, java.util.concurrent.CancellationException.class);
        }
    }

    @Test
    void rejectsRequestBodyAboveTheLimitBeforeConnecting() {
        assertThatThrownBy(() -> new ExperimentalOutboundExchange.Request(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), 12345),
                        "localhost:12345",
                        "POST",
                        "/tool",
                        Map.of(),
                        new byte[5],
                        Duration.ofSeconds(1),
                        4,
                        64))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void closingTransportFailsOutstandingWork() throws Exception {
        byte[] stalled = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n01".getBytes(StandardCharsets.US_ASCII);
        try (Fixture server = new Fixture(stalled, true)) {
            var transport = new ExperimentalHttp1SingleAttemptTransport();
            var result = transport.send(request(server, Duration.ofSeconds(5), 64), () -> {}, () -> {});
            assertThat(server.received.await(2, TimeUnit.SECONDS)).isTrue();
            transport.close();
            assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    void closingWhileFenceIsPendingPreventsDispatch() throws Exception {
        try (Fixture server = new Fixture(new byte[0], false)) {
            var transport = new ExperimentalHttp1SingleAttemptTransport();
            CountDownLatch fenceStarted = new CountDownLatch(1);
            CountDownLatch releaseFence = new CountDownLatch(1);
            var result = transport.send(
                    request(server, Duration.ofSeconds(5), 64),
                    () -> {
                        fenceStarted.countDown();
                        releaseFence.await(2, TimeUnit.SECONDS);
                    },
                    () -> {});
            try {
                assertThat(fenceStarted.await(2, TimeUnit.SECONDS)).isTrue();
                transport.close();
                releaseFence.countDown();
                assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(server.requests).hasValue(0);
            } finally {
                releaseFence.countDown();
                transport.close();
            }
        }
    }

    @Test
    void revokedPermitAfterFencePreventsAnyRequestBytes() throws Exception {
        try (Fixture server = new Fixture(new byte[0], false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            AtomicBoolean permitValid = new AtomicBoolean(true);
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var result = transport.send(
                    request(server, Duration.ofSeconds(2), 64),
                    () -> {
                        started.countDown();
                        release.await(1, TimeUnit.SECONDS);
                    },
                    () -> {
                        if (!permitValid.get()) throw new McpServiceException(-32003, "expired");
                    });
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            permitValid.set(false);
            release.countDown();
            assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(McpServiceException.class);
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(server.requests).hasValue(0);
        }
    }

    @Test
    void boundedQueueRejectsOverloadAndRemovesCancelledOrExpiredFences() throws Exception {
        try (MultiFixture server = new MultiFixture();
                var transport = new ExperimentalHttp1SingleAttemptTransport(1, 1, 3)) {
            CountDownLatch active = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger forbidden = new AtomicInteger();
            var first = transport.send(
                    request(server.port(), Duration.ofSeconds(5), 64),
                    () -> {
                        active.countDown();
                        release.await(4, TimeUnit.SECONDS);
                    },
                    () -> {});
            try {
                assertThat(active.await(2, TimeUnit.SECONDS)).isTrue();
                var cancelled = transport.send(
                        request(server.port(), Duration.ofSeconds(5), 64), forbidden::incrementAndGet, () -> {});
                awaitQueueSize(transport, 1);
                assertThat(cancelled.cancel(true)).isTrue();
                awaitQueueSize(transport, 0);
                awaitAdmittedCount(transport, 1);
                var expired = transport.send(
                        request(server.port(), Duration.ofSeconds(1), 64), forbidden::incrementAndGet, () -> {});
                awaitQueueSize(transport, 1);
                var overloaded = transport.send(
                        request(server.port(), Duration.ofSeconds(5), 64), forbidden::incrementAndGet, () -> {});
                assertThatThrownBy(() -> overloaded.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(RejectedExecutionException.class);
                assertThatThrownBy(() -> expired.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
                awaitQueueSize(transport, 0);
                release.countDown();
                first.cancel(true);
                assertThat(forbidden).hasValue(0);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void inflightAdmissionRejectsBeforeOpeningAConnectionAndCancellationReleasesCapacity() throws Exception {
        try (MultiFixture server = new MultiFixture(false);
                var transport = new ExperimentalHttp1SingleAttemptTransport(2, 2, 2)) {
            CountDownLatch active = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            var first = transport.send(
                    request(server.port(), Duration.ofSeconds(5), 64),
                    () -> {
                        active.countDown();
                        release.await(4, TimeUnit.SECONDS);
                    },
                    () -> {});
            var second = transport.send(
                    request(server.port(), Duration.ofSeconds(5), 64),
                    () -> {
                        active.countDown();
                        release.await(4, TimeUnit.SECONDS);
                    },
                    () -> {});
            try {
                assertThat(active.await(2, TimeUnit.SECONDS)).isTrue();
                // A completed TCP connect does not imply that accept() has run.
                assertThat(server.sockets).isEmpty();
                server.allowAccepts();
                assertThat(server.firstTwoAccepted.await(2, TimeUnit.SECONDS)).isTrue();
                var rejected = transport.send(request(server.port(), Duration.ofSeconds(5), 64), () -> {}, () -> {});
                assertThatThrownBy(() -> rejected.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(RejectedExecutionException.class);
                assertThat(server.sockets).hasSize(2);
                assertThat(server.thirdAccepted.await(250, TimeUnit.MILLISECONDS))
                        .isFalse();
                assertThat(first.cancel(true)).isTrue();
                awaitAdmittedCount(transport, 1);
                CountDownLatch replacementFence = new CountDownLatch(1);
                var replacement = transport.send(
                        request(server.port(), Duration.ofSeconds(5), 64),
                        () -> {
                            replacementFence.countDown();
                            release.await(4, TimeUnit.SECONDS);
                        },
                        () -> {});
                assertThat(replacementFence.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(server.thirdAccepted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(server.sockets).hasSize(3);
                replacement.cancel(true);
                second.cancel(true);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void malformedHeadersFailBeforeTheFinalPermitAndBeforeWriting() throws Exception {
        try (Fixture server = new Fixture(new byte[0], false);
                var transport = new ExperimentalHttp1SingleAttemptTransport()) {
            AtomicBoolean permitCalled = new AtomicBoolean();
            var request = new ExperimentalOutboundExchange.Request(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()),
                    "localhost:" + server.port(),
                    "GET",
                    "/tool",
                    Map.of("X-Test", List.of("bad\r\nvalue")),
                    new byte[0],
                    Duration.ofSeconds(2),
                    1024,
                    64);
            assertThatThrownBy(() -> transport
                            .send(request, () -> {}, () -> permitCalled.set(true))
                            .get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
            assertThat(permitCalled).isFalse();
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(server.requests).hasValue(0);
        }
    }

    private static void awaitQueueSize(ExperimentalHttp1SingleAttemptTransport transport, int expected)
            throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (transport.pendingFenceCount() != expected && System.nanoTime() < until) Thread.sleep(5);
        assertThat(transport.pendingFenceCount()).isEqualTo(expected);
    }

    private static void awaitAdmittedCount(ExperimentalHttp1SingleAttemptTransport transport, int expected)
            throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (transport.admittedCount() != expected && System.nanoTime() < until) Thread.sleep(5);
        assertThat(transport.admittedCount()).isEqualTo(expected);
    }

    private static ExperimentalOutboundExchange.Request request(Fixture server, Duration timeout, int maxBytes) {
        return request(server.port(), timeout, maxBytes);
    }

    private static ExperimentalOutboundExchange.Request request(int port, Duration timeout, int maxBytes) {
        return new ExperimentalOutboundExchange.Request(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port),
                "localhost:" + port,
                "GET",
                "/tool",
                Map.of(),
                new byte[0],
                timeout,
                1024,
                maxBytes);
    }

    private static final class MultiFixture implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final CountDownLatch acceptAllowed;
        private final CountDownLatch firstTwoAccepted = new CountDownLatch(2);
        private final CountDownLatch thirdAccepted = new CountDownLatch(1);
        private final Thread worker;

        MultiFixture() throws IOException {
            this(true);
        }

        MultiFixture(boolean acceptsAllowed) throws IOException {
            acceptAllowed = new CountDownLatch(acceptsAllowed ? 0 : 1);
            worker = Thread.ofPlatform().start(() -> {
                try {
                    acceptAllowed.await();
                    while (!server.isClosed()) {
                        sockets.add(server.accept());
                        firstTwoAccepted.countDown();
                        if (sockets.size() >= 3) thirdAccepted.countDown();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (IOException ignored) {
                    // Closing the fixture terminates accept.
                }
            });
        }

        void allowAccepts() {
            acceptAllowed.countDown();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            allowAccepts();
            server.close();
            worker.join(3000);
            for (Socket socket : sockets) socket.close();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        private final AtomicInteger requests = new AtomicInteger();
        private final CountDownLatch received = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);
        private final Thread worker;

        Fixture(byte[] response, boolean stall) throws IOException {
            this(response, stall, new CountDownLatch(0));
        }

        Fixture(byte[] response, boolean stall, CountDownLatch releaseResponse) throws IOException {
            server.setSoTimeout(response.length == 0 ? 500 : 2500);
            worker = Thread.ofPlatform().start(() -> {
                try {
                    do {
                        try (Socket socket = server.accept()) {
                            socket.setSoTimeout(2500);
                            ByteArrayOutputStream input = new ByteArrayOutputStream();
                            int value;
                            while ((value = socket.getInputStream().read()) >= 0) {
                                input.write(value);
                                byte[] bytes = input.toByteArray();
                                int length = bytes.length;
                                if (length >= 4
                                        && bytes[length - 4] == '\r'
                                        && bytes[length - 3] == '\n'
                                        && bytes[length - 2] == '\r'
                                        && bytes[length - 1] == '\n') {
                                    requests.incrementAndGet();
                                    received.countDown();
                                    releaseResponse.await(3, TimeUnit.SECONDS);
                                    socket.getOutputStream().write(response);
                                    socket.getOutputStream().flush();
                                    if (stall) socket.getInputStream().read();
                                    break;
                                }
                            }
                        }
                    } while (response.length == 0);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (SocketTimeoutException ignored) {
                    // A denied request may never open or write to the socket.
                } catch (IOException ignored) {
                    // Cancellation closes the synthetic connection.
                } finally {
                    done.countDown();
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            server.close();
            worker.join(3000);
        }
    }
}
