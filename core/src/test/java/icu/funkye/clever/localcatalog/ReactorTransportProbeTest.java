package icu.funkye.clever.localcatalog;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReactorTransportProbeTest {
    private static final reactor.core.scheduler.Scheduler VIRTUAL_FENCE =
            Schedulers.fromExecutor(task -> Thread.ofVirtual().start(task));

    @Test
    void assembledClientPreservesMixedCaseRepeatedResponseHeaders() throws Exception {
        try (var server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client = new SingleAttemptHttpClient(
                        1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null)) {
            var listener = Thread.ofVirtual().start(() -> {
                try (var socket = server.accept()) {
                    var input = new java.io.BufferedReader(
                            new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = input.readLine()) != null && !line.isEmpty()) {}
                    socket.getOutputStream()
                            .write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                                            + "X-Test: one\r\nx-test: two\r\nConnection: close\r\n\r\nok")
                                    .getBytes(StandardCharsets.US_ASCII));
                } catch (IOException failure) {
                    throw new RuntimeException(failure);
                }
            });
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"))
                    .GET()
                    .build();
            var response = client.send(request, Duration.ofSeconds(3), 128, null);
            assertThat(response.headers().allValues("X-Test")).containsExactly("one", "two");
            listener.join(1000);
        }
    }

    @Test
    void assembledClientDoesNotReplayRefusedHttp2Stream() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.HTTP11, HttpProtocol.H2C)
                .handle((request, response) -> {
                    requests.incrementAndGet();
                    response.withConnection(connection -> connection
                            .channel()
                            .writeAndFlush(new io.netty.handler.codec.http2.DefaultHttp2ResetFrame(
                                    io.netty.handler.codec.http2.Http2Error.REFUSED_STREAM)));
                    return Mono.never();
                })
                .bindNow(Duration.ofSeconds(3));
        try (var client =
                new SingleAttemptHttpClient(1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null)) {
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.port() + "/tool"))
                    .GET()
                    .build();
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> client.send(request, Duration.ofSeconds(3), 128, checks::incrementAndGet))
                    .isInstanceOf(Exception.class);
            assertThat(requests).hasValue(1);
            assertThat(checks).hasValue(1);
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void blockingDnsDoesNotOccupyEventLoopOrBlockOtherLookups() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var allVirtual = new java.util.concurrent.atomic.AtomicBoolean(true);
        var eventLoop = new io.netty.util.concurrent.DefaultEventExecutor();
        try (var group = new AsyncJdkAddressResolverGroup(host -> {
            allVirtual.compareAndSet(true, Thread.currentThread().isVirtual());
            if (host.equals("slow.invalid")) {
                entered.countDown();
                release.await();
            }
            return new InetAddress[] {InetAddress.getByAddress(new byte[] {127, 0, 0, 1})};
        })) {
            var resolver = group.getResolver(eventLoop);
            var slow = resolver.resolve(java.net.InetSocketAddress.createUnresolved("slow.invalid", 80));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var fast = resolver.resolve(java.net.InetSocketAddress.createUnresolved("fast.invalid", 80));
            assertThat(fast.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(fast.isSuccess()).isTrue();
            assertThat(slow.isDone()).isFalse();
            assertThat(allVirtual).isTrue();
        } finally {
            release.countDown();
            eventLoop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static java.io.File tlsFixture(String name) throws Exception {
        return new java.io.File(ReactorTransportProbeTest.class
                .getResource("/icu/funkye/clever/localcatalog/tls/" + name)
                .toURI());
    }

    @Test
    void assembledDirectClientUsesOneFenceAndBoundsResponses() throws Exception {
        var requests = new AtomicInteger();
        var payload = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "response".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try (var client =
                new SingleAttemptHttpClient(1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault())) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("request"))
                    .build();
            var checks = new AtomicInteger();
            var response = client.send(request, Duration.ofSeconds(3), 8, () -> {
                assertThat(Thread.currentThread().isVirtual()).isTrue();
                checks.incrementAndGet();
            });
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("response");
            assertThat(response.headers().firstValue("content-type")).contains("text/plain");
            assertThat(payload.get()).isEqualTo("request");
            assertThat(checks).hasValue(1);
            assertThat(requests).hasValue(1);
            assertThatThrownBy(() -> client.send(request, Duration.ofSeconds(3), 7, null))
                    .hasMessageContaining("maximum");
            assertThat(requests).hasValue(2);
            assertThatThrownBy(() -> client.send(request, Duration.ofSeconds(3), 8, () -> {
                        throw new IllegalStateException("denied");
                    }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("denied");
            assertThat(requests).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void assembledClientNeverReplaysAfterAmbiguousClose() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client =
                        new SingleAttemptHttpClient(1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault())) {
            server.setSoTimeout(1500);
            AtomicInteger requests = new AtomicInteger();
            var finished = new CountDownLatch(1);
            Thread listener = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        try (Socket socket = server.accept()) {
                            socket.setSoTimeout(1000);
                            byte[] data = new byte[1024];
                            if (socket.getInputStream().read(data) > 0) requests.incrementAndGet();
                        }
                    }
                } catch (IOException finishedListening) {
                    finished.countDown();
                }
            });
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.getLocalPort() + "/tool"))
                    .GET()
                    .build();
            AtomicInteger checks = new AtomicInteger();
            assertThatThrownBy(() -> client.send(request, Duration.ofSeconds(3), 128, checks::incrementAndGet))
                    .isInstanceOf(Exception.class);
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(requests).hasValue(1);
            assertThat(checks).hasValue(1);
            listener.join(1000);
        }
    }

    @Test
    void assembledClientEnforcesFullBodyDeadline() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 20);
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (var client =
                new SingleAttemptHttpClient(1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault())) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                    .GET()
                    .build();
            assertThatThrownBy(() -> client.send(request, Duration.ofMillis(200), 128, null))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void blockedTlsTrustCheckMustNotBlockUnrelatedIo() throws Exception {
        var certificate = tlsFixture("dns-cert.pem");
        var key = tlsFixture("dns-key.pem");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        javax.net.ssl.X509TrustManager slowTrust = new javax.net.ssl.X509TrustManager() {
            @Override
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType)
                    throws java.security.cert.CertificateException {
                entered.countDown();
                while (release.getCount() != 0) {
                    try {
                        release.await();
                    } catch (InterruptedException ignored) {
                        /* Simulate a provider that ignores cancellation. */
                    }
                }
            }

            @Override
            public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                return new java.security.cert.X509Certificate[0];
            }
        };
        var jdkContext = javax.net.ssl.SSLContext.getInstance("TLS");
        jdkContext.init(null, new javax.net.ssl.TrustManager[] {slowTrust}, null);
        var tlsServer = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2)
                .secure(spec -> spec.sslContext(reactor.netty.http.Http2SslContextSpec.forServer(certificate, key)))
                .handle((request, response) -> response.sendString(Mono.just("tls")))
                .bindNow(Duration.ofSeconds(3));
        var plainServer = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        plainServer.createContext("/", exchange -> {
            byte[] bytes = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        plainServer.start();
        try (var client = new SingleAttemptHttpClient(1, Duration.ofSeconds(3), jdkContext, null)) {
            var secureRequest = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("https://localhost:" + tlsServer.port() + "/"))
                    .GET()
                    .build();
            var blocked = java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    client.send(secureRequest, Duration.ofMillis(400), 1024, null);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                blocked.handle((result, failure) -> null).get(2, TimeUnit.SECONDS);
                var plainRequest = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                                "http://127.0.0.1:" + plainServer.getAddress().getPort() + "/"))
                        .GET()
                        .build();
                assertThat(new String(
                                client.send(plainRequest, Duration.ofSeconds(1), 1024, null)
                                        .body(),
                                StandardCharsets.UTF_8))
                        .isEqualTo("ok");
                java.util.concurrent.CompletableFuture.runAsync(client::close).get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                blocked.handle((result, failure) -> null).get(5, TimeUnit.SECONDS);
            }
        } finally {
            release.countDown();
            plainServer.stop(0);
            tlsServer.disposeNow();
        }
    }

    @Test
    void jdkSslContextRetainsCertificateAndHostnameChecksWithH2() throws Exception {
        var certificate = tlsFixture("dns-cert.pem");
        var key = tlsFixture("dns-key.pem");
        var trustStore = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        trustStore.load(null);
        try (var input = new java.io.FileInputStream(certificate)) {
            var cert =
                    java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(input);
            trustStore.setCertificateEntry("local-test", cert);
        }
        var trust =
                javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trustStore);
        var jdkContext = javax.net.ssl.SSLContext.getInstance("TLS");
        jdkContext.init(null, trust.getTrustManagers(), null);
        var alpn = new io.netty.handler.ssl.ApplicationProtocolConfig(
                io.netty.handler.ssl.ApplicationProtocolConfig.Protocol.ALPN,
                io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                "h2",
                "http/1.1");
        var nettyContext = new io.netty.handler.ssl.JdkSslContext(
                jdkContext,
                true,
                null,
                io.netty.handler.ssl.IdentityCipherSuiteFilter.INSTANCE,
                alpn,
                io.netty.handler.ssl.ClientAuth.NONE);
        AtomicInteger requests = new AtomicInteger();
        var protocol = new java.util.concurrent.atomic.AtomicReference<String>();
        var serverSsl = reactor.netty.http.Http2SslContextSpec.forServer(certificate, key);
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2)
                .secure(spec -> spec.sslContext(serverSsl))
                .handle((request, response) -> {
                    requests.incrementAndGet();
                    protocol.set(request.protocol());
                    return response.sendString(Mono.just("ok"));
                })
                .bindNow(Duration.ofSeconds(3));
        try {
            var client = HttpClient.create()
                    .disableRetry(true)
                    .protocol(HttpProtocol.H2)
                    .secure(spec -> spec.sslContext(nettyContext));
            assertThat(client.get()
                            .uri("https://localhost:" + server.port() + "/")
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isEqualTo("ok");
            assertThat(protocol.get()).isEqualTo("HTTP/2.0");
            assertThatThrownBy(() -> client.get()
                            .uri("https://127.0.0.1:" + server.port() + "/")
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(requests).hasValue(1);
            try (var assembled = new SingleAttemptHttpClient(1, Duration.ofSeconds(3), jdkContext, null)) {
                var valid = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("https://localhost:" + server.port() + "/"))
                        .GET()
                        .build();
                assertThat(new String(
                                assembled
                                        .send(valid, Duration.ofSeconds(3), 128, null)
                                        .body(),
                                StandardCharsets.UTF_8))
                        .isEqualTo("ok");
                var invalid = java.net.http.HttpRequest.newBuilder(
                                java.net.URI.create("https://127.0.0.1:" + server.port() + "/"))
                        .GET()
                        .build();
                assertThatThrownBy(() -> assembled.send(invalid, Duration.ofSeconds(3), 128, null))
                        .isInstanceOf(Exception.class);
                assertThat(requests).hasValue(2);
            }
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void canSendAbsoluteFormThroughAForwardOnlyProxy() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(3000);
            var received = new java.util.concurrent.CompletableFuture<String>();
            Thread listener = Thread.ofVirtual().start(() -> {
                try (Socket socket = proxy.accept()) {
                    socket.setSoTimeout(3000);
                    var reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String first = reader.readLine();
                    String line;
                    String host = "";
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase().startsWith("host:")) host = line;
                    }
                    received.complete(first + "\n" + host);
                    socket.getOutputStream()
                            .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                                    .getBytes(StandardCharsets.US_ASCII));
                } catch (IOException failure) {
                    received.completeExceptionally(failure);
                }
            });
            var client = HttpClient.create()
                    .disableRetry(true)
                    .protocol(HttpProtocol.HTTP11)
                    .headers(headers -> headers.set("Host", "example.invalid"))
                    .doOnConnected(connection -> connection.addHandlerLast(
                            "proxy-absolute-form", new io.netty.channel.ChannelOutboundHandlerAdapter() {
                                @Override
                                public void write(
                                        io.netty.channel.ChannelHandlerContext context,
                                        Object message,
                                        io.netty.channel.ChannelPromise promise) {
                                    if (message instanceof io.netty.handler.codec.http.HttpRequest request) {
                                        request.setUri("http://example.invalid/tool");
                                    }
                                    context.write(message, promise);
                                }
                            }));
            assertThat(client.get()
                            .uri("http://127.0.0.1:" + proxy.getLocalPort() + "/tool")
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isEqualTo("ok");
            assertThat(received.get(3, TimeUnit.SECONDS))
                    .isEqualTo("GET http://example.invalid/tool HTTP/1.1\nHost: example.invalid");
            listener.join(1000);
        }
    }

    @Test
    void forwardProxyReusedConnectionKeepsDifferentTargetsSeparate() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(3000);
            var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var closed = new java.util.concurrent.CompletableFuture<Void>();
            Thread listener = Thread.ofVirtual().start(() -> {
                try (Socket socket = proxy.accept()) {
                    socket.setSoTimeout(3000);
                    var reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    for (int i = 0; i < 2; i++) {
                        String first = reader.readLine();
                        String line;
                        String host = "";
                        while ((line = reader.readLine()) != null && !line.isEmpty()) {
                            if (line.toLowerCase().startsWith("host:")) host = line;
                        }
                        received.add(first + "\n" + host);
                        socket.getOutputStream()
                                .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                                        .getBytes(StandardCharsets.US_ASCII));
                    }
                    closed.complete(null);
                } catch (IOException failure) {
                    closed.completeExceptionally(failure);
                }
            });
            var handler = new ForwardProxyRequestHandler();
            var client = HttpClient.create()
                    .disableRetry(true)
                    .protocol(HttpProtocol.HTTP11)
                    .doOnConnected(connection -> connection.addHandlerLast("proxy-absolute-form", handler));
            String proxyUrl = "http://127.0.0.1:" + proxy.getLocalPort() + "/tool";
            for (String host : java.util.List.of("one.invalid", "two.invalid")) {
                String target = "http://" + host + "/tool";
                assertThat(client.headers(headers -> headers.set("Host", host))
                                .request(io.netty.handler.codec.http.HttpMethod.GET)
                                .uri(proxyUrl)
                                .send((request, out) -> {
                                    out.withConnection(connection ->
                                            ForwardProxyRequestHandler.setTarget(connection.channel(), target));
                                    return out.send(Mono.just(Unpooled.EMPTY_BUFFER))
                                            .then();
                                })
                                .responseContent()
                                .aggregate()
                                .asString()
                                .block(Duration.ofSeconds(3)))
                        .isEqualTo("ok");
            }
            closed.get(3, TimeUnit.SECONDS);
            assertThat(received)
                    .containsExactly(
                            "GET http://one.invalid/tool HTTP/1.1\nHost: one.invalid",
                            "GET http://two.invalid/tool HTTP/1.1\nHost: two.invalid");
            listener.join(1000);
        }
    }

    @Test
    void assembledClientUsesForwardProxyWithoutReusingWrongHost() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client = new SingleAttemptHttpClient(
                        1,
                        Duration.ofSeconds(2),
                        javax.net.ssl.SSLContext.getDefault(),
                        java.net.ProxySelector.of(new java.net.InetSocketAddress("127.0.0.1", proxy.getLocalPort())))) {
            proxy.setSoTimeout(200);
            var received = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var sockets = new java.util.concurrent.CopyOnWriteArrayList<Socket>();
            var finished = new java.util.concurrent.CompletableFuture<Void>();
            Thread listener = Thread.ofVirtual().start(() -> {
                while (!finished.isDone()) {
                    try {
                        Socket socket = proxy.accept();
                        sockets.add(socket);
                        Thread.ofVirtual().start(() -> {
                            try (socket) {
                                socket.setSoTimeout(5000);
                                var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.US_ASCII));
                                String first;
                                while (!finished.isDone() && (first = reader.readLine()) != null) {
                                    String line;
                                    String host = "";
                                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                                        if (line.toLowerCase().startsWith("host:")) host = line;
                                    }
                                    received.add(first + "\n" + host);
                                    socket.getOutputStream()
                                            .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
                                                    .getBytes(StandardCharsets.US_ASCII));
                                    if (received.size() == 2) finished.complete(null);
                                }
                            } catch (IOException failure) {
                                if (!finished.isDone()) finished.completeExceptionally(failure);
                            }
                        });
                    } catch (java.net.SocketTimeoutException ignored) {
                        // A returned connection can be reused without another accept.
                    } catch (IOException failure) {
                        if (!finished.isDone()) finished.completeExceptionally(failure);
                    }
                }
            });
            for (String host : java.util.List.of("one.invalid", "two.invalid")) {
                var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://" + host + "/tool"))
                        .GET()
                        .build();
                assertThat(new String(
                                client.send(request, Duration.ofSeconds(3), 128, null)
                                        .body(),
                                StandardCharsets.UTF_8))
                        .isEqualTo("ok");
            }
            finished.get(3, TimeUnit.SECONDS);
            assertThat(received)
                    .containsExactly(
                            "GET http://one.invalid/tool HTTP/1.1\nHost: one.invalid",
                            "GET http://two.invalid/tool HTTP/1.1\nHost: two.invalid");
            for (Socket socket : sockets) socket.close();
            listener.join(1000);
        }
    }

    @Test
    void jdkForwardProxyAndReactorTunnelHaveDifferentWireSemantics() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(4000);
            var lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
            Thread listener = Thread.ofVirtual().start(() -> {
                try {
                    for (int i = 0; i < 2; i++) {
                        try (Socket socket = proxy.accept()) {
                            socket.setSoTimeout(2000);
                            var reader = new java.io.BufferedReader(
                                    new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                            String first = reader.readLine();
                            lines.add(first);
                            String line;
                            while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                            String status = first.startsWith("CONNECT ") ? "405 Method Not Allowed" : "200 OK";
                            socket.getOutputStream()
                                    .write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                            .getBytes(StandardCharsets.US_ASCII));
                        }
                    }
                } catch (IOException failure) {
                    throw new RuntimeException(failure);
                }
            });
            var address = new java.net.InetSocketAddress("127.0.0.1", proxy.getLocalPort());
            try (var jdk = java.net.http.HttpClient.newBuilder()
                    .proxy(java.net.ProxySelector.of(address))
                    .version(java.net.http.HttpClient.Version.HTTP_1_1)
                    .build()) {
                var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://example.invalid/tool"))
                        .timeout(Duration.ofSeconds(3))
                        .GET()
                        .build();
                assertThat(jdk.send(request, java.net.http.HttpResponse.BodyHandlers.discarding())
                                .statusCode())
                        .isEqualTo(200);
            }
            var client = HttpClient.create().disableRetry(true).proxy(spec -> spec.type(
                            reactor.netty.transport.ProxyProvider.Proxy.HTTP)
                    .host("127.0.0.1")
                    .port(proxy.getLocalPort()));
            assertThatThrownBy(() -> client.get()
                            .uri("http://example.invalid/tool")
                            .response()
                            .block(Duration.ofSeconds(3)))
                    .isInstanceOf(RuntimeException.class);
            listener.join(3000);
            assertThat(lines).hasSize(2);
            assertThat(lines.get(0)).isEqualTo("GET http://example.invalid/tool HTTP/1.1");
            assertThat(lines.get(1)).startsWith("CONNECT example.invalid:80 HTTP/1.1");
        }
    }

    @Test
    void selectedNettyLoopsAndChannelsCanCompleteARequest() throws Exception {
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle((request, response) -> response.sendString(Mono.just("ok")))
                .bindNow(Duration.ofSeconds(3));
        try (var loops = new SelectedClientLoops(1)) {
            var channelType = new java.util.concurrent.atomic.AtomicReference<String>();
            var client = HttpClient.create()
                    .disableRetry(true)
                    .runOn(loops, true)
                    .doOnConnected(connection ->
                            channelType.set(connection.channel().getClass().getSimpleName()));
            assertThat(client.get()
                            .uri("http://127.0.0.1:" + server.port() + "/")
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isEqualTo("ok");
            assertThat(channelType.get()).isNotBlank();
            if (!System.getProperty("os.name").toLowerCase().contains("linux")) {
                assertThat(channelType.get()).isEqualTo("NioSocketChannel");
            }
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void tlsH2NegotiatesAndDoesNotReplayOnStreamFailure() throws Exception {
        var certificate = tlsFixture("loopback-cert.pem");
        var key = tlsFixture("loopback-key.pem");
        var serverSsl = reactor.netty.http.Http2SslContextSpec.forServer(certificate, key);
        var clientSsl = reactor.netty.http.Http2SslContextSpec.forClient()
                .configure(builder -> builder.trustManager(certificate));
        AtomicInteger requests = new AtomicInteger();
        var protocol = new java.util.concurrent.atomic.AtomicReference<String>();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2)
                .secure(spec -> spec.sslContext(serverSsl))
                .handle((request, response) -> {
                    protocol.set(request.protocol());
                    requests.incrementAndGet();
                    return request.receive().then(Mono.defer(() -> {
                        response.withConnection(
                                connection -> connection.channel().close());
                        return Mono.empty();
                    }));
                })
                .bindNow(Duration.ofSeconds(3));
        try {
            var client = HttpClient.create()
                    .disableRetry(true)
                    .protocol(HttpProtocol.H2)
                    .secure(spec -> spec.sslContext(clientSsl));
            String url = "https://localhost:" + server.port() + "/tool";
            assertThatThrownBy(() -> client.post()
                            .uri(url)
                            .send(Mono.just(Unpooled.copiedBuffer("{}", StandardCharsets.UTF_8)))
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(requests).hasValue(1);
            assertThat(protocol.get()).isEqualTo("HTTP/2.0");
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void h2cStreamFailureDoesNotReplayRequest() {
        AtomicInteger requests = new AtomicInteger();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2C)
                .handle((request, response) -> {
                    requests.incrementAndGet();
                    return request.receive().then(Mono.defer(() -> {
                        response.withConnection(
                                connection -> connection.channel().close());
                        return Mono.empty();
                    }));
                })
                .bindNow(Duration.ofSeconds(3));
        try {
            String url = "http://127.0.0.1:" + server.port() + "/tool";
            HttpClient client = HttpClient.create().disableRetry(true).protocol(HttpProtocol.H2C);
            assertThatThrownBy(() -> client.post()
                            .uri(url)
                            .send(Mono.just(Unpooled.copiedBuffer("{}", StandardCharsets.UTF_8)))
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(requests).hasValue(1);
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void h2cDeniedFenceSendsNoStreamAndOtherCallsSucceed() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        var server = reactor.netty.http.server.HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .protocol(HttpProtocol.H2C)
                .handle((request, response) -> {
                    requests.incrementAndGet();
                    return response.sendString(Mono.just("{}"));
                })
                .bindNow(Duration.ofSeconds(3));
        try {
            String url = "http://127.0.0.1:" + server.port() + "/tool";
            HttpClient client = HttpClient.create().disableRetry(true).protocol(HttpProtocol.H2C);
            assertThatThrownBy(() -> client.request(io.netty.handler.codec.http.HttpMethod.POST)
                            .uri(url)
                            .send((request, out) -> {
                                var channel =
                                        new java.util.concurrent.atomic.AtomicReference<io.netty.channel.Channel>();
                                out.withConnection(connection -> channel.set(connection.channel()));
                                return Mono.fromRunnable(() -> {
                                            assertThat(Thread.currentThread().isVirtual())
                                                    .isTrue();
                                            throw new IllegalStateException("denied");
                                        })
                                        .subscribeOn(VIRTUAL_FENCE)
                                        .publishOn(Schedulers.fromExecutor(
                                                channel.get().eventLoop()))
                                        .doFinally(signal -> {
                                            if (signal == reactor.core.publisher.SignalType.ON_ERROR)
                                                channel.get().close();
                                        })
                                        .then(Mono.defer(() -> out.send(Mono.just(Unpooled.EMPTY_BUFFER))
                                                .then()));
                            })
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .hasMessageContaining("denied");
            assertThat(requests).hasValue(0);
            assertThat(client.get()
                            .uri(url)
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isEqualTo("{}");
            assertThat(requests).hasValue(1);
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void http10ImplicitCloseCompletesUnderConcurrency() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))) {
            AtomicInteger requests = new AtomicInteger();
            Thread acceptor = Thread.ofVirtual().start(() -> {
                try {
                    while (!server.isClosed()) {
                        Socket socket = server.accept();
                        Thread.ofVirtual().start(() -> {
                            try (socket) {
                                socket.setSoTimeout(3000);
                                var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.US_ASCII));
                                String line;
                                while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                                requests.incrementAndGet();
                                socket.getOutputStream()
                                        .write("HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n{}"
                                                .getBytes(StandardCharsets.US_ASCII));
                            } catch (IOException ignored) {
                            }
                        });
                    }
                } catch (IOException ignored) {
                }
            });
            HttpClient client = HttpClient.create().disableRetry(true).protocol(HttpProtocol.HTTP11, HttpProtocol.H2C);
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/tool";
            var outputs = reactor.core.publisher.Flux.range(0, 500)
                    .flatMap(
                            index -> client.get()
                                    .uri(url)
                                    .responseContent()
                                    .aggregate()
                                    .asString(),
                            16)
                    .collectList()
                    .block(Duration.ofSeconds(15));
            assertThat(outputs).hasSize(500).allMatch("{}"::equals);
            assertThat(requests).hasValue(500);
            server.close();
            acceptor.join(1000);
        }
    }

    @Test
    void noHiddenReplayAndFenceDenialSendsNothing() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(1500);
            AtomicInteger requests = new AtomicInteger();
            AtomicInteger checks = new AtomicInteger();
            CountDownLatch finished = new CountDownLatch(1);
            Thread upstream = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        try (Socket socket = server.accept()) {
                            socket.setSoTimeout(1000);
                            byte[] bytes = new byte[4096];
                            if (socket.getInputStream().read(bytes) > 0) {
                                if (requests.incrementAndGet() > 1) {
                                    socket.getOutputStream()
                                            .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"
                                                    .getBytes(StandardCharsets.US_ASCII));
                                }
                            }
                        }
                    }
                } catch (IOException done) {
                    finished.countDown();
                }
            });
            HttpClient client = HttpClient.create().disableRetry(true).protocol(HttpProtocol.HTTP11, HttpProtocol.H2C);
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/tool";
            assertThatThrownBy(() -> client.request(io.netty.handler.codec.http.HttpMethod.GET)
                            .uri(url)
                            .send((request, out) -> Mono.fromRunnable(checks::incrementAndGet)
                                    .subscribeOn(VIRTUAL_FENCE)
                                    .then(out.send(Mono.just(Unpooled.EMPTY_BUFFER))
                                            .then()))
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(requests).hasValue(1);
            assertThat(checks).hasValue(1);
            upstream.join(1000);
        }
    }

    @Test
    void failedFenceAfterConnectWritesNoRequest() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(2000);
            var accepted = new java.util.concurrent.CompletableFuture<Integer>();
            Thread upstream = Thread.ofVirtual().start(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(1000);
                    try {
                        accepted.complete(socket.getInputStream().read());
                    } catch (java.net.SocketTimeoutException noBytes) {
                        accepted.complete(-2);
                    }
                } catch (IOException failure) {
                    accepted.completeExceptionally(failure);
                }
            });
            AtomicInteger checks = new AtomicInteger();
            HttpClient client = HttpClient.create().disableRetry(true).protocol(HttpProtocol.HTTP11, HttpProtocol.H2C);
            assertThatThrownBy(() -> client.request(io.netty.handler.codec.http.HttpMethod.GET)
                            .uri("http://127.0.0.1:" + server.getLocalPort() + "/tool")
                            .send((request, out) -> {
                                var channel =
                                        new java.util.concurrent.atomic.AtomicReference<io.netty.channel.Channel>();
                                out.withConnection(connection -> channel.set(connection.channel()));
                                return Mono.fromRunnable(() -> {
                                            checks.incrementAndGet();
                                            assertThat(Thread.currentThread().isVirtual())
                                                    .isTrue();
                                            throw new IllegalStateException("denied");
                                        })
                                        .subscribeOn(VIRTUAL_FENCE)
                                        .publishOn(Schedulers.fromExecutor(
                                                channel.get().eventLoop()))
                                        .doFinally(signal -> {
                                            if (signal == reactor.core.publisher.SignalType.ON_ERROR) {
                                                channel.get().close();
                                            }
                                        })
                                        .then(Mono.defer(() -> out.send(Mono.just(Unpooled.EMPTY_BUFFER))
                                                .then()));
                            })
                            .responseContent()
                            .aggregate()
                            .asString()
                            .block(Duration.ofSeconds(3)))
                    .hasMessageContaining("denied");
            assertThat(accepted.get(2, TimeUnit.SECONDS)).isEqualTo(-1);
            assertThat(checks).hasValue(1);
            upstream.join(1000);
        }
    }
}
