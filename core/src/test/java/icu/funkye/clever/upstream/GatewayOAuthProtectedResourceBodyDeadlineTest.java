package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthProtectedResourceBodyDeadlineTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void successfulMetadataBodyCannotOutliveRequestDeadline() throws Exception {
        CountDownLatch headersSent = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://127.0.0.1:" + port;
        String body = metadata(resource, "https://issuer.example");
        server.createContext(
                "/.well-known/oauth-protected-resource",
                exchange -> blockedBody(exchange, 200, body, headersSent, releaseBody));
        server.start();

        Throwable failure = invokeWhileBodyBlocked(
                () -> resolver(Duration.ofMillis(250), 1024 * 1024, 0)
                        .resolveForAuthorization(gateway(resource), oauthConfig()),
                headersSent,
                releaseBody);
        assertThat(failure)
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Protected Resource Metadata");
    }

    @Test
    void retryableResponseBodyIsAlsoBoundByTheFullRequestDeadline() throws Exception {
        CountDownLatch headersSent = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://127.0.0.1:" + port;
        server.createContext("/.well-known/oauth-protected-resource", exchange -> {
            requests.incrementAndGet();
            blockedBody(exchange, 503, "{\"retry\":true}", headersSent, releaseBody);
        });
        server.start();

        Throwable failure = invokeWhileBodyBlocked(
                () -> resolver(Duration.ofMillis(250), 1024 * 1024, 1)
                        .resolveForAuthorization(gateway(resource), oauthConfig()),
                headersSent,
                releaseBody);
        assertThat(failure)
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Protected Resource Metadata");
        assertThat(requests.get()).isEqualTo(1);
    }

    @Test
    void rawMetadataBodyLimitIsEnforcedBeforeJsonParsing() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://127.0.0.1:" + port;
        String oversized = "{\"padding\":\"" + "x".repeat(1024) + "\"}";
        server.createContext("/.well-known/oauth-protected-resource", exchange -> json(exchange, 200, oversized));
        server.start();

        assertThatThrownBy(() -> resolver(Duration.ofSeconds(2), 256, 0)
                        .resolveForAuthorization(gateway(resource), oauthConfig()))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("CLEVER_OAUTH_MAX_RESPONSE_BYTES");
    }

    private static GatewayOAuthProtectedResourceResolver resolver(Duration deadline, int maxBytes, int retries) {
        return new GatewayOAuthProtectedResourceResolver(
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                deadline,
                maxBytes,
                retries,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                true,
                Duration.ofSeconds(60));
    }

    private static GatewayRecord gateway(String resource) {
        return new GatewayRecord(
                "g1",
                "gateway",
                resource,
                "STREAMABLEHTTP",
                "oauth",
                oauthConfig(),
                true,
                Visibility.PRIVATE,
                null,
                "owner",
                Map.of(),
                List.of(),
                1L,
                1L,
                1L,
                0,
                0,
                0);
    }

    private static ObjectNode oauthConfig() {
        ObjectNode config = JSON.createObjectNode();
        config.put("grant_type", "authorization_code");
        config.put("client_id", "client");
        return config;
    }

    private static String metadata(String resource, String issuer) {
        return "{\"resource\":\"" + resource + "\",\"authorization_servers\":[\"" + issuer + "\"]}";
    }

    private static void blockedBody(
            HttpExchange exchange, int status, String body, CountDownLatch headersSent, CountDownLatch releaseBody)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().flush();
        headersSent.countDown();
        try {
            releaseBody.await(5, TimeUnit.SECONDS);
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static Throwable invokeWhileBodyBlocked(
            CheckedCall call, CountDownLatch headersSent, CountDownLatch releaseBody) throws Exception {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Throwable> result = executor.submit(() -> {
                try {
                    call.run();
                    return null;
                } catch (Throwable failure) {
                    return failure;
                }
            });
            assertThat(headersSent.await(2, TimeUnit.SECONDS)).isTrue();
            try {
                return result.get(1200, TimeUnit.MILLISECONDS);
            } finally {
                releaseBody.countDown();
            }
        }
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @FunctionalInterface
    private interface CheckedCall {
        void run() throws Exception;
    }
}
