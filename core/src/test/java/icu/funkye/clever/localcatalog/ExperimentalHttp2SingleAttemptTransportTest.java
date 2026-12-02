package icu.funkye.clever.localcatalog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalHttp2SingleAttemptTransportTest {
    @Test
    void tlsAlpnAndConcurrentStreamsUseOneConnectionAndIndependentFences() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var origin = request(server, Duration.ofSeconds(5), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 8)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                AtomicInteger fences = new AtomicInteger();
                AtomicInteger permits = new AtomicInteger();
                var calls = new ArrayList<
                        ExperimentalCompletionBoundary.Operation<ExperimentalOutboundExchange.Response>>();
                for (int i = 0; i < 4; i++)
                    calls.add(transport.send(origin, fences::incrementAndGet, permits::incrementAndGet));
                server.awaitRequests(4, Duration.ofSeconds(4));
                assertThat(server.connections()).isEqualTo(1);
                assertThat(server.streams()).isEqualTo(4);
                assertThat(server.streamIds()).doesNotHaveDuplicates();
                assertThat(server.negotiatedH2()).isEqualTo(1);
                server.releaseHeld();
                for (var call : calls) {
                    var result = call.get(4, TimeUnit.SECONDS);
                    assertThat(result.status()).isEqualTo(200);
                    assertThat(new String(result.body(), StandardCharsets.UTF_8))
                            .isEqualTo("{\"ok\":true}");
                }
                assertThat(fences).hasValue(4);
                assertThat(permits).hasValue(4);
                assertThat(server.requests()).isEqualTo(4);
            }
        }
    }

    @Test
    void refusedStreamIsNotRetried() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.RESET);
            var origin = request(server, Duration.ofSeconds(4), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                AtomicInteger checks = new AtomicInteger();
                assertThatThrownBy(() -> transport
                                .send(origin, checks::incrementAndGet, () -> {})
                                .get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(checks).hasValue(1);
                assertThat(server.requests()).isEqualTo(1);
                assertThat(server.streams()).isEqualTo(1);
                assertThat(server.connections()).isEqualTo(1);
            }
        }
    }

    @Test
    void goawayUnprocessedNeverRetriesAndRejectsNewStreams() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.GOAWAY_UNPROCESSED);
            var origin = request(server, Duration.ofSeconds(4), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                assertThatThrownBy(
                                () -> transport.send(origin, () -> {}, () -> {}).get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThatThrownBy(
                                () -> transport.send(origin, () -> {}, () -> {}).get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(server.requests()).isEqualTo(1);
                assertThat(server.streams()).isEqualTo(1);
            }
        }
    }

    @Test
    void goawayAcknowledgedStreamCanFinishButNoNewStreamIsCreated() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.GOAWAY_ACKNOWLEDGED_RESPOND);
            var origin = request(server, Duration.ofSeconds(4), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                assertThat(transport
                                .send(origin, () -> {}, () -> {})
                                .get(5, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                assertThatThrownBy(
                                () -> transport.send(origin, () -> {}, () -> {}).get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(server.requests()).isEqualTo(1);
                assertThat(server.streams()).isEqualTo(1);
            }
        }
    }

    @Test
    void revokedPermitBeforeHeadersSendsNoRequest() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            var origin = request(server, Duration.ofSeconds(4), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                CountDownLatch fenceStarted = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                AtomicBoolean valid = new AtomicBoolean(true);
                var result = transport.send(
                        origin,
                        () -> {
                            fenceStarted.countDown();
                            release.await(2, TimeUnit.SECONDS);
                        },
                        () -> {
                            if (!valid.get()) throw new McpServiceException(-32003, "expired");
                        });
                assertThat(fenceStarted.await(2, TimeUnit.SECONDS)).isTrue();
                valid.set(false);
                release.countDown();
                assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(McpServiceException.class);
                assertThat(server.requests()).isZero();
            }
        }
    }

    @Test
    void responseLimitAndDeadlineDoNotCauseReplay() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            var origin = request(server, Duration.ofSeconds(4), 4);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                assertThatThrownBy(
                                () -> transport.send(origin, () -> {}, () -> {}).get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(server.requests()).isEqualTo(1);
            }
        }
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var origin = request(server, Duration.ofSeconds(3), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                var call = transport.send(request(server, Duration.ofMillis(300), 64), () -> {}, () -> {});
                assertThatThrownBy(() -> call.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(HttpTimeoutException.class);
                assertThat(server.requests()).isEqualTo(1);
            }
        }
    }

    @Test
    void boundedConcurrentStreamsRejectAndCancellationReleasesCapacity() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var origin = request(server, Duration.ofSeconds(5), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 2)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                var first = transport.send(origin, () -> {}, () -> {});
                var second = transport.send(origin, () -> {}, () -> {});
                server.awaitRequests(2, Duration.ofSeconds(3));
                assertThatThrownBy(
                                () -> transport.send(origin, () -> {}, () -> {}).get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(RejectedExecutionException.class);
                assertThat(server.requests()).isEqualTo(2);
                assertThat(first.cancel(true)).isTrue();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.admittedCount() != 1 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.admittedCount()).isEqualTo(1);
                var replacement = transport.send(origin, () -> {}, () -> {});
                server.awaitRequests(3, Duration.ofSeconds(3));
                server.releaseHeld();
                assertThat(second.get(3, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(replacement.get(3, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(server.requests()).isEqualTo(3);
                assertThat(server.connections()).isEqualTo(1);
                assertThat(server.streamIds()).doesNotHaveDuplicates();
            }
        }
    }

    @Test
    void closingDuringAFenceFailsPendingStreamAndDoesNotWrite() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            var origin = request(server, Duration.ofSeconds(5), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 2)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                CountDownLatch started = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                var result = transport.send(
                        origin,
                        () -> {
                            started.countDown();
                            release.await(4, TimeUnit.SECONDS);
                        },
                        () -> {});
                try {
                    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                    Thread one = Thread.ofPlatform().start(transport::close);
                    Thread two = Thread.ofPlatform().start(transport::close);
                    one.join(2000);
                    two.join(2000);
                    release.countDown();
                    assertThatThrownBy(() -> result.get(2, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(IOException.class);
                    assertThat(server.requests()).isZero();
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (transport.admittedCount() != 0 && System.nanoTime() < until) Thread.sleep(5);
                    assertThat(transport.admittedCount()).isZero();
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void invalidHostnameAndUntrustedCertificateStopBeforeAnyRequest() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            var valid = request(server, Duration.ofSeconds(4), 64);
            var wrongHost = new ExperimentalOutboundExchange.Request(
                    server.peer(),
                    "wrong.invalid:" + server.port(),
                    "POST",
                    "/tool",
                    Map.of(),
                    new byte[0],
                    Duration.ofSeconds(4),
                    1024,
                    64,
                    true);
            try (var wrong = new ExperimentalHttp2SingleAttemptTransport(wrongHost, server.trustedContext(), 2);
                    var untrusted = new ExperimentalHttp2SingleAttemptTransport(valid, 2)) {
                assertThatThrownBy(() -> wrong.ready().get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThatThrownBy(() -> untrusted.ready().get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(server.requests()).isZero();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"http/1.1, H2 TLS handshake failed", "'', H2 ALPN did not negotiate h2"})
    void incompatibleOrMissingAlpnFailsWithoutSendingAnHttpRequest(String protocol, String message) throws Exception {
        try (var certificates = new ExperimentalH2UpstreamFixture();
                var server = new TlsProtocolFixture(certificates.serverContext(), protocol)) {
            var origin = new ExperimentalOutboundExchange.Request(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()),
                    "localhost:" + server.port(),
                    "POST",
                    "/tool",
                    Map.of(),
                    "{}".getBytes(StandardCharsets.UTF_8),
                    Duration.ofSeconds(3),
                    1024,
                    64,
                    true);
            try (var transport =
                    new ExperimentalHttp2SingleAttemptTransport(origin, certificates.trustedContext(), 2)) {
                assertThatThrownBy(() -> transport.ready().get(4, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class)
                        .satisfies(error ->
                                assertThat(error.getCause()).hasMessage(message).hasNoCause());
                assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(server.httpBytes).hasValue(0);
            }
        }
    }

    @Test
    void handshakeDiagnosticsReportOnlyExceptionTypesWithoutDispatching() throws Exception {
        Logger pipeline = (Logger) LoggerFactory.getLogger(io.netty.channel.DefaultChannelPipeline.class);
        Logger diagnostics = (Logger) LoggerFactory.getLogger("icu.funkye.clever.caught-exceptions");
        Level priorPipeline = pipeline.getLevel();
        Level priorDiagnostics = diagnostics.getLevel();
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        pipeline.addAppender(events);
        diagnostics.addAppender(events);
        pipeline.setLevel(Level.WARN);
        diagnostics.setLevel(Level.ERROR);
        try (var server = new ExperimentalH2UpstreamFixture()) {
            javax.net.ssl.X509TrustManager rejecting = new javax.net.ssl.X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String auth) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    throw new CertificateException("fixture-sensitive-marker");
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            var context = javax.net.ssl.SSLContext.getInstance("TLS");
            context.init(null, new javax.net.ssl.TrustManager[] {rejecting}, null);
            var transport =
                    new ExperimentalHttp2SingleAttemptTransport(request(server, Duration.ofSeconds(4), 64), context, 2);
            try {
                assertThatThrownBy(() -> transport.ready().get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class)
                        .satisfies(error -> assertThat(error.getCause())
                                .hasMessage("H2 TLS handshake failed")
                                .hasNoCause());
            } finally {
                transport.close();
                assertThat(transport.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(events.list)
                    .filteredOn(event -> event.getLoggerName().equals(diagnostics.getName()))
                    .filteredOn(event ->
                            event.getFormattedMessage().contains("catchSite=ExperimentalHttp2SingleAttemptTransport#"))
                    .singleElement()
                    .satisfies(event -> {
                        assertThat(event.getFormattedMessage())
                                .contains("catchSite=ExperimentalHttp2SingleAttemptTransport#tlsHandshake")
                                .contains("category=tls")
                                .contains(
                                        "javax.net.ssl.SSLHandshakeException <- java.security.cert.CertificateException");
                        assertThat(event.getThrowableProxy()).isNull();
                    });
            for (var event : events.list) {
                assertThat(event.getFormattedMessage()).doesNotContain("fixture-sensitive-marker");
                for (var cause = event.getThrowableProxy(); cause != null; cause = cause.getCause()) {
                    if (cause.getMessage() != null)
                        assertThat(cause.getMessage()).doesNotContain("fixture-sensitive-marker");
                }
            }
            assertThat(server.streams()).isZero();
            assertThat(server.requests()).isZero();
        } finally {
            pipeline.detachAppender(events);
            diagnostics.detachAppender(events);
            pipeline.setLevel(priorPipeline);
            diagnostics.setLevel(priorDiagnostics);
            events.stop();
        }
    }

    @Test
    void blockedReadyContinuationDoesNotBlockAnEstablishedStream() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture();
                var gate = new GateProxy(server.peer())) {
            var origin = new ExperimentalOutboundExchange.Request(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), gate.port()),
                    "localhost:" + gate.port(),
                    "POST",
                    "/tool",
                    Map.of(),
                    "{}".getBytes(StandardCharsets.UTF_8),
                    Duration.ofSeconds(5),
                    1024,
                    64,
                    true);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 2)) {
                CountDownLatch callbackStarted = new CountDownLatch(1);
                CountDownLatch releaseCallback = new CountDownLatch(1);
                var ready = transport.ready();
                ready.thenRun(() -> {
                    callbackStarted.countDown();
                    try {
                        releaseCallback.await(4, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                gate.release.countDown();
                try {
                    assertThat(callbackStarted.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(transport
                                    .send(origin, () -> {}, () -> {})
                                    .get(3, TimeUnit.SECONDS)
                                    .status())
                            .isEqualTo(200);
                } finally {
                    releaseCallback.countDown();
                }
            }
        }
    }

    private static final class GateProxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicReference<Socket> client = new AtomicReference<>();
        private final AtomicReference<Socket> upstream = new AtomicReference<>();
        private final Thread worker;

        GateProxy(InetSocketAddress target) throws IOException {
            worker = Thread.ofPlatform().start(() -> {
                try (Socket inbound = server.accept()) {
                    client.set(inbound);
                    release.await(3, TimeUnit.SECONDS);
                    try (Socket outbound = new Socket()) {
                        outbound.connect(target, 2000);
                        upstream.set(outbound);
                        Thread upload = Thread.ofPlatform().start(() -> pump(inbound, outbound));
                        pump(outbound, inbound);
                        upload.join(2000);
                    }
                } catch (IOException ignored) {
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }

        private static void pump(Socket from, Socket to) {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException ignored) {
            }
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            release.countDown();
            server.close();
            if (client.get() != null) client.get().close();
            if (upstream.get() != null) upstream.get().close();
            worker.join(3000);
        }
    }

    private static final class TlsProtocolFixture implements AutoCloseable {
        private final SSLServerSocket server;
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicInteger httpBytes = new AtomicInteger();
        private final Thread worker;

        TlsProtocolFixture(javax.net.ssl.SSLContext context, String protocol) throws IOException {
            server = (SSLServerSocket)
                    context.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getLoopbackAddress());
            if (!protocol.isEmpty()) {
                var parameters = server.getSSLParameters();
                parameters.setApplicationProtocols(new String[] {protocol});
                server.setSSLParameters(parameters);
            }
            worker = Thread.ofPlatform().start(() -> {
                try (SSLSocket socket = (SSLSocket) server.accept()) {
                    socket.setSoTimeout(2000);
                    socket.startHandshake();
                    if (socket.getInputStream().read() >= 0) httpBytes.incrementAndGet();
                } catch (IOException ignored) {
                    // Incompatible ALPN or the fixture timeout closes the socket.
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

    @Test
    void blockedUserCompletionDoesNotBlockOtherStreamsOrDeadlines() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var origin = request(server, Duration.ofSeconds(5), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 4)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                CountDownLatch callbackStarted = new CountDownLatch(1);
                CountDownLatch releaseCallback = new CountDownLatch(1);
                var first = transport.send(origin, () -> {}, () -> {});
                server.awaitRequests(1, Duration.ofSeconds(3));
                first.thenRun(() -> {
                    callbackStarted.countDown();
                    try {
                        releaseCallback.await(4, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
                server.mode(ExperimentalH2UpstreamFixture.Mode.NORMAL);
                server.releaseHeld();
                try {
                    assertThat(callbackStarted.await(2, TimeUnit.SECONDS)).isTrue();
                    var second = transport.send(request(server, Duration.ofMillis(700), 64), () -> {}, () -> {});
                    assertThat(second.get(2, TimeUnit.SECONDS).status()).isEqualTo(200);
                    server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
                    var stalled = transport.send(request(server, Duration.ofMillis(300), 64), () -> {}, () -> {});
                    assertThatThrownBy(() -> stalled.get(2, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(HttpTimeoutException.class);
                } finally {
                    releaseCallback.countDown();
                }
            }
        }
    }

    @Test
    void saturatedCompletionSlotsRejectBeforeDispatchAndClosePreservesResults() throws Exception {
        try (var server = new ExperimentalH2UpstreamFixture()) {
            server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
            var origin = request(server, Duration.ofSeconds(5), 64);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(origin, server.trustedContext(), 2)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                CountDownLatch blocked = new CountDownLatch(3);
                CountDownLatch release = new CountDownLatch(1);
                var first = transport.send(origin, () -> {}, () -> {});
                var second = transport.send(origin, () -> {}, () -> {});
                first.thenRun(() -> {
                    blocked.countDown();
                    await(release);
                });
                second.thenRun(() -> {
                    blocked.countDown();
                    await(release);
                });
                try {
                    server.awaitRequests(2, Duration.ofSeconds(3));
                    server.releaseHeld();
                    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (blocked.getCount() > 1 && System.nanoTime() < until) Thread.sleep(5);
                    assertThat(blocked.getCount()).isEqualTo(1);
                    until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (transport.admittedCount() != 0 && System.nanoTime() < until) Thread.sleep(5);
                    assertThat(transport.admittedCount()).isZero();
                    server.mode(ExperimentalH2UpstreamFixture.Mode.HOLD);
                    var third = transport.send(origin, () -> {}, () -> {});
                    third.thenRun(() -> {
                        blocked.countDown();
                        await(release);
                    });
                    server.awaitRequests(3, Duration.ofSeconds(3));
                    server.releaseHeld();
                    assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() ->
                                    transport.send(origin, () -> {}, () -> {}).get(2, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(RejectedExecutionException.class);
                    assertThat(server.requests()).isEqualTo(3);
                    transport.close();
                    assertThat(first.get(2, TimeUnit.SECONDS).status()).isEqualTo(200);
                    assertThat(second.get(2, TimeUnit.SECONDS).status()).isEqualTo(200);
                    assertThat(third.get(2, TimeUnit.SECONDS).status()).isEqualTo(200);
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test
    void flowControlledLargeBodyIsBoundedAndDoesNotBlockAnotherStream() throws Exception {
        try (var certificates = new ExperimentalH2UpstreamFixture();
                var server = new ExperimentalH2FlowFixture(certificates.serverContext())) {
            byte[] largeBody = new byte[256 * 1024];
            var large = new ExperimentalOutboundExchange.Request(
                    server.peer(),
                    server.authority(),
                    "POST",
                    "/large",
                    Map.of(),
                    largeBody,
                    Duration.ofSeconds(10),
                    largeBody.length,
                    64,
                    true);
            var small = new ExperimentalOutboundExchange.Request(
                    server.peer(),
                    server.authority(),
                    "POST",
                    "/small",
                    Map.of(),
                    new byte[] {1, 2},
                    Duration.ofSeconds(5),
                    1024,
                    64,
                    true);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(
                    large, certificates.trustedContext(), 4, largeBody.length + 2L)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                assertThat(server.awaitSettings()).isTrue();
                var largeCall = transport.send(large, () -> {}, () -> {});
                assertThat(server.awaitLargeHeaders()).isTrue();
                assertThatThrownBy(() -> largeCall.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(transport
                                .send(small, () -> {}, () -> {})
                                .get(3, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                var tooMuch = new ExperimentalOutboundExchange.Request(
                        server.peer(),
                        server.authority(),
                        "POST",
                        "/small",
                        Map.of(),
                        new byte[] {1, 2, 3},
                        Duration.ofSeconds(3),
                        1024,
                        64,
                        true);
                assertThatThrownBy(() ->
                                transport.send(tooMuch, () -> {}, () -> {}).get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(RejectedExecutionException.class);
                assertThat(server.streams()).isEqualTo(2);
                assertThat(transport.pendingBytes()).isEqualTo(largeBody.length);
                assertThat(transport.maxObservedPendingFrames()).isLessThanOrEqualTo(2);
                server.resumeLarge();
                assertThat(largeCall.get(8, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(server.largeBytes()).isEqualTo(largeBody.length);
                assertThat(server.completed()).isEqualTo(2);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.pendingBytes() != 0 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.pendingBytes()).isZero();
            }
        }
    }

    @Test
    void exhaustedConnectionWindowBackpressuresBothStreamsAndRecovers() throws Exception {
        try (var certificates = new ExperimentalH2UpstreamFixture();
                var server = new ExperimentalH2FlowFixture(certificates.serverContext(), 65535)) {
            byte[] largeBody = new byte[256 * 1024];
            var large = new ExperimentalOutboundExchange.Request(
                    server.peer(),
                    server.authority(),
                    "POST",
                    "/large",
                    Map.of(),
                    largeBody,
                    Duration.ofSeconds(10),
                    largeBody.length,
                    64,
                    true);
            var small = new ExperimentalOutboundExchange.Request(
                    server.peer(),
                    server.authority(),
                    "POST",
                    "/small",
                    Map.of(),
                    new byte[] {1, 2},
                    Duration.ofSeconds(5),
                    1024,
                    64,
                    true);
            try (var transport = new ExperimentalHttp2SingleAttemptTransport(
                    large, certificates.trustedContext(), 4, largeBody.length + 2L)) {
                transport.ready().get(4, TimeUnit.SECONDS);
                assertThat(server.awaitSettings()).isTrue();
                var largeCall = transport.send(large, () -> {}, () -> {});
                assertThat(server.awaitLargeHeaders()).isTrue();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (server.connectionWindow() != 0 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(server.connectionWindow()).isZero();
                var smallCall = transport.send(small, () -> {}, () -> {});
                assertThatThrownBy(() -> smallCall.get(250, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(transport.maxObservedPendingFrames()).isLessThanOrEqualTo(2);
                server.resumeLarge();
                assertThat(largeCall.get(8, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(smallCall.get(4, TimeUnit.SECONDS).status()).isEqualTo(200);
                assertThat(server.largeBytes()).isEqualTo(largeBody.length);
                assertThat(server.completed()).isEqualTo(2);
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static ExperimentalOutboundExchange.Request request(
            ExperimentalH2UpstreamFixture server, Duration deadline, int maxBytes) {
        return new ExperimentalOutboundExchange.Request(
                server.peer(),
                server.authority(),
                "POST",
                "/tool",
                Map.of(),
                "{}".getBytes(StandardCharsets.UTF_8),
                deadline,
                1024,
                maxBytes,
                true);
    }
}
