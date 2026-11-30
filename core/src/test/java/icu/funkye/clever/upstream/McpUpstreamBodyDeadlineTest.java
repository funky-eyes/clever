package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamBodyDeadlineTest {
    @Test
    void fullBodyMustCompleteWithinUpstreamDeadlineAfterHeadersArrive() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            byte[] body = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"resultType\":\"complete\",\"tools\":[]}}"
                    .getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().set("content-type", "application/json");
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
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 64 * 1024, 0, policy);
            McpUpstreamClient client =
                    new McpUpstreamClient(ApacheHttpTestClients.bounded(http), timeout, 64 * 1024, policy, oauth);
            GatewayRecord gateway = new GatewayRecord(
                    "g",
                    "gateway",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    1,
                    0,
                    0,
                    0);
            long started = System.nanoTime();

            assertThatThrownBy(() -> client.invoke(gateway, "tools/list")).isInstanceOf(HttpTimeoutException.class);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMillis).isLessThan(1_000L);
        } finally {
            server.stop(0);
        }
    }
}
