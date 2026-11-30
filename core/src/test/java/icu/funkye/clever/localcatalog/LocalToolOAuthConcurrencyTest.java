package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.OAuthTokenEndpointClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LocalToolOAuthConcurrencyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void cacheMissesDoNotSerializeAndEveryAttemptChecksAuthorization() throws Exception {
        int count = 3;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var requests = new AtomicInteger();
        var checks = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 10);
        try (var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
                var callers = Executors.newVirtualThreadPerTaskExecutor();
                var http = HttpClient.newHttpClient()) {
            server.setExecutor(serverExecutor);
            server.createContext("/token", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    requests.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    byte[] body = "{\"access_token\":\"issued\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var endpoint = new OAuthTokenEndpointClient(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(10), 1024 * 1024, 0, policy);
            var provider = new LocalToolOAuthTokenProvider(endpoint, Duration.ofSeconds(60));
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            try {
                var calls = new ArrayList<java.util.concurrent.Future<String>>();
                for (int i = 0; i < count; i++)
                    calls.add(callers.submit(() -> provider.accessToken(config, () -> {
                        assertThat(Thread.currentThread().isVirtual()).isTrue();
                        checks.incrementAndGet();
                    })));
                assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                for (var call : calls)
                    assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo("issued");
                assertThat(checks).hasValue(count);
                assertThat(provider.accessToken(config)).isEqualTo("issued");
                assertThat(requests).hasValue(count);
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    void invalidationPreventsALateTokenResponseFromRepopulatingCache() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 10);
        try (var serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
                var callers = Executors.newVirtualThreadPerTaskExecutor();
                var http = HttpClient.newHttpClient()) {
            server.setExecutor(serverExecutor);
            server.createContext("/token", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    int attempt = requests.incrementAndGet();
                    if (attempt == 1) {
                        entered.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    byte[] body = ("{\"access_token\":\"" + (attempt == 1 ? "old" : "new") + "\",\"expires_in\":3600}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var provider = new LocalToolOAuthTokenProvider(
                    new OAuthTokenEndpointClient(
                            ApacheHttpTestClients.bounded(http), Duration.ofSeconds(10), 1024 * 1024, 0, policy),
                    Duration.ofSeconds(60));
            var config = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + server.getAddress().getPort() + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            try {
                var first = callers.submit(() -> provider.accessToken(config));
                assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                provider.invalidate(config);
                release.countDown();
                assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo("old");
                assertThat(provider.accessToken(config)).isEqualTo("new");
                assertThat(provider.accessToken(config)).isEqualTo("new");
                assertThat(requests).hasValue(2);
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }
}
