package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GatewayOAuthProtectedResourceBodyDeadlineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void successfulMetadataBodyCannotOutliveRequestDeadline() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://127.0.0.1:" + port;
        String body = metadata(resource, "https://issuer.example");
        server.createContext("/.well-known/oauth-protected-resource", exchange -> slowBody(exchange, 200, body, 1500));
        server.start();

        long started = System.nanoTime();
        assertThatThrownBy(() -> resolver(Duration.ofMillis(250), 1024 * 1024, 0)
                .resolveForAuthorization(gateway(resource), oauthConfig()))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Protected Resource Metadata");
        assertThat(elapsedMillis(started)).isLessThan(1200);
    }

    @Test
    void retryableResponseBodyIsAlsoBoundByTheFullRequestDeadline() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String resource = "http://127.0.0.1:" + port;
        server.createContext("/.well-known/oauth-protected-resource", exchange -> {
            requests.incrementAndGet();
            slowBody(exchange, 503, "{\"retry\":true}", 1500);
        });
        server.start();

        long started = System.nanoTime();
        assertThatThrownBy(() -> resolver(Duration.ofMillis(250), 1024 * 1024, 1)
                .resolveForAuthorization(gateway(resource), oauthConfig()))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unable to discover OAuth Protected Resource Metadata");
        assertThat(elapsedMillis(started)).isLessThan(1200);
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
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                deadline, maxBytes, retries,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false), true, Duration.ofSeconds(60));
    }

    private static GatewayRecord gateway(String resource) {
        return new GatewayRecord("g1", "gateway", resource, "STREAMABLEHTTP", "oauth", oauthConfig(), true,
                Visibility.PRIVATE, null, "owner", Map.of(), List.of(), 1L, 1L, 1L, 0, 0, 0);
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

    private static void slowBody(HttpExchange exchange, int status, String body, long delayMillis) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().flush();
        try {
            Thread.sleep(delayMillis);
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }
}
