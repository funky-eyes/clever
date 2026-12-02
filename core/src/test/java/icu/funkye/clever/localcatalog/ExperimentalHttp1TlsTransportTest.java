package icu.funkye.clever.localcatalog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperimentalHttp1TlsTransportTest {
    @TempDir
    static Path directory;

    private static SSLContext serverContext;
    private static SSLContext trustedContext;
    private static X509ExtendedTrustManager trustedManager;

    @BeforeAll
    static void generateIsolatedCertificate() throws Exception {
        Path storePath = directory.resolve("fixture.p12");
        String keytool =
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process process = new ProcessBuilder(
                        keytool,
                        "-genkeypair",
                        "-alias",
                        "fixture",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=dns:localhost,ip:127.0.0.1,ip:::1",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        storePath.toString(),
                        "-storepass",
                        "fixture-pass",
                        "-keypass",
                        "fixture-pass",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream input = java.nio.file.Files.newInputStream(storePath)) {
            keys.load(input, "fixture-pass".toCharArray());
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "fixture-pass".toCharArray());
        serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagers.getKeyManagers(), null, null);
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trust);
        trustedManager = (X509ExtendedTrustManager) trustManagers.getTrustManagers()[0];
        trustedContext = SSLContext.getInstance("TLS");
        trustedContext.init(null, trustManagers.getTrustManagers(), null);
    }

    @Test
    void trustedTlsVerifiesHostnameSendsSniAndOnlyThenRunsFence() throws Exception {
        try (TlsFixture server = new TlsFixture(false);
                var transport = trustedTransport()) {
            AtomicInteger checks = new AtomicInteger();
            AtomicInteger permits = new AtomicInteger();
            var response = transport
                    .send(
                            request(server.port(), "localhost", Duration.ofSeconds(3), 64),
                            () -> {
                                assertThat(server.handshakeSeen.await(2, TimeUnit.SECONDS))
                                        .isTrue();
                                checks.incrementAndGet();
                            },
                            permits::incrementAndGet)
                    .get(4, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("{}".getBytes(StandardCharsets.US_ASCII));
            assertThat(checks).hasValue(1);
            assertThat(permits).hasValue(1);
            assertThat(server.requests).hasValue(1);
            assertThat(server.sni.get()).isEqualTo("localhost");
        }
    }

    @Test
    void trustedIpSanIsVerifiedWithoutSendingIpAsSni() throws Exception {
        try (TlsFixture server = new TlsFixture(false);
                var transport = trustedTransport()) {
            var response = transport
                    .send(request(server.port(), "127.0.0.1", Duration.ofSeconds(3), 64), () -> {}, () -> {})
                    .get(4, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(200);
            assertThat(server.requests).hasValue(1);
            assertThat(server.sni.get()).isNull();
        }
    }

    @Test
    void trustedIpv6SanIsVerifiedWithoutSendingIpAsSni() throws Exception {
        InetAddress ipv6 = InetAddress.ofLiteral("::1");
        try (ServerSocket ignored = new ServerSocket(0, 1, ipv6)) {
            // Probe support before creating the real TLS fixture.
        } catch (IOException unavailable) {
            Assumptions.assumeTrue(false, "IPv6 loopback unavailable");
        }
        try (TlsFixture server = new TlsFixture(false, ipv6, 0);
                var transport = trustedTransport()) {
            var request = new ExperimentalOutboundExchange.Request(
                    new InetSocketAddress(ipv6, server.port()),
                    "[::1]:" + server.port(),
                    "GET",
                    "/tool",
                    Map.of(),
                    new byte[0],
                    Duration.ofSeconds(3),
                    1024,
                    64,
                    true);
            assertThat(transport
                            .send(request, () -> {}, () -> {})
                            .get(4, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(200);
            assertThat(server.requests).hasValue(1);
            assertThat(server.sni.get()).isNull();
        }
    }

    @Test
    void handshakeMayExceedNettysDefaultWhileWithinTheRequestDeadline() throws Exception {
        try (TlsFixture server = new TlsFixture(false, InetAddress.getLoopbackAddress(), 10_200);
                var transport = trustedTransport()) {
            var request = request(server.port(), "localhost", Duration.ofSeconds(15), 64);
            assertThat(transport
                            .tlsHandler(request, new java.util.concurrent.CompletableFuture<>())
                            .getHandshakeTimeoutMillis())
                    .isZero();
            AtomicInteger checks = new AtomicInteger();
            assertThat(transport
                            .send(request, checks::incrementAndGet, () -> {})
                            .get(17, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(200);
            assertThat(checks).hasValue(1);
            assertThat(server.requests).hasValue(1);
        }
    }

    @Test
    void wrongHostnameAndDefaultUntrustedCertificateNeverDispatch() throws Exception {
        try (TlsFixture server = new TlsFixture(false);
                var trusted = trustedTransport();
                var defaults = new ExperimentalHttp1SingleAttemptTransport()) {
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> trusted.send(
                                    request(server.port(), "wrong.invalid", Duration.ofSeconds(3), 64),
                                    checks::incrementAndGet,
                                    () -> {})
                            .get(4, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThatThrownBy(() -> defaults.send(
                                    request(server.port(), "localhost", Duration.ofSeconds(3), 64),
                                    checks::incrementAndGet,
                                    () -> {})
                            .get(4, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThatThrownBy(() -> trusted.send(
                                    request(server.port(), "127.0.0.2", Duration.ofSeconds(3), 64),
                                    checks::incrementAndGet,
                                    () -> {})
                            .get(4, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThat(checks).hasValue(0);
            assertThat(server.requests).hasValue(0);
        }
    }

    @Test
    void handshakeDiagnosticsReportExceptionTypesWithoutCertificateMessages() throws Exception {
        String marker = "http1-certificate-sensitive-marker";
        var diagnostic = new CompletableFuture<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger("icu.funkye.clever.caught-exceptions");
        Level previousLevel = logger.getLevel();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("ExperimentalHttp1SingleAttemptTransport#tlsHandshake")) {
                    diagnostic.complete(event);
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.ERROR);

        try {
            var rejecting = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String auth) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                    throw new CertificateException(marker);
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            var rejectingContext = SSLContext.getInstance("TLS");
            rejectingContext.init(null, new TrustManager[] {rejecting}, null);
            try (var server = new TlsFixture(false);
                    var transport = new ExperimentalHttp1SingleAttemptTransport(2, 64, 66, rejectingContext)) {
                var fences = new AtomicInteger();
                assertThatThrownBy(() -> transport
                                .send(
                                        request(server.port(), "localhost", Duration.ofSeconds(3), 64),
                                        fences::incrementAndGet,
                                        () -> {})
                                .get(4, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .cause()
                        .isExactlyInstanceOf(IOException.class)
                        .hasMessage("Experimental TLS handshake failed")
                        .hasNoCause();

                var event = diagnostic.get(3, TimeUnit.SECONDS);
                assertThat(event.getFormattedMessage())
                        .contains(
                                "category=tls",
                                "javax.net.ssl.SSLHandshakeException",
                                "java.security.cert.CertificateException")
                        .doesNotContain(marker);
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(fences).hasValue(0);
                assertThat(server.requests).hasValue(0);
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void defaultConstructorUsesTheJvmDefaultContext() throws Exception {
        try (TlsFixture server = new TlsFixture(false)) {
            String java =
                    Path.of(System.getProperty("java.home"), "bin", "java").toString();
            Process child = new ProcessBuilder(
                            java,
                            "-cp",
                            System.getProperty("java.class.path"),
                            ExperimentalHttp1TlsTransportTest.DefaultTrustProbe.class.getName(),
                            directory.resolve("fixture.p12").toString(),
                            Integer.toString(server.port()))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
            assertThat(server.requests).hasValue(1);
        }
    }

    public static final class DefaultTrustProbe {
        public static void main(String[] args) throws Exception {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream input = java.nio.file.Files.newInputStream(Path.of(args[0]))) {
                keys.load(input, "fixture-pass".toCharArray());
            }
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(trust);
            SSLContext customDefault = SSLContext.getInstance("TLS");
            customDefault.init(null, managers.getTrustManagers(), null);
            SSLContext.setDefault(customDefault);
            try (var transport = new ExperimentalHttp1SingleAttemptTransport()) {
                var response = transport
                        .send(
                                request(Integer.parseInt(args[1]), "localhost", Duration.ofSeconds(3), 64),
                                () -> {},
                                () -> {})
                        .get(4, TimeUnit.SECONDS);
                if (response.status() != 200) System.exit(2);
            }
        }
    }

    @Test
    void stalledHandshakeHonorsDeadlineWithoutRunningFence() throws Exception {
        try (HandshakeStall server = new HandshakeStall();
                var transport = trustedTransport()) {
            AtomicInteger checks = new AtomicInteger();
            long start = System.nanoTime();
            assertThatThrownBy(() -> transport
                            .send(
                                    request(server.port(), "localhost", Duration.ofMillis(250), 64),
                                    checks::incrementAndGet,
                                    () -> {})
                            .get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(java.net.http.HttpTimeoutException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1500);
            assertThat(checks).hasValue(0);
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void cancellationDuringHandshakeClosesConnectionWithoutRunningFence() throws Exception {
        try (HandshakeStall server = new HandshakeStall();
                var transport = trustedTransport()) {
            AtomicInteger checks = new AtomicInteger();
            var result = transport.send(
                    request(server.port(), "localhost", Duration.ofSeconds(4), 64), checks::incrementAndGet, () -> {});
            assertThat(server.accepted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isTrue();
            assertThat(server.done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(checks).hasValue(0);
        }
    }

    @Test
    void trustedTlsEnforcesResponseSizeLimit() throws Exception {
        try (TlsFixture server = new TlsFixture(false);
                var transport = trustedTransport()) {
            assertThatThrownBy(() -> transport
                            .send(request(server.port(), "localhost", Duration.ofSeconds(3), 1), () -> {}, () -> {})
                            .get(4, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isExactlyInstanceOf(IOException.class)
                    .hasMessage("Experimental response exceeds limit");
            assertThat(server.requests).hasValue(1);
        }
    }

    @Test
    void trustedTlsHonorsDeadlineAfterPartialResponse() throws Exception {
        try (TlsFixture server = new TlsFixture(true);
                var transport = trustedTransport()) {
            assertThatThrownBy(() -> transport
                            .send(request(server.port(), "localhost", Duration.ofMillis(1500), 64), () -> {}, () -> {})
                            .get(4, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(java.net.http.HttpTimeoutException.class);
            assertThat(server.requests).hasValue(1);
            assertThat(server.partialResponseFlushed.getCount())
                    .as("fixture flushed headers and a partial body before the deadline")
                    .isZero();
        }
    }

    @Test
    void concurrentCloseWhileTlsFencesPendingNeverDispatches() throws Exception {
        try (TlsFixture server = new TlsFixture(false);
                var transport = trustedTransport()) {
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            List<ExperimentalCompletionBoundary.Operation<ExperimentalOutboundExchange.Response>> calls =
                    new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) {
                    calls.add(transport.send(
                            request(server.port(), "localhost", Duration.ofSeconds(5), 64),
                            () -> {
                                started.countDown();
                                release.await(3, TimeUnit.SECONDS);
                            },
                            () -> {}));
                }
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                Thread one = Thread.ofPlatform().start(transport::close);
                Thread two = Thread.ofPlatform().start(transport::close);
                one.join(2000);
                two.join(2000);
                release.countDown();
                for (var call : calls) {
                    assertThatThrownBy(() -> call.get(2, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(IOException.class);
                }
                assertThat(server.requests).hasValue(0);
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.admittedCount() != 0 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.admittedCount()).isZero();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void blockingCertificateValidationDoesNotBlockOtherRequestsOrDeadlines() throws Exception {
        CountDownLatch trustStarted = new CountDownLatch(1);
        CountDownLatch releaseTrust = new CountDownLatch(1);
        SSLContext blockingContext = SSLContext.getInstance("TLS");
        blockingContext.init(
                null, new javax.net.ssl.TrustManager[] {new BlockingTrustManager(trustStarted, releaseTrust)}, null);
        try (TlsFixture tls = new TlsFixture(false);
                PlainFixture plain = new PlainFixture();
                var transport = new ExperimentalHttp1SingleAttemptTransport(2, 64, 66, blockingContext)) {
            AtomicInteger checks = new AtomicInteger();
            var stalled = transport.send(
                    request(tls.port(), "localhost", Duration.ofSeconds(2), 64), checks::incrementAndGet, () -> {});
            try {
                assertThat(trustStarted.await(2, TimeUnit.SECONDS)).isTrue();
                var plainRequest = new ExperimentalOutboundExchange.Request(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), plain.port()),
                        "localhost:" + plain.port(),
                        "GET",
                        "/tool",
                        Map.of(),
                        new byte[0],
                        Duration.ofSeconds(1),
                        1024,
                        64);
                assertThat(transport
                                .send(plainRequest, () -> {}, () -> {})
                                .get(2, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                assertThatThrownBy(() -> stalled.get(3, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(java.net.http.HttpTimeoutException.class);
                assertThat(checks).hasValue(0);
                long start = System.nanoTime();
                transport.close();
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                        .isLessThan(1000);
            } finally {
                releaseTrust.countDown();
            }
        }
    }

    @Test
    void saturatedTlsExecutorFailsFastAndCancellingRemovesQueuedTasks() throws Exception {
        CountDownLatch trustStarted = new CountDownLatch(1);
        CountDownLatch releaseTrust = new CountDownLatch(1);
        SSLContext blockingContext = SSLContext.getInstance("TLS");
        blockingContext.init(
                null, new javax.net.ssl.TrustManager[] {new BlockingTrustManager(trustStarted, releaseTrust)}, null);
        try (TlsFixture server = new TlsFixture(false);
                PlainFixture plain = new PlainFixture();
                var transport = new ExperimentalHttp1SingleAttemptTransport(2, 4, 6, blockingContext, 1, 1)) {
            AtomicInteger fences = new AtomicInteger();
            var first = transport.send(
                    request(server.port(), "localhost", Duration.ofSeconds(8), 64), fences::incrementAndGet, () -> {});
            try {
                assertThat(trustStarted.await(3, TimeUnit.SECONDS)).isTrue();
                var queued = transport.send(
                        request(server.port(), "localhost", Duration.ofSeconds(8), 64),
                        fences::incrementAndGet,
                        () -> {});
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (transport.pendingTlsTaskCount() != 1 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.pendingTlsTaskCount()).isEqualTo(1);
                var rejected = transport.send(
                        request(server.port(), "localhost", Duration.ofSeconds(8), 64),
                        fences::incrementAndGet,
                        () -> {});
                assertThatThrownBy(() -> rejected.get(3, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.admittedCount() != 2 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.admittedCount()).isEqualTo(2);
                assertThat(queued.cancel(true)).isTrue();
                until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.pendingTlsTaskCount() != 0 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.pendingTlsTaskCount()).isZero();
                assertThat(first.cancel(true)).isTrue();
                until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (transport.admittedCount() != 0 && System.nanoTime() < until) Thread.sleep(5);
                assertThat(transport.admittedCount()).isZero();
                assertThat(fences).hasValue(0);
                var plainRequest = new ExperimentalOutboundExchange.Request(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), plain.port()),
                        "localhost:" + plain.port(),
                        "GET",
                        "/tool",
                        Map.of(),
                        new byte[0],
                        Duration.ofSeconds(1),
                        1024,
                        64);
                assertThat(transport
                                .send(plainRequest, () -> {}, () -> {})
                                .get(2, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                long start = System.nanoTime();
                transport.close();
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
                        .isLessThan(1000);
            } finally {
                releaseTrust.countDown();
            }
        }
    }

    private static final class BlockingTrustManager extends X509ExtendedTrustManager {
        private final CountDownLatch started;
        private final CountDownLatch release;

        BlockingTrustManager(CountDownLatch started, CountDownLatch release) {
            this.started = started;
            this.release = release;
        }

        private void block() {
            started.countDown();
            boolean done = false;
            while (!done) {
                try {
                    release.await();
                    done = true;
                } catch (InterruptedException ignored) {
                    /* simulate a non-interruptible provider */
                }
            }
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
            trustedManager.checkClientTrusted(chain, auth);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
            block();
            trustedManager.checkServerTrusted(chain, auth);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth, Socket socket)
                throws CertificateException {
            trustedManager.checkClientTrusted(chain, auth, socket);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth, Socket socket)
                throws CertificateException {
            block();
            trustedManager.checkServerTrusted(chain, auth, socket);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String auth, SSLEngine engine)
                throws CertificateException {
            trustedManager.checkClientTrusted(chain, auth, engine);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String auth, SSLEngine engine)
                throws CertificateException {
            block();
            trustedManager.checkServerTrusted(chain, auth, engine);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return trustedManager.getAcceptedIssuers();
        }
    }

    private static final class PlainFixture implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        private final Thread worker;

        PlainFixture() throws IOException {
            worker = Thread.ofPlatform().start(() -> {
                try (Socket socket = server.accept()) {
                    var input = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = input.readLine()) != null && !line.isEmpty()) {}
                    socket.getOutputStream()
                            .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"
                                    .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                } catch (IOException ignored) {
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
    void tlsAuthorityMustBeAHostAndMatchTheValidatedPeerPort() {
        assertThatThrownBy(() -> request(1234, "user@localhost", Duration.ofSeconds(1), 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> request(1234, "localhost/path", Duration.ofSeconds(1), 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExperimentalOutboundExchange.Request(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), 1234),
                        "localhost:1235",
                        "GET",
                        "/",
                        Map.of(),
                        new byte[0],
                        Duration.ofSeconds(1),
                        1024,
                        64,
                        true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ExperimentalHttp1SingleAttemptTransport trustedTransport() {
        return new ExperimentalHttp1SingleAttemptTransport(2, 64, 66, trustedContext);
    }

    private static ExperimentalOutboundExchange.Request request(int port, String host, Duration timeout, int maxBytes) {
        return new ExperimentalOutboundExchange.Request(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port),
                host + ":" + port,
                "GET",
                "/tool",
                Map.of(),
                new byte[0],
                timeout,
                1024,
                maxBytes,
                true);
    }

    private static final class TlsFixture implements AutoCloseable {
        private final SSLServerSocket server;
        private final ExecutorService workers = Executors.newFixedThreadPool(4);
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicReference<String> sni = new AtomicReference<>();
        private final CountDownLatch handshakeSeen = new CountDownLatch(1);
        private final CountDownLatch partialResponseFlushed = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final Thread acceptor;

        TlsFixture(boolean stallBody) throws IOException {
            this(stallBody, InetAddress.getLoopbackAddress(), 0);
        }

        TlsFixture(boolean stallBody, InetAddress bind, long handshakeDelayMillis) throws IOException {
            server = (SSLServerSocket) serverContext.getServerSocketFactory().createServerSocket(0, 16, bind);
            acceptor = Thread.ofPlatform().start(() -> {
                try {
                    while (!server.isClosed()) {
                        SSLSocket socket = (SSLSocket) server.accept();
                        sockets.add(socket);
                        workers.execute(() -> handle(socket, stallBody, handshakeDelayMillis));
                    }
                } catch (IOException ignored) {
                    // Fixture shutdown closes accept.
                }
            });
        }

        private void handle(SSLSocket socket, boolean stallBody, long handshakeDelayMillis) {
            try (socket) {
                socket.setSoTimeout(3000);
                if (handshakeDelayMillis > 0) Thread.sleep(handshakeDelayMillis);
                socket.startHandshake();
                ExtendedSSLSession session = (ExtendedSSLSession) socket.getSession();
                session.getRequestedServerNames().stream()
                        .filter(SNIHostName.class::isInstance)
                        .map(SNIHostName.class::cast)
                        .findFirst()
                        .ifPresent(name -> sni.set(name.getAsciiName()));
                handshakeSeen.countDown();
                var input =
                        new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String line = input.readLine();
                if (line == null) return;
                while ((line = input.readLine()) != null && !line.isEmpty()) {}
                requests.incrementAndGet();
                byte[] body = "{}".getBytes(StandardCharsets.US_ASCII);
                String headers = "HTTP/1.1 200 OK\r\nContent-Length: " + (stallBody ? 10 : body.length) + "\r\n\r\n";
                socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(body);
                socket.getOutputStream().flush();
                if (stallBody) {
                    partialResponseFlushed.countDown();
                    release.await(3, TimeUnit.SECONDS);
                }
            } catch (IOException ignored) {
                // TLS rejection, cancellation and timeout close the fixture socket.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws Exception {
            release.countDown();
            server.close();
            acceptor.join(3000);
            for (Socket socket : sockets) socket.close();
            workers.shutdownNow();
        }
    }

    private static final class HandshakeStall implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        private final CountDownLatch accepted = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);
        private final Thread worker;

        HandshakeStall() throws IOException {
            worker = Thread.ofPlatform().start(() -> {
                try (Socket socket = server.accept()) {
                    accepted.countDown();
                    while (socket.getInputStream().read() != -1) {
                        /* no TLS response */
                    }
                } catch (IOException ignored) {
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
