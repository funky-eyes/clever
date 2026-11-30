package icu.funkye.clever.localcatalog;

import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import org.junit.jupiter.api.Test;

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

class ApacheSingleDispatchTest {

    @Test
    void assembledClientPreservesMixedCaseRepeatedResponseHeaders() throws Exception {
        try (var server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client = new ApacheAsyncHttpTransport(
                        1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false)) {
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
            var response = client.send(request, null, Duration.ofSeconds(3), 128, () -> {}, () -> {});
            assertThat(response.headers().allValues("X-Test")).containsExactly("one", "two");
            listener.join(1000);
        }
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
        try (var client = new ApacheAsyncHttpTransport(
                1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false)) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("request"))
                    .build();
            var checks = new AtomicInteger();
            var response = client.send(
                    request,
                    "request".getBytes(StandardCharsets.UTF_8),
                    Duration.ofSeconds(3),
                    8,
                    () -> {
                        assertThat(Thread.currentThread().isVirtual()).isTrue();
                        checks.incrementAndGet();
                    },
                    () -> {});
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("response");
            assertThat(response.headers().firstValue("content-type")).contains("text/plain");
            assertThat(payload.get()).isEqualTo("request");
            assertThat(checks).hasValue(1);
            assertThat(requests).hasValue(1);
            assertThatThrownBy(() -> client.send(
                            request,
                            "request".getBytes(StandardCharsets.UTF_8),
                            Duration.ofSeconds(3),
                            7,
                            () -> {},
                            () -> {}))
                    .hasMessageContaining("maximum");
            assertThat(requests).hasValue(2);
            assertThatThrownBy(() -> client.send(
                            request,
                            "request".getBytes(StandardCharsets.UTF_8),
                            Duration.ofSeconds(3),
                            8,
                            () -> {
                                throw new IllegalStateException("denied");
                            },
                            () -> {}))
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
                var client = new ApacheAsyncHttpTransport(
                        1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false)) {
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
            assertThatThrownBy(() ->
                            client.send(request, null, Duration.ofSeconds(3), 128, checks::incrementAndGet, () -> {}))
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
        try (var client = new ApacheAsyncHttpTransport(
                1, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false)) {
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                    .GET()
                    .build();
            assertThatThrownBy(() -> client.send(request, null, Duration.ofMillis(200), 128, () -> {}, () -> {}))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void assembledClientUsesForwardProxyWithoutReusingWrongHost() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
                var client = new ApacheAsyncHttpTransport(
                        1,
                        Duration.ofSeconds(2),
                        javax.net.ssl.SSLContext.getDefault(),
                        java.net.ProxySelector.of(new java.net.InetSocketAddress("127.0.0.1", proxy.getLocalPort())),
                        false)) {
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
                                client.send(request, null, Duration.ofSeconds(3), 128, () -> {}, () -> {})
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
            var request = java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://127.0.0.1:" + server.getLocalPort() + "/tool"))
                    .GET()
                    .build();
            try (var client = new ApacheAsyncHttpTransport(
                            2, Duration.ofSeconds(2), javax.net.ssl.SSLContext.getDefault(), null, false);
                    var callers = java.util.concurrent.Executors.newFixedThreadPool(
                            16, Thread.ofVirtual().factory())) {
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<String>>();
                for (int i = 0; i < 500; i++) {
                    tasks.add(callers.submit(() -> new String(
                            client.send(request, null, Duration.ofSeconds(5), 128, () -> {}, () -> {})
                                    .body(),
                            StandardCharsets.UTF_8)));
                }
                for (var task : tasks)
                    assertThat(task.get(15, TimeUnit.SECONDS)).isEqualTo("{}");
            }
            assertThat(requests).hasValue(500);
            server.close();
            acceptor.join(1000);
        }
    }
}
