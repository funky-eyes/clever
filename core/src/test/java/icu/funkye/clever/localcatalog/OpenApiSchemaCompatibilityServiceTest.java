package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenApiSchemaCompatibilityServiceTest {
    @Test
    void fetchesDefaultOpenApiJsonAndMatchesContextForgeResponseSemantics() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openapi.json", exchange -> {
            byte[] body =
                    """
                    {"openapi":"3.0.3","components":{"schemas":{
                      "Input":{"type":"object","properties":{"x":{"type":"number"}}},
                      "Output":{"type":"object","properties":{"value":{"type":"number"},"remote":{"$ref":"https://evil.example/schema.json"}}}
                    }},"paths":{"/calculate":{"post":{
                      "requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Input"}}}},
                      "responses":{"200":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Output"}}}}}
                    }}}}
                    """
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenApiSchemaCompatibilityService service = service(port, 1024 * 1024);
            var result = service.fetchAndExtract("http://127.0.0.1:" + port + "/calculate", "POST", null);

            assertThat(result.specUrl()).isEqualTo("http://127.0.0.1:" + port + "/openapi.json");
            assertThat(result.inputSchema()
                            .path("properties")
                            .path("x")
                            .path("type")
                            .asText())
                    .isEqualTo("number");
            assertThat(result.outputSchema()
                            .path("properties")
                            .path("value")
                            .path("type")
                            .asText())
                    .isEqualTo("number");
            assertThat(result.outputSchema().toString()).doesNotContain("evil.example");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void neverFollowsOpenApiRedirects() throws Exception {
        AtomicInteger redirectedHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/spec", exchange -> {
            exchange.getResponseHeaders().add("Location", "/actual");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/actual", exchange -> {
            redirectedHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenApiSchemaCompatibilityService service = service(port, 1024 * 1024);
            assertThatThrownBy(() -> service.fetchAndExtract(
                            "http://127.0.0.1:" + port + "/calculate", "POST", "http://127.0.0.1:" + port + "/spec"))
                    .isInstanceOf(OpenApiSchemaCompatibilityService.SpecFetchException.class)
                    .hasMessageContaining("302");
            assertThat(redirectedHits.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsOversizedSpecWithoutParsingIt() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openapi.json", exchange -> {
            byte[] body = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenApiSchemaCompatibilityService service = service(port, 8);
            assertThatThrownBy(() -> service.fetchAndExtract("http://127.0.0.1:" + port + "/calculate", "POST", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("too large");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void decodesGzipAndAppliesLimitToDecodedSpec() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] plain =
                """
                {"openapi":"3.0.3","paths":{"/calculate":{"get":{"responses":{"200":{"description":"ok"}}}}}}
                """
                        .getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(plain);
        }
        server.createContext("/openapi.json", exchange -> {
            byte[] body = compressed.toByteArray();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertThat(service(port, 1024 * 1024)
                            .fetchDocument("http://127.0.0.1:" + port + "/openapi.json")
                            .document()
                            .path("openapi")
                            .asText())
                    .isEqualTo("3.0.3");
            assertThatThrownBy(() -> service(port, 32).fetchDocument("http://127.0.0.1:" + port + "/openapi.json"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("too large");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void specFetchCancelsStalledBodyAfterHeadersAtConfiguredDeadline() throws Exception {
        CountDownLatch firstByteSent = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        AtomicInteger upstreamHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stalled-spec", exchange -> {
            try {
                upstreamHits.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 2048);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                firstByteSent.countDown();
                releaseBody.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException cancelled) {
                // The HTTP exchange may be closed by the timeout cancellation.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenApiSchemaCompatibilityService resolver = new OpenApiSchemaCompatibilityService(
                    ApacheHttpTestClients.bounded(),
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    Duration.ofMillis(900),
                    4096);
            assertThatThrownBy(() -> resolver.fetchDocument("http://127.0.0.1:" + port + "/stalled-spec"))
                    .isInstanceOf(HttpTimeoutException.class)
                    .hasMessageContaining("deadline");
            assertThat(firstByteSent.getCount()).isZero();
            assertThat(upstreamHits).hasValue(1);
        } finally {
            releaseBody.countDown();
            server.stop(0);
        }
    }

    @Test
    void chunkedSpecWithoutContentLengthIsWireByteBounded() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chunked-spec", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                // Zero means chunked encoding for this HttpServer API: the
                // transport must enforce the cap without Content-Length.
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("x".repeat(4096).getBytes(StandardCharsets.UTF_8));
            } catch (IOException cancelled) {
                // The size-limiting subscriber may cancel early.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertThatThrownBy(() -> service(port, 128).fetchDocument("http://127.0.0.1:" + port + "/chunked-spec"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("OpenAPI spec response too large");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void returnsOperationNotFoundForUnknownPathOrMethod() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/openapi.json", exchange -> {
            byte[] body =
                    """
                    {"openapi":"3.0.3","paths":{"/calculate":{"post":{"responses":{"200":{"description":"ok"}}}}}}
                    """
                            .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            OpenApiSchemaCompatibilityService service = service(port, 1024 * 1024);
            assertThatThrownBy(() -> service.fetchAndExtract("http://127.0.0.1:" + port + "/missing", "POST", null))
                    .isInstanceOf(OpenApiSchemaCompatibilityService.OperationNotFoundException.class)
                    .hasMessageContaining("Path '/missing'");
            assertThatThrownBy(() -> service.fetchAndExtract("http://127.0.0.1:" + port + "/calculate", "GET", null))
                    .isInstanceOf(OpenApiSchemaCompatibilityService.OperationNotFoundException.class)
                    .hasMessageContaining("Method 'get'");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsPrivateToolUrlWithoutExplicitAllowlistBeforeFetch() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        OpenApiSchemaCompatibilityService service = new OpenApiSchemaCompatibilityService(
                ApacheHttpTestClients.bounded(client),
                new UpstreamTargetPolicy(Set.of(), false),
                Duration.ofSeconds(2),
                1024 * 1024);
        assertThatThrownBy(() -> service.fetchAndExtract("http://127.0.0.1:8080/calculate", "POST", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowlist");
    }

    private static OpenApiSchemaCompatibilityService service(int port, int maxBytes) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new OpenApiSchemaCompatibilityService(
                ApacheHttpTestClients.bounded(client),
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                Duration.ofSeconds(2),
                maxBytes);
    }
}
