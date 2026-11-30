package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuthTokenEndpointClientTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void checksFenceBeforeEveryTokenRetryWithoutRetryingFenceFailures() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            var rejection = new java.io.IOException("fence denied");
            assertThatThrownBy(() -> client(2)
                            .request(
                                    config,
                                    List.of(new OAuthTokenEndpointClient.FormField("grant_type", "client_credentials")),
                                    () -> {
                                        if (checks.incrementAndGet() == 2) throw rejection;
                                    }))
                    .isSameAs(rejection);
            assertThat(requests).hasValue(1);
            assertThat(checks).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesMalformed503BeforeStrictTokenParsing() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            int request = requests.incrementAndGet();
            byte[] body;
            if (request == 1) {
                body = "<html>temporarily unavailable</html>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html");
                exchange.sendResponseHeaders(503, body.length);
            } else {
                body = "{\"access_token\":\"retried-token\",\"token_type\":\"Bearer\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
            }
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OAuthTokenEndpointClient client = client(1);
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");

            var response = client.request(
                    config, List.of(new OAuthTokenEndpointClient.FormField("grant_type", "client_credentials")));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body().path("access_token").asText()).isEqualTo("retried-token");
            assertThat(requests.get()).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void neverReplaysAuthorizationCodeOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("authorization_code");
    }

    @Test
    void neverReplaysRefreshTokenOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("refresh_token");
    }

    @Test
    void conservativelyNeverReplaysTokenExchangeOnRetryableServerFailure() throws Exception {
        assertGrantIsSingleAttempt("urn:ietf:params:oauth:grant-type:token-exchange");
    }

    @Test
    void malformedNonSuccessBodyPreservesHttpStatus() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            byte[] body = "not-json".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");

            var response = client(2)
                    .request(
                            config,
                            List.of(new OAuthTokenEndpointClient.FormField("grant_type", "client_credentials")));

            assertThat(response.status()).isEqualTo(400);
            assertThat(response.body().isObject()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    private static void assertGrantIsSingleAttempt(String grantType) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":\"temporarily_unavailable\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            var response =
                    client(3).request(config, List.of(new OAuthTokenEndpointClient.FormField("grant_type", grantType)));
            assertThat(response.status()).isEqualTo(503);
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    private static OAuthTokenEndpointClient client(int retries) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new OAuthTokenEndpointClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(2),
                1024 * 1024,
                retries,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
    }
}
