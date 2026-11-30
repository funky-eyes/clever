package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuthTokenEndpointClientBodyDeadlineTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void fullBodyMustCompleteWithinRequestDeadlineAfterHeadersArrive() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            byte[] body =
                    "{\"access_token\":\"late-token\",\"token_type\":\"Bearer\"}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // Expected when the client cancels the exchange at the configured deadline.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            Duration timeout = Duration.ofMillis(250);
            OAuthTokenEndpointClient client = client(timeout, 1024 * 1024, 0);
            long started = System.nanoTime();

            assertThatThrownBy(() -> client.request(
                            config(server),
                            List.of(new OAuthTokenEndpointClient.FormField("grant_type", "authorization_code"))))
                    .isInstanceOf(HttpTimeoutException.class);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMillis).isLessThan(1_000L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rawResponseLimitFailureIsNotRetriedForReplaySafeGrant() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            byte[] body = ("{\"access_token\":\"" + "x".repeat(8_192) + "\"}").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // The bounded subscriber may cancel before the server finishes writing.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            OAuthTokenEndpointClient client = client(Duration.ofSeconds(2), 1024, 3);

            assertThatThrownBy(() -> client.request(
                            config(server),
                            List.of(new OAuthTokenEndpointClient.FormField("grant_type", "client_credentials"))))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("CLEVER_OAUTH_MAX_RESPONSE_BYTES");
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    private static tools.jackson.databind.node.ObjectNode config(HttpServer server) {
        return JSON.createObjectNode()
                .put("token_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/token")
                .put("client_id", "client")
                .put("client_secret", "secret");
    }

    private static OAuthTokenEndpointClient client(Duration timeout, int maxBytes, int retries) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new OAuthTokenEndpointClient(
                ApacheHttpTestClients.bounded(http),
                timeout,
                maxBytes,
                retries,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
    }
}
