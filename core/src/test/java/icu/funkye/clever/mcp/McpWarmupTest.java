package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcTaskStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.McpUpstreamClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class McpWarmupTest {
    @Test
    void bothHealthCallsWaitForOneLoopbackRunAndOneFailedCallDoesNotStopTheRest() throws Exception {
        int warmupRequests = 8;
        var mockCalls = new AtomicInteger();
        var readyCalls = new AtomicInteger();
        var upstreamEntered = new CountDownLatch(1);
        var releaseUpstream = new CountDownLatch(1);
        var bothHealthCalls = new CountDownLatch(2);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        int port = server.getAddress().getPort();
        var taskStore = new JdbcTaskStore(null, SecretCipher.fromBase64(Optional.empty()));
        var metrics = new PlatformRuntimeMetrics();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
                var normalUpstream = new McpUpstreamClient(CleverConfig.fromSystem());
                var warmup = new McpWarmup(port, false, null, normalUpstream, taskStore, metrics, warmupRequests, 30);
                var driver = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            server.setExecutor(workers);
            server.createContext("/health", exchange -> {
                bothHealthCalls.countDown();
                try {
                    warmup.awaitCompletion();
                    readyCalls.incrementAndGet();
                    respond(exchange, GatewayResponse.text(200, "UP"));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    exchange.close();
                }
            });
            server.createContext("/mcp", exchange -> {
                try {
                    respond(exchange, warmup.handleMcp(request(exchange), ignored -> GatewayResponse.empty(401)));
                } catch (Exception failure) {
                    exchange.close();
                    throw new IOException(failure);
                }
            });
            server.createContext(McpWarmup.UPSTREAM_PATH, exchange -> {
                GatewayResponse response = warmup.mockUpstream(request(exchange));
                if (response.status() != 200) {
                    respond(exchange, response);
                    return;
                }
                if (mockCalls.incrementAndGet() == 1) {
                    upstreamEntered.countDown();
                    try {
                        if (!releaseUpstream.await(4, TimeUnit.SECONDS))
                            throw new IOException("test did not release mock");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                    respond(exchange, GatewayResponse.empty(503));
                    return;
                }
                respond(exchange, response);
            });
            server.start();
            try {
                assertThat(driver.send(
                                        request(port, McpWarmup.UPSTREAM_PATH)
                                                .POST(HttpRequest.BodyPublishers.noBody())
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode())
                        .isEqualTo(404);
                var health = request(port, "/health").GET().build();
                var first = driver.sendAsync(health, HttpResponse.BodyHandlers.ofString());
                var second = driver.sendAsync(health, HttpResponse.BodyHandlers.ofString());
                assertThat(bothHealthCalls.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(upstreamEntered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(first).isNotCompleted();
                assertThat(second).isNotCompleted();
                assertThat(readyCalls).hasValue(0);
                assertThat(driver.send(
                                        request(port, McpWarmup.UPSTREAM_PATH)
                                                .POST(HttpRequest.BodyPublishers.noBody())
                                                .build(),
                                        HttpResponse.BodyHandlers.discarding())
                                .statusCode())
                        .isEqualTo(404);
                releaseUpstream.countDown();
                assertThat(first.get(8, TimeUnit.SECONDS).body()).isEqualTo("UP");
                assertThat(second.get(8, TimeUnit.SECONDS).body()).isEqualTo("UP");
                assertThat(mockCalls).hasValue(warmupRequests);
                assertThat(driver.send(health, HttpResponse.BodyHandlers.ofString())
                                .body())
                        .isEqualTo("UP");
                assertThat(mockCalls).hasValue(warmupRequests);
            } finally {
                releaseUpstream.countDown();
                server.stop(0);
            }
        }
    }

    private static GatewayRequest request(HttpExchange exchange) throws IOException {
        return new GatewayRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getQuery(),
                exchange.getRequestHeaders(),
                exchange.getRequestBody().readAllBytes(),
                exchange.getRemoteAddress());
    }

    private static HttpRequest.Builder request(int port, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
    }

    private static void respond(HttpExchange exchange, GatewayResponse response) throws IOException {
        try (exchange) {
            response.headers().forEach(exchange.getResponseHeaders()::set);
            byte[] body = response.body();
            exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
