package icu.funkye.clever.localcatalog;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalToolExecutorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void dispatchAuthorizationTimeRemainsGatewayWorkInMetrics() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/tool", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/tool",
                    null,
                    null,
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            var metrics = new PlatformRuntimeMetrics();
            try (HttpClient client = HttpClient.newHttpClient();
                    LocalToolExecutor executor = new LocalToolExecutor(
                            ApacheHttpTestClients.transport(client),
                            Duration.ofSeconds(5),
                            1024 * 1024,
                            1024 * 1024,
                            new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                            null,
                            metrics);
                    var scope = metrics.beginBusiness(PlatformRuntimeMetrics.Protocol.HTTP1)) {
                long start = System.nanoTime();
                var result = executor.execute(tool, JSON.createObjectNode(), () -> Thread.sleep(200));
                long elapsed = System.nanoTime() - start;
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(scope.upstreamNanos()).isPositive();
                assertThat(elapsed - scope.upstreamNanos())
                        .isGreaterThanOrEqualTo(Duration.ofMillis(180).toNanos());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executesContextForgeStylePathQueryHeaderAndBodyMappings() throws Exception {
        AtomicReference<String> rawPath = new AtomicReference<>();
        AtomicReference<String> rawQuery = new AtomicReference<>();
        AtomicReference<String> requestId = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            rawPath.set(exchange.getRequestURI().getRawPath());
            rawQuery.set(exchange.getRequestURI().getRawQuery());
            requestId.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/ignored/{id}",
                    "http://127.0.0.1:" + port,
                    "/v1/users/{id}",
                    JSON.createObjectNode().put("searchTerm", "q"),
                    JSON.createObjectNode().put("requestId", "X-Request-Id"),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            var arguments = JSON.createObjectNode();
            arguments.put("id", "a b");
            arguments.put("searchTerm", "hello world");
            arguments.put("requestId", "req-1");
            arguments.put("payload", "kept-in-body");

            var result = executor().execute(tool, arguments);

            assertThat(rawPath.get()).isEqualTo("/v1/users/a%20b");
            assertThat(rawQuery.get()).isEqualTo("q=hello+world");
            assertThat(requestId.get()).isEqualTo("req-1");
            assertThat(JSON.readTree(body.get()))
                    .isEqualTo(JSON.createObjectNode().put("payload", "kept-in-body"));
            assertThat(result.path("isError").asBoolean()).isFalse();
            assertThat(result.path("structuredContent").path("ok").asBoolean()).isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsArgumentsThatDoNotSatisfyInputSchemaBeforeNetworkExecution() throws Exception {
        var schema = JSON.createObjectNode().put("type", "object");
        schema.putArray("required").add("id");
        schema.putObject("properties").putObject("id").put("type", "integer").put("minimum", 1);
        LocalToolRecord tool = withInputSchema(
                tool(
                        "https://example.com/tool",
                        null,
                        null,
                        JSON.createObjectNode(),
                        JSON.createObjectNode(),
                        JSON.createArrayNode(),
                        JSON.createArrayNode(),
                        JSON.createArrayNode()),
                schema);

        assertThatThrownBy(
                        () -> executor().execute(tool, JSON.createObjectNode().put("id", 0)))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602))
                .hasMessageContaining("inputSchema")
                .hasMessageContaining("minimum");
    }

    @Test
    void rejectsTargetOutsideToolAllowlist() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            throw new AssertionError("request must not reach upstream");
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/tool",
                    null,
                    null,
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("example.com"),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            assertThatThrownBy(() -> executor().execute(tool, JSON.createObjectNode()))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("allowlist");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsConfiguredPluginChainUntilCpexExecutionExists() {
        LocalToolRecord tool = tool(
                "https://example.com/tool",
                null,
                null,
                JSON.createObjectNode(),
                JSON.createObjectNode(),
                JSON.createArrayNode(),
                JSON.createArrayNode().add("rate_limit"),
                JSON.createArrayNode());
        assertThatThrownBy(() -> executor().execute(tool, JSON.createObjectNode()))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("CPEX execution is not implemented");
    }

    @Test
    void executesOpenApiJsonBodyCookieAndQueryApiKeyMappings() throws Exception {
        AtomicReference<String> rawQuery = new AtomicReference<>();
        AtomicReference<String> cookie = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            rawQuery.set(exchange.getRequestURI().getRawQuery());
            cookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var auth = JSON.createObjectNode()
                    .put("in", "query")
                    .put("name", "api_key")
                    .put("value", "s e c");
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-openapi",
                    "create",
                    null,
                    "http://127.0.0.1:" + port + "/pets/{id}",
                    "POST",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    "api_key",
                    auth,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/pets/{id}",
                    JSON.createObjectNode().put("filter", "q"),
                    JSON.createObjectNode(),
                    JSON.createObjectNode().put("session", "sid"),
                    "json",
                    "body",
                    "application/json",
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            var arguments = JSON.createObjectNode();
            arguments.put("id", "p 1");
            arguments.put("filter", "new");
            arguments.put("session", "a;b");
            arguments.set("body", JSON.createObjectNode().put("name", "Milo"));

            var result = executor().execute(tool, arguments);

            assertThat(rawQuery.get()).contains("q=new").contains("api_key=s+e+c");
            assertThat(cookie.get()).isEqualTo("sid=a%3Bb");
            assertThat(contentType.get()).startsWith("application/json");
            assertThat(JSON.readTree(body.get()).path("name").asText()).isEqualTo("Milo");
            assertThat(result.path("isError").asBoolean()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executesOpenApiFormBodyWithoutLeakingMappedArgumentsIntoBody() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-form",
                    "submit",
                    null,
                    "http://127.0.0.1:" + port + "/submit",
                    "POST",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    null,
                    null,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/submit",
                    JSON.createObjectNode(),
                    JSON.createObjectNode().put("requestId", "X-Request-Id"),
                    JSON.createObjectNode(),
                    "form",
                    "body",
                    "application/x-www-form-urlencoded",
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            var arguments = JSON.createObjectNode();
            arguments.put("requestId", "r1");
            var formBody = JSON.createObjectNode().put("name", "a b");
            formBody.putArray("tag").add("x").add("y");
            arguments.set("body", formBody);

            executor().execute(tool, arguments);
            assertThat(body.get()).isEqualTo("name=a+b&tag=x&tag=y");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesOpenApiParameterSerializationStyles() throws Exception {
        AtomicReference<String> rawPath = new AtomicReference<>();
        AtomicReference<String> rawQuery = new AtomicReference<>();
        AtomicReference<String> header = new AtomicReference<>();
        AtomicReference<String> cookie = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            rawPath.set(exchange.getRequestURI().getRawPath());
            rawQuery.set(exchange.getRequestURI().getRawQuery());
            header.set(exchange.getRequestHeaders().getFirst("X-Ids"));
            cookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var input = JSON.createObjectNode().put("type", "object");
            input.putObject("properties")
                    .putObject("coords")
                    .put("type", "object")
                    .put("x-clever-openapi-style", "matrix")
                    .put("x-clever-openapi-explode", true);
            var query = JSON.createObjectNode();
            query.putObject("filter")
                    .put("name", "filter")
                    .put("style", "deepObject")
                    .put("explode", true);
            query.putObject("ids")
                    .put("name", "ids")
                    .put("style", "pipeDelimited")
                    .put("explode", false);
            var headers = JSON.createObjectNode();
            headers.putObject("headerIds")
                    .put("name", "X-Ids")
                    .put("style", "simple")
                    .put("explode", false);
            var cookies = JSON.createObjectNode();
            cookies.putObject("prefs").put("name", "prefs").put("style", "form").put("explode", true);
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-styles",
                    "styles",
                    null,
                    "http://127.0.0.1:" + port + "/items/{coords}",
                    "POST",
                    null,
                    null,
                    input,
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    null,
                    null,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/items/{coords}",
                    query,
                    headers,
                    cookies,
                    "none",
                    null,
                    null,
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            var arguments = JSON.createObjectNode();
            arguments.set("coords", JSON.createObjectNode().put("x", "1").put("y", "2"));
            arguments.set(
                    "filter", JSON.createObjectNode().put("color", "red blue").put("size", "L"));
            arguments.putArray("ids").add("a").add("b c");
            arguments.putArray("headerIds").add("h1").add("h2");
            arguments.set("prefs", JSON.createObjectNode().put("theme", "dark").put("lang", "en"));

            executor().execute(tool, arguments);

            assertThat(rawPath.get()).isEqualTo("/items/;x=1;y=2");
            assertThat(rawQuery.get())
                    .contains("filter%5Bcolor%5D=red%20blue")
                    .contains("filter%5Bsize%5D=L")
                    .contains("ids=a%7Cb%20c");
            assertThat(header.get()).isEqualTo("h1,h2");
            assertThat(cookie.get()).contains("theme=dark").contains("lang=en");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executesOpenApiFormEncodingMetadata() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var input = JSON.createObjectNode().put("type", "object");
            var bodySchema = input.putObject("properties").putObject("body").put("type", "object");
            bodySchema
                    .putObject("x-clever-openapi-encoding")
                    .putObject("tags")
                    .put("name", "tags")
                    .put("style", "pipeDelimited")
                    .put("explode", false);
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-form-encoding",
                    "submit",
                    null,
                    "http://127.0.0.1:" + port + "/submit",
                    "POST",
                    null,
                    null,
                    input,
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    null,
                    null,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/submit",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    "form",
                    "body",
                    "application/x-www-form-urlencoded",
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            var arguments = JSON.createObjectNode();
            arguments.set(
                    "body",
                    JSON.createObjectNode()
                            .set("tags", JSON.createArrayNode().add("a").add("b c")));

            executor().execute(tool, arguments);
            assertThat(body.get()).isEqualTo("tags=a%7Cb%20c");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executesCompositeBearerAndQueryApiKeyAuthentication() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> rawQuery = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            rawQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var auth = JSON.createObjectNode();
            var schemes = auth.putArray("schemes");
            schemes.addObject()
                    .put("scheme", "key")
                    .put("auth_type", "api_key")
                    .putObject("auth_config")
                    .put("in", "query")
                    .put("name", "api_key")
                    .put("value", "secret key");
            schemes.addObject()
                    .put("scheme", "bearer")
                    .put("auth_type", "bearer")
                    .putObject("auth_config")
                    .put("token", "access-token");
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-composite",
                    "composite",
                    null,
                    "http://127.0.0.1:" + port + "/x",
                    "GET",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    "composite",
                    auth,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/x",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    "none",
                    null,
                    null,
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);

            executor().execute(tool, JSON.createObjectNode());

            assertThat(authorization.get()).isEqualTo("Bearer access-token");
            assertThat(rawQuery.get()).isEqualTo("api_key=secret+key");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void obtainsCachesAndAppliesOAuthClientCredentialsToken() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger toolRequests = new AtomicInteger();
        AtomicReference<String> tokenAuthorization = new AtomicReference<>();
        AtomicReference<String> tokenForm = new AtomicReference<>();
        AtomicReference<String> toolAuthorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            tokenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            tokenForm.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"access_token\":\"machine-token\",\"token_type\":\"Bearer\",\"expires_in\":3600}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/oauth-tool", exchange -> {
            toolRequests.incrementAndGet();
            toolAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            var endpoint = new icu.funkye.clever.upstream.OAuthTokenEndpointClient(
                    ApacheHttpTestClients.bounded(client), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
            var tokenProvider = new LocalToolOAuthTokenProvider(endpoint, Duration.ofSeconds(60));
            LocalToolExecutor executor = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(client),
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    1024 * 1024,
                    policy,
                    tokenProvider);

            var auth = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/token")
                    .put("client_id", "client")
                    .put("client_secret", "secret")
                    .put("token_endpoint_auth_method", "client_secret_basic");
            auth.putArray("scopes").add("read");
            LocalToolRecord tool = new LocalToolRecord(
                    "oauth-tool",
                    "oauth-tool",
                    null,
                    "http://127.0.0.1:" + port + "/oauth-tool",
                    "GET",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    "oauth_client_credentials",
                    auth,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/oauth-tool",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    "none",
                    null,
                    null,
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);

            var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
            assertThatThrownBy(() -> executor.execute(tool, JSON.createObjectNode(), () -> {
                        throw rejection;
                    }))
                    .isSameAs(rejection);
            assertThat(tokenRequests).hasValue(0);
            assertThat(toolRequests).hasValue(0);
            AtomicInteger checks = new AtomicInteger();
            assertThat(executor.execute(tool, JSON.createObjectNode(), checks::incrementAndGet)
                            .path("isError")
                            .asBoolean())
                    .isFalse();
            assertThat(checks).hasValue(2); // token endpoint, then Tool endpoint
            assertThat(executor.execute(tool, JSON.createObjectNode())
                            .path("isError")
                            .asBoolean())
                    .isFalse();

            assertThat(tokenRequests.get()).isEqualTo(1);
            assertThat(toolRequests.get()).isEqualTo(2);
            assertThat(tokenAuthorization.get())
                    .isEqualTo(icu.funkye.clever.upstream.OAuthTokenEndpointClient.basic("client", "secret"));
            assertThat(tokenForm.get())
                    .contains("grant_type=client_credentials")
                    .contains("scope=read");
            assertThat(toolAuthorization.get()).isEqualTo("Bearer machine-token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidatesOAuthClientCredentialsAndRetriesOneUpstream401() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        AtomicInteger toolRequests = new AtomicInteger();
        AtomicReference<String> lastQuery = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/retry-token", exchange -> {
            int request = tokenRequests.incrementAndGet();
            String token = request == 1 ? "stale-token" : "fresh-token";
            byte[] response = ("{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/retry-tool", exchange -> {
            toolRequests.incrementAndGet();
            lastQuery.set(exchange.getRequestURI().getRawQuery());
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if ("Bearer stale-token".equals(authorization)) {
                exchange.sendResponseHeaders(401, -1);
            } else {
                assertThat(authorization).isEqualTo("Bearer fresh-token");
                byte[] response = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            var endpoint = new icu.funkye.clever.upstream.OAuthTokenEndpointClient(
                    ApacheHttpTestClients.bounded(client), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
            var tokenProvider = new LocalToolOAuthTokenProvider(endpoint, Duration.ofSeconds(60));
            LocalToolExecutor executor = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(client),
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    1024 * 1024,
                    policy,
                    tokenProvider);

            var oauth = JSON.createObjectNode()
                    .put("token_url", "http://127.0.0.1:" + port + "/retry-token")
                    .put("client_id", "client")
                    .put("client_secret", "secret");
            var auth = JSON.createObjectNode();
            var schemes = auth.putArray("schemes");
            schemes.addObject().put("auth_type", "oauth_client_credentials").set("auth_config", oauth);
            schemes.addObject()
                    .put("auth_type", "api_key")
                    .putObject("auth_config")
                    .put("in", "query")
                    .put("name", "api_key")
                    .put("value", "k");
            LocalToolRecord tool = new LocalToolRecord(
                    "retry-tool",
                    "retry-tool",
                    null,
                    "http://127.0.0.1:" + port + "/retry-tool",
                    "GET",
                    null,
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    JSON.createArrayNode(),
                    "composite",
                    auth,
                    null,
                    5_000L,
                    "http://127.0.0.1:" + port,
                    "/retry-tool",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    "none",
                    null,
                    null,
                    true,
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);

            AtomicInteger checks = new AtomicInteger();
            var rejection = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
            assertThatThrownBy(() -> executor.execute(tool, JSON.createObjectNode(), () -> {
                        if (checks.incrementAndGet() == 3) throw rejection;
                    }))
                    .isSameAs(rejection);
            assertThat(tokenRequests).hasValue(1);
            assertThat(toolRequests).hasValue(1);
            var result = executor.execute(tool, JSON.createObjectNode(), () -> {});

            assertThat(result.path("isError").asBoolean()).isFalse();
            assertThat(tokenRequests.get()).isEqualTo(2);
            assertThat(toolRequests.get()).isEqualTo(2);
            assertThat(lastQuery.get()).isEqualTo("api_key=k");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oauthRuntimeRejectsUntrustedSpecDerivedCrossOriginTokenUrlBeforeNetwork() throws Exception {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var endpoint = new icu.funkye.clever.upstream.OAuthTokenEndpointClient(
                ApacheHttpTestClients.bounded(), Duration.ofSeconds(2), 1024, 0, policy);
        var provider = new LocalToolOAuthTokenProvider(endpoint, Duration.ofSeconds(60));
        var config = JSON.createObjectNode()
                .put("token_url", "http://127.0.0.1:9/token")
                .put("client_id", "client")
                .put("client_secret", "secret")
                .put("_clever_token_url_requires_trust", true);

        assertThatThrownBy(() -> provider.accessToken(config))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("explicit operator trust");
    }

    @Test
    void convertsSuccessfulOutputSchemaViolationIntoToolError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/schema", exchange -> {
            byte[] response = "{\"id\":\"wrong-type\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var schema = JSON.createObjectNode().put("type", "object");
            schema.putArray("required").add("id");
            schema.putObject("properties").putObject("id").put("type", "integer");
            LocalToolRecord tool = withOutputSchema(
                    tool(
                            "http://127.0.0.1:" + port + "/schema",
                            "http://127.0.0.1:" + port,
                            "/schema",
                            JSON.createObjectNode(),
                            JSON.createObjectNode(),
                            JSON.createArrayNode().add("127.0.0.1:" + port),
                            JSON.createArrayNode(),
                            JSON.createArrayNode()),
                    schema);

            var result = executor().execute(tool, JSON.createObjectNode());

            assertThat(result.path("isError").asBoolean()).isTrue();
            assertThat(result.has("structuredContent")).isFalse();
            assertThat(result.path("content").get(0).path("text").asText())
                    .contains("outputSchema validation")
                    .contains("$.id")
                    .contains("type");
            assertThat(result.path("_meta").path("httpStatus").asInt()).isEqualTo(200);
            assertThat(result.path("_meta").path("outputSchemaValid").asBoolean())
                    .isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotOverrideUpstreamErrorWithOutputSchemaValidation() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/schema-error", exchange -> {
            byte[] response = "{\"error\":\"upstream\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(422, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var schema = JSON.createObjectNode().put("type", "object");
            schema.putArray("required").add("id");
            schema.putObject("properties").putObject("id").put("type", "integer");
            LocalToolRecord tool = withOutputSchema(
                    tool(
                            "http://127.0.0.1:" + port + "/schema-error",
                            "http://127.0.0.1:" + port,
                            "/schema-error",
                            JSON.createObjectNode(),
                            JSON.createObjectNode(),
                            JSON.createArrayNode().add("127.0.0.1:" + port),
                            JSON.createArrayNode(),
                            JSON.createArrayNode()),
                    schema);

            var result = executor().execute(tool, JSON.createObjectNode());

            assertThat(result.path("isError").asBoolean()).isTrue();
            assertThat(result.path("structuredContent").path("error").asText()).isEqualTo("upstream");
            assertThat(result.path("content").get(0).path("text").asText()).doesNotContain("outputSchema validation");
            assertThat(result.path("_meta").path("httpStatus").asInt()).isEqualTo(422);
            assertThat(result.path("_meta").has("outputSchemaValid")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marksValidatedSuccessfulStructuredContent() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/schema-ok", exchange -> {
            byte[] response = "{\"id\":9}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var schema = JSON.createObjectNode().put("type", "object");
            schema.putArray("required").add("id");
            schema.putObject("properties").putObject("id").put("type", "integer");
            LocalToolRecord tool = withOutputSchema(
                    tool(
                            "http://127.0.0.1:" + port + "/schema-ok",
                            "http://127.0.0.1:" + port,
                            "/schema-ok",
                            JSON.createObjectNode(),
                            JSON.createObjectNode(),
                            JSON.createArrayNode().add("127.0.0.1:" + port),
                            JSON.createArrayNode(),
                            JSON.createArrayNode()),
                    schema);

            var result = executor().execute(tool, JSON.createObjectNode());

            assertThat(result.path("isError").asBoolean()).isFalse();
            assertThat(result.path("structuredContent").path("id").asInt()).isEqualTo(9);
            assertThat(result.path("_meta").path("outputSchemaValid").asBoolean())
                    .isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emitsExplicitNullStructuredContentWhenOutputSchemaAcceptsNull() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/schema-null", exchange -> {
            byte[] response = "null".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var schema = JSON.createObjectNode().put("type", "null");
            LocalToolRecord tool = withOutputSchema(
                    tool(
                            "http://127.0.0.1:" + port + "/schema-null",
                            "http://127.0.0.1:" + port,
                            "/schema-null",
                            JSON.createObjectNode(),
                            JSON.createObjectNode(),
                            JSON.createArrayNode().add("127.0.0.1:" + port),
                            JSON.createArrayNode(),
                            JSON.createArrayNode()),
                    schema);

            var result = executor().execute(tool, JSON.createObjectNode());

            assertThat(result.path("isError").asBoolean()).isFalse();
            assertThat(result.has("structuredContent")).isTrue();
            assertThat(result.get("structuredContent").isNull()).isTrue();
            assertThat(result.path("_meta").path("outputSchemaValid").asBoolean())
                    .isTrue();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void appliesJqResponseFilterAsContextForgeCompatibleOutputList() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jq", exchange -> {
            byte[] response = "{\"items\":[{\"id\":3},{\"id\":5}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord base = tool(
                    "http://127.0.0.1:" + port + "/jq",
                    "http://127.0.0.1:" + port,
                    "/jq",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            LocalToolRecord filtered = withJsonPathFilter(base, ".items[].id");
            try (LocalToolExecutor executor = executor()) {
                var result = executor.execute(filtered, JSON.createObjectNode());
                assertThat(result.path("structuredContent")).isEqualTo(JSON.readTree("[3,5]"));
                assertThat(result.path("content").get(0).path("text").asText()).isEqualTo("[3,5]");
            }
            try (LocalToolExecutor executor = executor()) {
                var legacy = executor.execute(withJsonPathFilter(base, "$"), JSON.createObjectNode());
                assertThat(legacy.path("structuredContent").path("items").size())
                        .isEqualTo(2);
            }
        } finally {
            server.stop(0);
        }
    }

    private static LocalToolExecutor executor() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new LocalToolExecutor(
                ApacheHttpTestClients.transport(client),
                Duration.ofSeconds(5),
                1024 * 1024,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
    }

    private static LocalToolRecord withJsonPathFilter(LocalToolRecord tool, String filter) {
        return new LocalToolRecord(
                tool.id(),
                tool.name(),
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                tool.headers(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations(),
                filter,
                tool.tags(),
                tool.authType(),
                tool.authConfig(),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                tool.queryMapping(),
                tool.headerMapping(),
                tool.cookieMapping(),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                tool.allowlist(),
                tool.pluginChainPre(),
                tool.pluginChainPost(),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                tool.updatedAt(),
                tool.version());
    }

    private static LocalToolRecord withInputSchema(LocalToolRecord tool, tools.jackson.databind.JsonNode inputSchema) {
        return new LocalToolRecord(
                tool.id(),
                tool.name(),
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                tool.headers(),
                inputSchema,
                tool.outputSchema(),
                tool.annotations(),
                tool.jsonPathFilter(),
                tool.tags(),
                tool.authType(),
                tool.authConfig(),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                tool.queryMapping(),
                tool.headerMapping(),
                tool.cookieMapping(),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                tool.allowlist(),
                tool.pluginChainPre(),
                tool.pluginChainPost(),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                tool.updatedAt(),
                tool.version());
    }

    private static LocalToolRecord withOutputSchema(
            LocalToolRecord tool, tools.jackson.databind.JsonNode outputSchema) {
        return new LocalToolRecord(
                tool.id(),
                tool.name(),
                tool.displayName(),
                tool.url(),
                tool.requestType(),
                tool.description(),
                tool.headers(),
                tool.inputSchema(),
                outputSchema,
                tool.annotations(),
                tool.jsonPathFilter(),
                tool.tags(),
                tool.authType(),
                tool.authConfig(),
                tool.rateLimit(),
                tool.timeoutMs(),
                tool.baseUrl(),
                tool.pathTemplate(),
                tool.queryMapping(),
                tool.headerMapping(),
                tool.cookieMapping(),
                tool.bodyMode(),
                tool.bodyArgument(),
                tool.bodyContentType(),
                tool.exposePassthrough(),
                tool.allowlist(),
                tool.pluginChainPre(),
                tool.pluginChainPost(),
                tool.enabled(),
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                tool.updatedAt(),
                tool.version());
    }

    private static LocalToolRecord tool(
            String url,
            String baseUrl,
            String pathTemplate,
            tools.jackson.databind.JsonNode queryMapping,
            tools.jackson.databind.JsonNode headerMapping,
            tools.jackson.databind.JsonNode allowlist,
            tools.jackson.databind.JsonNode pluginPre,
            tools.jackson.databind.JsonNode pluginPost) {
        return new LocalToolRecord(
                "tool-1",
                "tool",
                null,
                url,
                "POST",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                5_000L,
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                true,
                allowlist,
                pluginPre,
                pluginPost,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
    }

    @Test
    void truncatedPostResponseDoesNotRetryAnAlreadyDispatchedTool() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger authorizationChecks = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/tool", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 10);
            exchange.getResponseBody().write(new byte[] {1, 2});
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/tool",
                    null,
                    null,
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            try (LocalToolExecutor executor = executor()) {
                assertThatThrownBy(() ->
                                executor.execute(tool, JSON.createObjectNode(), authorizationChecks::incrementAndGet))
                        .isInstanceOf(IOException.class);
            }
            assertThat(requests).hasValue(1);
            assertThat(authorizationChecks).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void responseBodyStallAfterHeadersRespectsLocalToolDeadline() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(LocalToolExecutor.class);
        Level oldLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        logger.setLevel(Level.WARN);
        LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
        CountDownLatch bodyStarted = new CountDownLatch(1);
        CountDownLatch releaseBody = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stalled-body", exchange -> {
            try {
                requests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("content-type", "application/json");
                // Announce a nonempty body, send its first byte and intentionally
                // stall before completion. A headers-only timeout would miss it.
                exchange.sendResponseHeaders(200, 1024);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                bodyStarted.countDown();
                releaseBody.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException cancelled) {
                // The bounded HTTP transport is expected to cancel the stream.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/stalled-body",
                    "http://127.0.0.1:" + port,
                    "/stalled-body",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            try (LocalToolExecutor executor = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(),
                    Duration.ofMillis(900),
                    1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false))) {
                assertThatThrownBy(() -> executor.execute(tool, JSON.createObjectNode()))
                        .isInstanceOf(HttpTimeoutException.class);
            }
            assertThat(bodyStarted.getCount()).isZero();
            assertThat(requests).hasValue(1);
            assertThat(events.list).hasSize(1);
            assertThat(events.list.get(0).getFormattedMessage())
                    .isEqualTo(
                            "MCP request failed: component=local_tool_transport, exceptionType=timeout, causeType=timeout");
            assertThat(events.list.get(0).getThrowableProxy()).isNull();
        } finally {
            releaseBody.countDown();
            server.stop(0);
            LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
            logger.detachAppender(events);
            logger.setLevel(oldLevel);
            events.stop();
        }
    }

    @Test
    void transportFailureLoggingIsRateLimitedAndUsesOnlyFixedCategories() {
        Logger logger = (Logger) LoggerFactory.getLogger(LocalToolExecutor.class);
        Level oldLevel = logger.getLevel();
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        logger.setLevel(Level.WARN);
        try {
            LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
            LocalToolExecutor.logTransportFailure(new ConnectException("message-secret"));
            LocalToolExecutor.logTransportFailure(new IOException("suppressed-secret"));
            assertThat(events.list).hasSize(1);
            assertThat(events.list.get(0).getFormattedMessage())
                    .isEqualTo(
                            "MCP request failed: component=local_tool_transport, exceptionType=connect, causeType=connect");
            LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
            LocalToolExecutor.logTransportFailure(new IOException("message-secret", new Exception("cause-secret")));
            LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
            LocalToolExecutor.logTransportFailure(new IllegalStateException("message-secret"));
            assertThat(events.list).hasSize(3);
            assertThat(events.list.get(1).getFormattedMessage())
                    .isEqualTo("MCP request failed: component=local_tool_transport, exceptionType=io, causeType=other");
            assertThat(events.list.get(2).getFormattedMessage())
                    .isEqualTo(
                            "MCP request failed: component=local_tool_transport, exceptionType=other, causeType=other");
            assertThat(LocalToolExecutor.transportCauseCategory(
                            new IOException("message-secret", new java.io.EOFException("cause-secret"))))
                    .isEqualTo("eof");
            assertThat(LocalToolExecutor.transportCauseCategory(
                            new IOException("message-secret", new java.net.SocketException("cause-secret"))))
                    .isEqualTo("socket");
            for (ILoggingEvent event : events.list) {
                assertThat(event.getFormattedMessage()).doesNotContain("secret");
                assertThat(event.getThrowableProxy()).isNull();
            }
        } finally {
            LocalToolExecutor.LAST_TRANSPORT_FAILURE_LOG_NANOS.set(0);
            logger.detachAppender(events);
            logger.setLevel(oldLevel);
            events.stop();
        }
    }

    @Test
    void rawResponseBodyByteLimitAppliesBeforeMaterializingText() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/large-body", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = "x".repeat(4096).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "text/plain");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException cancelled) {
                // A streaming response-size subscriber may cancel early.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/large-body",
                    "http://127.0.0.1:" + port,
                    "/large-body",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            try (LocalToolExecutor executor = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(),
                    Duration.ofSeconds(2),
                    1024,
                    256,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false))) {
                assertThatThrownBy(() -> executor.execute(tool, JSON.createObjectNode()))
                        .isInstanceOf(McpServiceException.class)
                        .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES")
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32001));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void decodesGzipResponseAndBoundsDecodedBytes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] plain = "{\"ok\":true,\"payload\":\"abcdefghijklmnopqrstuvwxyz\"}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(plain);
        }
        server.createContext("/gzip", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Accept-Encoding")).contains("gzip");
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
            LocalToolRecord tool = tool(
                    "http://127.0.0.1:" + port + "/gzip",
                    "http://127.0.0.1:" + port,
                    "/gzip",
                    JSON.createObjectNode(),
                    JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port),
                    JSON.createArrayNode(),
                    JSON.createArrayNode());
            LocalToolExecutor ok = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(),
                    Duration.ofSeconds(2),
                    1024,
                    1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            assertThat(ok.execute(tool, JSON.createObjectNode())
                            .path("structuredContent")
                            .path("ok")
                            .asBoolean())
                    .isTrue();

            LocalToolExecutor bounded = new LocalToolExecutor(
                    ApacheHttpTestClients.transport(),
                    Duration.ofSeconds(2),
                    1024,
                    16,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            assertThatThrownBy(() -> bounded.execute(tool, JSON.createObjectNode()))
                    .isInstanceOf(icu.funkye.clever.mcp.McpServiceException.class)
                    .hasMessageContaining("exceeds CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
        } finally {
            server.stop(0);
        }
    }
}
