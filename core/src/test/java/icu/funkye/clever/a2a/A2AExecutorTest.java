package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.SpanData;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class A2AExecutorTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void envelopeNormalizesV1MethodAndDoesNotForwardCallerCredentials() throws Exception {
        AtomicReference<JsonNode> body = new AtomicReference<>();
        AtomicReference<String> version = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> tenant = new AtomicReference<>();
        AtomicReference<String> cookie = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                body.set(JSON.readTree(exchange.getRequestBody()));
                version.set(exchange.getRequestHeaders().getFirst("A2A-Version"));
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                tenant.set(exchange.getRequestHeaders().getFirst("X-Tenant"));
                cookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
                byte[] response = "{\"jsonrpc\":\"2.0\",\"result\":{\"ok\":true},\"id\":\"upstream\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    metrics);
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("X-Tenant", "Authorization", "Cookie"),
                    "bearer",
                    JSON.createObjectNode().put("token", "upstream-token"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest incoming = new GatewayRequest(
                    "POST",
                    "/a2a/planner/invoke",
                    null,
                    Map.of(
                            "x-tenant",
                            List.of("tenant-42"),
                            "authorization",
                            List.of("Bearer caller-token"),
                            "cookie",
                            List.of("caller-cookie=secret")),
                    new byte[0],
                    null);
            ObjectNode envelope = JSON.createObjectNode();
            envelope.put("method", "message/send");
            envelope.putObject("parameters").put("query", "hello");

            GatewayResponse response = executor.invokeEnvelope(agent, envelope, incoming);

            assertThat(response.status()).isEqualTo(200);
            assertThat(body.get().path("method").asText()).isEqualTo("SendMessage");
            assertThat(body.get().path("params").path("query").asText()).isEqualTo("hello");
            assertThat(version.get()).isEqualTo("1.0");
            assertThat(authorization.get()).isEqualTo("Bearer upstream-token");
            assertThat(tenant.get()).isEqualTo("tenant-42");
            assertThat(cookie.get()).isNull();
            assertThat(metrics.prometheus())
                    .contains("clever_upstream_roundtrip_duration_seconds_count{kind=\"a2a\"} 1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void runtimeOwnedA2AHeadersCannotBeReplacedByClientOrAgentPlugin() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<com.sun.net.httpserver.Headers> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                captured.set(exchange.getRequestHeaders());
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"jsonrpc\":\"2.0\",\"result\":{},\"id\":\"up\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("A2A-Version", "Content-Type", "Accept", "X-Tenant", "x-tenant"),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest incoming = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of(
                            "a2a-version", List.of("0.2"),
                            "content-type", List.of("text/plain"),
                            "accept", List.of("text/html"),
                            "x-tenant", List.of("original")),
                    new byte[0],
                    null);
            ObjectNode body = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "request");
            for (int i = 0; i < 2; i++) {
                Map<String, List<String>> pluginOverride = i == 0
                        ? null
                        : Map.of(
                                "a2a-version", List.of("0.2"),
                                "CONTENT-TYPE", List.of("application/octet-stream"),
                                "Accept", List.of("text/html"),
                                "X-Tenant", List.of("transformed"));
                GatewayResponse response = executor.invokeJsonRpc(agent, body, incoming, pluginOverride);
                assertThat(response.status()).isEqualTo(200);
                assertThat(captured.get().get("A2A-Version")).containsExactly("1.0");
                assertThat(captured.get().get("Content-Type")).containsExactly("application/json");
                assertThat(captured.get().get("Accept")).containsExactly("application/json");
                assertThat(captured.get().get("X-Tenant")).containsExactly(i == 0 ? "original" : "transformed");
                assertThat(calls).hasValue(i + 1);
            }
            // The configured allowlist contains two case variants of X-Tenant;
            // only one value may cross the wire. A policy plugin supplying
            // conflicting variants fails closed, before any HTTP request.
            Map<String, List<String>> ambiguous = Map.of(
                    "X-Tenant", List.of("tenant-a"),
                    "x-tenant", List.of("tenant-b"));
            assertThatThrownBy(() -> executor.invokeJsonRpc(agent, body, incoming, ambiguous))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("duplicate field names");
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void apiKeyConfigurationCannotOverrideRuntimeOwnedA2AProtocolHeaders() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            ObjectNode jsonrpc = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "request");
            for (String forbidden : List.of("A2A-Version", "Content-Type", "Accept")) {
                ObjectNode authConfig =
                        JSON.createObjectNode().put("header", forbidden).put("value", "override");
                A2AAgentRecord agent = new A2AAgentRecord(
                        "a1",
                        "planner",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "api_key",
                        authConfig,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(agent, jsonrpc, incoming))
                        .as(forbidden)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("A2A api_key header is not allowed");
                assertThat(calls).hasValue(0);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredA2AAuthCannotCollideWithPassthroughOrCoerceCredentials() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<List<String>> seenKey = new AtomicReference<>();
        AtomicReference<List<String>> seenTenant = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                seenKey.set(exchange.getRequestHeaders().get("X-API-Key"));
                seenTenant.set(exchange.getRequestHeaders().get("X-Tenant"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
            GatewayRequest incoming = new GatewayRequest(
                    "POST",
                    "/a2a/planner/jsonrpc",
                    null,
                    Map.of("x-api-key", List.of("caller-injected"), "x-tenant", List.of("tenant-a")),
                    new byte[0],
                    null);
            ObjectNode jsonrpc = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "request");
            ObjectNode validConfig =
                    JSON.createObjectNode().put("header", "X-API-Key").put("value", "server-secret");

            for (String passthrough : List.of("X-API-Key", "x-api-key")) {
                A2AAgentRecord conflict = new A2AAgentRecord(
                        "a1",
                        "planner",
                        endpoint,
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(passthrough, "X-Tenant"),
                        "api_key",
                        validConfig,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(conflict, jsonrpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("conflicts with passthrough header");
                assertThat(calls).hasValue(0);
            }

            for (String reserved : List.of("X-Vault-Tokens", "traceparent", "TraceState")) {
                ObjectNode config =
                        JSON.createObjectNode().put("header", reserved).put("value", "secret");
                A2AAgentRecord invalid = new A2AAgentRecord(
                        "a1",
                        "planner",
                        endpoint,
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "api_key",
                        config,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(invalid, jsonrpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("A2A api_key header is not allowed");
                assertThat(calls).hasValue(0);
            }

            List<String> types = List.of("bearer", "basic", "api_key");
            List<ObjectNode> badConfigs = List.of(
                    JSON.createObjectNode().put("token", true),
                    JSON.createObjectNode().put("username", 12).put("password", "secret"),
                    JSON.createObjectNode().put("header", "X-API-Key").put("value", 42));
            for (int i = 0; i < types.size(); i++) {
                A2AAgentRecord invalid = new A2AAgentRecord(
                        "a1",
                        "planner",
                        endpoint,
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        types.get(i),
                        badConfigs.get(i),
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(invalid, jsonrpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("A2A auth_config")
                        .hasMessageContaining("must be a string");
                assertThat(calls).hasValue(0);
            }

            A2AAgentRecord valid = new A2AAgentRecord(
                    "a1",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("X-Tenant"),
                    "api_key",
                    validConfig,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            assertThat(executor.invokeJsonRpc(valid, jsonrpc, incoming).status())
                    .isEqualTo(200);
            assertThat(seenKey.get()).containsExactly("server-secret");
            assertThat(seenTenant.get()).containsExactly("tenant-a");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void basicAuthRejectsAmbiguousCredentialsBeforeHttpAndPreservesPasswordColon() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            ObjectNode rpc = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "basic-auth");

            // Base64 obscures malformed credentials from HTTP header validation.
            for (String[] credentials : new String[][] {
                {"admin:alias", "private-password"},
                {"ad\0min", "private-password"},
                {"admin", "private\r\npassword"},
                {"admin", "private" + (char) 0x7f + "password"}
            }) {
                A2AAgentRecord invalid = new A2AAgentRecord(
                        "a1",
                        "planner",
                        endpoint,
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "basic",
                        JSON.createObjectNode().put("username", credentials[0]).put("password", credentials[1]),
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(invalid, rpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A2A basic auth credentials are invalid")
                        .satisfies(error -> assertThat(error.getCause()).isNull());
                assertThat(calls).hasValue(0);
            }

            // Password colons remain legal; only the first colon is structural.
            A2AAgentRecord valid = new A2AAgentRecord(
                    "a2",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "basic",
                    JSON.createObjectNode().put("username", "alice").put("password", "p:ass"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            assertThat(executor.invokeJsonRpc(valid, rpc, incoming).status()).isEqualTo(200);
            assertThat(authorization.get()).isEqualTo("Basic YWxpY2U6cDphc3M=");
            assertThat(calls).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidRuntimeHeaderValuesNeverLeakSecretsOrReachTheAgent() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> receivedTenant = new AtomicReference<>();
        AtomicReference<String> receivedApiKey = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                network.incrementAndGet();
                receivedTenant.set(exchange.getRequestHeaders().getFirst("X-Tenant"));
                receivedApiKey.set(exchange.getRequestHeaders().getFirst("X-API-Key"));
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            ObjectNode rpc = JSON.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("method", "SendMessage")
                    .put("id", "secret-fence");
            A2AAgentRecord passthrough = new A2AAgentRecord(
                    "a1",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("X-Tenant"),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            String privateValue = "confidential-tenant-token\r\nInjected: leaked";
            GatewayRequest invalidIncoming = new GatewayRequest(
                    "POST", "/a2a/planner/jsonrpc", null, Map.of("X-Tenant", List.of(privateValue)), new byte[0], null);

            assertThatThrownBy(() -> executor.invokeJsonRpc(passthrough, rpc, invalidIncoming))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A passthrough header is invalid")
                    .satisfies(error -> assertThat(error.getCause()).isNull());
            // The Agent Plugin boundary may supply its own header value. Do not
            // rely on the incoming request's value being the only attack vector.
            GatewayRequest cleanIncoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            assertThatThrownBy(() -> executor.invokeJsonRpc(
                            passthrough, rpc, cleanIncoming, Map.of("x-tenant", List.of(privateValue))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A passthrough header is invalid")
                    .satisfies(error -> assertThat(error.getCause()).isNull());

            for (String authType : List.of("bearer", "api_key")) {
                ObjectNode config = "bearer".equals(authType)
                        ? JSON.createObjectNode().put("token", "confidential-auth-token\r\nInjected: leaked")
                        : JSON.createObjectNode()
                                .put("header", "X-API-Key")
                                .put("value", "confidential-auth-token\r\nInjected: leaked");
                A2AAgentRecord invalidAuth = new A2AAgentRecord(
                        "a2",
                        "planner",
                        endpoint,
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        authType,
                        config,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeJsonRpc(invalidAuth, rpc, cleanIncoming))
                        .as(authType)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A2A authentication header is invalid")
                        .satisfies(error -> assertThat(error.getCause()).isNull());
            }
            assertThat(network).hasValue(0);

            A2AAgentRecord valid = new A2AAgentRecord(
                    "a3",
                    "planner",
                    endpoint,
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("X-Tenant"),
                    "api_key",
                    JSON.createObjectNode().put("header", "X-API-Key").put("value", "server-key"),
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest allowed = new GatewayRequest(
                    "POST", "/a2a/planner/jsonrpc", null, Map.of("X-Tenant", List.of("tenant-1")), new byte[0], null);
            assertThat(executor.invokeJsonRpc(valid, rpc, allowed).status()).isEqualTo(200);
            assertThat(network).hasValue(1);
            assertThat(receivedTenant.get()).isEqualTo("tenant-1");
            assertThat(receivedApiKey.get()).isEqualTo("server-key");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jsonRpcFieldTypesFailBeforeNetworkAndValidRequestIdsRemainSupported() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                received.set(JSON.readTree(exchange.getRequestBody()));
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            ObjectNode rpc = JSON.createObjectNode().put("jsonrpc", "2.0").put("method", "SendMessage");

            for (JsonNode invalidId : List.of(
                    JSON.createArrayNode(),
                    JSON.createObjectNode(),
                    JSON.getNodeFactory().booleanNode(true),
                    JSON.getNodeFactory().booleanNode(false))) {
                rpc.set("id", invalidId);
                assertThatThrownBy(() -> executor.invokeJsonRpc(agent, rpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("JSON-RPC id must be a string, number or null");
                assertThat(calls).hasValue(0);
            }

            rpc.put("id", "valid-request");
            rpc.put("jsonrpc", 2.0);
            assertThatThrownBy(() -> executor.invokeJsonRpc(agent, rpc, incoming))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("jsonrpc must equal '2.0'");
            assertThat(calls).hasValue(0);

            rpc.put("jsonrpc", "2.0");
            rpc.put("method", 42);
            assertThatThrownBy(() -> executor.invokeJsonRpc(agent, rpc, incoming))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("JSON-RPC method must be a non-empty string");
            assertThat(calls).hasValue(0);

            rpc.put("method", "SendMessage");
            for (JsonNode invalidParams : List.of(
                    JSON.nullNode(), JSON.getNodeFactory().booleanNode(false),
                    JSON.getNodeFactory().numberNode(12), JSON.getNodeFactory().textNode("hello"))) {
                rpc.set("params", invalidParams);
                assertThatThrownBy(() -> executor.invokeJsonRpc(agent, rpc, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("JSON-RPC params must be an object or array");
                assertThat(calls).hasValue(0);
            }
            rpc.remove("params");
            int expected = 0;
            for (JsonNode validId : List.of(
                    JSON.getNodeFactory().textNode("valid-request"),
                    JSON.getNodeFactory().numberNode(42),
                    JSON.nullNode())) {
                rpc.set("id", validId);
                assertThat(executor.invokeJsonRpc(agent, rpc, incoming).status())
                        .isEqualTo(200);
                assertThat(received.get().get("id")).isEqualTo(validId);
                assertThat(calls).hasValue(++expected);
            }
            // Notifications may omit the id entirely.
            rpc.remove("id");
            assertThat(executor.invokeJsonRpc(agent, rpc, incoming).status()).isEqualTo(200);
            assertThat(received.get().has("id")).isFalse();
            assertThat(calls).hasValue(++expected);
            for (JsonNode validParams : List.of(
                    JSON.createObjectNode().put("query", "hello"),
                    JSON.createArrayNode().add("hello"))) {
                rpc.set("params", validParams);
                assertThat(executor.invokeJsonRpc(agent, rpc, incoming).status())
                        .isEqualTo(200);
                assertThat(received.get().get("params")).isEqualTo(validParams);
                assertThat(calls).hasValue(++expected);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedSimplifiedInvokeJsonFailsAsClientInput() throws Exception {
        for (String invalid : List.of("{", "[", "{not-json}")) {
            assertThatThrownBy(() -> A2AManagementApi.parseInvokeBody(invalid.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A invoke body must be valid JSON");
        }
        assertThat(A2AManagementApi.parseInvokeBody("{}".getBytes(StandardCharsets.UTF_8))
                        .isObject())
                .isTrue();
    }

    @Test
    void a2aManagementMutationsRequireJsonAndRejectAmbiguousBodiesBeforeWrites() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        AtomicInteger updates = new AtomicInteger();
        List<A2AAgentRecord> records = new ArrayList<>();
        A2AAgentRecord existing = new A2AAgentRecord(
                "a1",
                "planner",
                "http://127.0.0.1:1234/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                null,
                List.of(),
                2_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        records.add(existing);
        A2AAgentStore store = new A2AAgentStore() {
            @Override
            public List<A2AAgentRecord> list(boolean includeInactive) {
                return List.copyOf(records);
            }

            @Override
            public java.util.Optional<A2AAgentRecord> get(String id) {
                return records.stream().filter(a -> a.id().equals(id)).findFirst();
            }

            @Override
            public java.util.Optional<A2AAgentRecord> findByName(String name) {
                return records.stream().filter(a -> a.name().equals(name)).findFirst();
            }

            @Override
            public A2AAgentRecord create(A2AAgentRecord agent) {
                creates.incrementAndGet();
                records.add(agent);
                return agent;
            }

            @Override
            public A2AAgentRecord update(A2AAgentRecord agent, long expectedVersion) {
                updates.incrementAndGet();
                for (int i = 0; i < records.size(); i++) {
                    if (records.get(i).id().equals(agent.id())) {
                        records.set(i, agent);
                        return agent;
                    }
                }
                throw new IllegalStateException("missing agent");
            }

            @Override
            public boolean delete(String id) {
                return records.removeIf(a -> a.id().equals(id));
            }
        };
        UpstreamTargetPolicy targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        A2AManagementApi api = new A2AManagementApi(
                store,
                null,
                null,
                null,
                new A2AExecutor(HttpClient.newHttpClient(), Duration.ofSeconds(2), 64 * 1024, targets),
                targets);

        List<Map<String, List<String>>> invalidHeaders = List.of(
                Map.of(),
                Map.of("content-type", List.of("text/plain")),
                Map.of("content-type", List.of("application/jsonp")),
                Map.of("content-type", List.of("application/json\r\n")),
                Map.of("content-type", List.of("\napplication/json")),
                Map.of("content-type", List.of("application/json\0")),
                Map.of("content-type", List.of("application/json; charset=utf-8, text/plain")),
                Map.of("content-type", List.of("application/json; profile=\"unfinished")),
                Map.of("content-type", List.of("application/json; profile=unquoted\"junk")),
                Map.of("content-type", List.of("application/json; charset=")),
                Map.of("content-type", List.of("application/json;")),
                Map.of("content-type", List.of("application/json", "text/plain")));
        String createBody =
                "{\"name\":\"new-agent\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"visibility\":\"public\"}";
        String updateBody = "{\"description\":\"updated\"}";
        for (Map<String, List<String>> headers : invalidHeaders) {
            assertThat(api.create(managementRequest("POST", "/a2a", Map.of(), headers, createBody))
                            .status())
                    .isEqualTo(415);
            assertThat(api.update(managementRequest("PUT", "/a2a/a1", Map.of("id", "a1"), headers, updateBody))
                            .status())
                    .isEqualTo(415);
            assertThat(creates).hasValue(0);
            assertThat(updates).hasValue(0);
        }

        for (String invalid : List.of(
                "{\"name\":\"first\",\"name\":\"second\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"visibility\":\"public\"}",
                "{\"name\":\"new-agent\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"visibility\":\"public\"} {}",
                "{\"name\":\"new-agent\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"auth_config\":{\"token\":\"a\",\"token\":\"b\"},\"visibility\":\"public\"}")) {
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("valid JSON");
            assertThat(creates).hasValue(0);
        }
        assertThatThrownBy(() -> api.update(managementRequest(
                        "PUT",
                        "/a2a/a1",
                        Map.of("id", "a1"),
                        Map.of("content-type", List.of("application/json")),
                        "{\"description\":\"one\",\"description\":\"two\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("valid JSON");
        assertThat(updates).hasValue(0);

        for (String invalid : List.of(
                "{\"name\":42,\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"visibility\":\"public\"}",
                "{\"name\":\"fractional-timeout\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"timeout_ms\":1500.75,\"visibility\":\"public\"}",
                "{\"name\":\"string-timeout\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"timeout_ms\":\"1500\",\"visibility\":\"public\"}",
                "{\"name\":\"bad-auth\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"auth_config\":[],\"visibility\":\"public\"}",
                "{\"name\":\"bad-visibility\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"visibility\":true}")) {
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(creates).hasValue(0);
        }
        for (String invalid : List.of(
                "{\"version\":\"0\",\"description\":\"updated\"}",
                "{\"timeout_ms\":1000.5}",
                "{\"visibility\":true}")) {
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(updates).hasValue(0);
        }

        // Registration/update must reuse outbound authentication validation before
        // any store write; disabled agents are validated as well.
        String authBase = "{\"name\":\"invalid-auth\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",";
        for (String authFields : List.of(
                "\"auth_type\":\"bearer\"",
                "\"auth_type\":\"bearer\",\"auth_config\":{\"token\":false}",
                "\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"somebody\"}",
                "\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"admin:alias\",\"password\":\"secret\"}",
                "\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"admin\",\"password\":\"secret\\nextra\"}",
                "\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"Content-Type\",\"value\":\"secret\"}",
                "\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"traceparent\",\"value\":\"secret\"}",
                "\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"X-Tenant\",\"value\":\"secret\"},\"passthrough_headers\":[\"x-tenant\"]",
                "\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"Bad Header\",\"value\":\"secret\"}",
                "\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"X-API-Key\",\"value\":42}",
                "\"auth_type\":\"unsupported\",\"auth_config\":{\"value\":\"secret\"}")) {
            String invalid = authBase + authFields + ",\"enabled\":false}";
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), invalid)))
                    .as(authFields)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(creates).hasValue(0);
        }

        for (String invalid : List.of(
                "{\"auth_type\":\"bearer\"}",
                "{\"auth_type\":\"bearer\",\"auth_config\":{\"token\":true}}",
                "{\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"somebody\"}}",
                "{\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"admin:alias\",\"password\":\"secret\"}}",
                "{\"auth_type\":\"basic\",\"auth_config\":{\"username\":\"admin\",\"password\":\"secret\\nextra\"}}",
                "{\"auth_type\":\"api_key\",\"auth_config\":{\"header\":\"X-API-Key\",\"value\":\"secret\"},\"passthrough_headers\":[\"x-api-key\"]}",
                "{\"auth_type\":\"unsupported\",\"auth_config\":{\"value\":\"secret\"}}")) {
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            invalid)))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(updates).hasValue(0);
        }

        // UTF-16 is autodetected by Jackson's raw byte[] parser, but RFC 8259
        // requires UTF-8 for application/json on a network boundary.
        byte[] invalidEncoded = createBody.getBytes(StandardCharsets.UTF_16);
        byte[] invalidUtf8 = createBody.getBytes(StandardCharsets.UTF_8);
        invalidUtf8[2] = (byte) 0xc3; // Broken multibyte sequence in a JSON member name.
        for (byte[] malformed : List.of(invalidEncoded, createBody.getBytes(StandardCharsets.UTF_16LE), invalidUtf8)) {
            GatewayRequest malformedCreate = new GatewayRequest(
                    "POST",
                    "/a2a",
                    null,
                    Map.of("content-type", List.of("application/json")),
                    malformed,
                    new InetSocketAddress("127.0.0.1", 1),
                    Map.of(),
                    Principal.bootstrap());
            GatewayRequest malformedUpdate = new GatewayRequest(
                    "PUT",
                    "/a2a/a1",
                    null,
                    Map.of("content-type", List.of("application/json")),
                    malformed,
                    new InetSocketAddress("127.0.0.1", 1),
                    Map.of("id", "a1"),
                    Principal.bootstrap());
            assertThatThrownBy(() -> api.create(malformedCreate))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A management body must be valid JSON");
            assertThatThrownBy(() -> api.update(malformedUpdate))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A management body must be valid JSON");
            assertThat(creates).hasValue(0);
            assertThat(updates).hasValue(0);
        }

        assertThat(A2AManagementApi.parseManagementBody(
                                "{\"name\":\"one\",\"nested\":{\"items\":[1,2]}}".getBytes(StandardCharsets.UTF_8))
                        .path("nested")
                        .path("items")
                        .size())
                .isEqualTo(2);
        assertThat(api.create(managementRequest(
                                "POST",
                                "/a2a",
                                Map.of(),
                                Map.of("content-type", List.of("application/json; charset=utf-8")),
                                createBody))
                        .status())
                .isEqualTo(201);
        assertThat(creates).hasValue(1);
        assertThat(api.update(managementRequest(
                                "PUT",
                                "/a2a/a1",
                                Map.of("id", "a1"),
                                Map.of("content-type", List.of("application/json")),
                                updateBody))
                        .status())
                .isEqualTo(200);
        assertThat(updates).hasValue(1);

        String validBearerCreate = "{\"name\":\"bearer-agent\","
                + "\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                + "\"auth_type\":\"bearer\",\"auth_config\":{\"token\":\"server-secret\"}}";
        GatewayResponse validBearer = api.create(managementRequest(
                "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), validBearerCreate));
        assertThat(validBearer.status()).isEqualTo(201);
        assertThat(creates).hasValue(2);
        assertThat(new String(validBearer.body(), StandardCharsets.UTF_8)).doesNotContain("server-secret");

        String validApiKeyUpdate = "{\"auth_type\":\"api_key\","
                + "\"auth_config\":{\"header\":\"X-API-Key\",\"value\":\"server-secret\"},"
                + "\"passthrough_headers\":[\"X-Tenant\"]}";
        GatewayResponse validApiKey = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                validApiKeyUpdate));
        assertThat(validApiKey.status()).isEqualTo(200);
        assertThat(updates).hasValue(2);
        assertThat(new String(validApiKey.body(), StandardCharsets.UTF_8)).doesNotContain("server-secret");
        // Same effective auth scheme (including legacy "apikey" alias) preserves
        // a secret when no new auth_config is supplied.
        GatewayResponse retained = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"auth_type\":\"apikey\",\"description\":\"retained\"}"));
        assertThat(retained.status()).isEqualTo(200);
        assertThat(updates).hasValue(3);
        assertThat(records.getFirst().authConfig().path("value").asText()).isEqualTo("server-secret");

        // No explicit config means no credential cross-over to another scheme.
        // Supplying null alone must not implicitly switch off security.
        for (String invalid : List.of(
                "{\"auth_type\":\"bearer\"}",
                "{\"auth_config\":null}",
                "{\"auth_type\":\"none\",\"auth_config\":{\"value\":\"hidden-secret\"}}",
                "{\"auth_type\":\"none\",\"auth_config\":null,\"auth_value\":\"ambiguous\"}")) {
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            invalid)))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(updates).hasValue(3);
            assertThat(records.getFirst().authConfig().path("value").asText()).isEqualTo("server-secret");
        }

        // Explicit auth_type:none erases the encrypted credential from the
        // persisted record. Re-enabling it requires a new credential.
        GatewayResponse cleared = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"auth_type\":\"none\"}"));
        assertThat(cleared.status()).isEqualTo(200);
        assertThat(updates).hasValue(4);
        assertThat(records.getFirst().authConfig()).isNull();
        assertThat(JSON.readTree(cleared.body()).path("auth_configured").asBoolean())
                .isFalse();
        assertThatThrownBy(() -> api.update(managementRequest(
                        "PUT",
                        "/a2a/a1",
                        Map.of("id", "a1"),
                        Map.of("content-type", List.of("application/json")),
                        "{\"auth_type\":\"bearer\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires new auth_config");
        assertThat(updates).hasValue(4);

        GatewayResponse rotated = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"auth_type\":\"bearer\",\"auth_config\":{\"token\":\"new-secret\"}}"));
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(updates).hasValue(5);
        assertThat(records.getFirst().authConfig().path("token").asText()).isEqualTo("new-secret");
        assertThat(new String(rotated.body(), StandardCharsets.UTF_8)).doesNotContain("new-secret");

        for (String invalid : List.of(
                "{\"name\":\"no-auth-secret\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                        + "\"auth_type\":\"none\",\"auth_config\":{\"value\":\"discarded\"}}",
                "{\"name\":\"ambiguous-credentials\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                        + "\"auth_type\":\"bearer\",\"auth_config\":null,\"auth_value\":\"value\"}")) {
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(creates).hasValue(2);
        }

        // Pre-existing records remain readable. Touching a legacy no-auth
        // record cleans up the ignored credential instead of resurrecting it.
        A2AAgentRecord legacy = new A2AAgentRecord(
                "legacy",
                "legacy",
                "http://127.0.0.1:1234/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                JSON.createObjectNode().put("value", "legacy-secret"),
                List.of(),
                2_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        records.add(legacy);
        GatewayResponse legacyUpdated = api.update(managementRequest(
                "PUT",
                "/a2a/legacy",
                Map.of("id", "legacy"),
                Map.of("content-type", List.of("application/json")),
                "{\"description\":\"sanitized\"}"));
        assertThat(legacyUpdated.status()).isEqualTo(200);
        assertThat(updates).hasValue(6);
        assertThat(records.stream()
                        .filter(a -> "legacy".equals(a.id()))
                        .findFirst()
                        .orElseThrow()
                        .authConfig())
                .isNull();

        // ContextForge's is_active alias must behave exactly like enabled on both
        // management mutations. Previously update silently ignored is_active:false.
        String aliasCreate =
                "{\"name\":\"inactive-alias\"," + "\"endpoint_url\":\"http://127.0.0.1:1234/a2a\",\"is_active\":false}";
        GatewayResponse createdInactive = api.create(managementRequest(
                "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), aliasCreate));
        assertThat(createdInactive.status()).isEqualTo(201);
        assertThat(JSON.readTree(createdInactive.body()).path("enabled").asBoolean())
                .isFalse();
        assertThat(JSON.readTree(createdInactive.body()).path("is_active").asBoolean())
                .isFalse();
        assertThat(records.stream()
                        .filter(a -> "inactive-alias".equals(a.name()))
                        .findFirst()
                        .orElseThrow()
                        .enabled())
                .isFalse();

        GatewayResponse disabledViaAlias = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"is_active\":false}"));
        assertThat(disabledViaAlias.status()).isEqualTo(200);
        assertThat(JSON.readTree(disabledViaAlias.body()).path("enabled").asBoolean())
                .isFalse();
        assertThat(records.getFirst().enabled()).isFalse();
        assertThat(records.getFirst().authConfig().path("token").asText()).isEqualTo("new-secret");

        GatewayResponse reenabled = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"enabled\":true,\"is_active\":true}"));
        assertThat(reenabled.status()).isEqualTo(200);
        assertThat(JSON.readTree(reenabled.body()).path("is_active").asBoolean())
                .isTrue();
        assertThat(records.getFirst().enabled()).isTrue();

        int creationsBeforeInvalid = creates.get();
        for (String invalid : List.of(
                "{\"name\":\"alias-conflict\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                        + "\"enabled\":true,\"is_active\":false}",
                "{\"name\":\"alias-null\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\"," + "\"enabled\":null}",
                "{\"name\":\"alias-wrong-type\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                        + "\"is_active\":\"false\"}")) {
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), invalid)))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(creates).hasValue(creationsBeforeInvalid);
        }
        int updatesBeforeInvalid = updates.get();
        for (String invalid : List.of(
                "{\"enabled\":true,\"is_active\":false}",
                "{\"enabled\":false,\"is_active\":true}",
                "{\"is_active\":null}",
                "{\"enabled\":\"false\"}",
                "{\"is_active\":1}")) {
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            invalid)))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(updates).hasValue(updatesBeforeInvalid);
            assertThat(records.getFirst().enabled()).isTrue();
        }

        // Bad protocol versions and invalid passthrough field names must fail
        // at registration/update, not on the first live A2A HTTP dispatch.
        int writesBeforeTransportValidation = updates.get();
        int createsBeforeTransportValidation = creates.get();
        for (String badVersion : List.of(
                "\"1.bad\"",
                "\"vone\"",
                "\"1.0-beta\"",
                "\"1.0.0.0\"",
                "\"1\\r\\nInjected: yes\"",
                "\"2147483648.0\"")) {
            String newRecord = "{\"name\":\"invalid-version\","
                    + "\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                    + "\"protocol_version\":" + badVersion + "}";
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), newRecord)))
                    .as(badVersion)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("protocol_version");
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            "{\"protocol_version\":" + badVersion + "}")))
                    .as(badVersion)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("protocol_version");
            assertThat(creates).hasValue(createsBeforeTransportValidation);
            assertThat(updates).hasValue(writesBeforeTransportValidation);
        }
        for (String badHeaderList : List.of(
                "[\"Bad Header\"]", "[\"X-User:\"]", "[\"X-Name/With-Slash\"]", "[\"X-Custom\\r\\nInjected\"]")) {
            String newRecord = "{\"name\":\"invalid-passthrough\","
                    + "\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                    + "\"passthrough_headers\":" + badHeaderList + "}";
            assertThatThrownBy(() -> api.create(managementRequest(
                            "POST", "/a2a", Map.of(), Map.of("content-type", List.of("application/json")), newRecord)))
                    .as(badHeaderList)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("passthrough header name");
            assertThatThrownBy(() -> api.update(managementRequest(
                            "PUT",
                            "/a2a/a1",
                            Map.of("id", "a1"),
                            Map.of("content-type", List.of("application/json")),
                            "{\"passthrough_headers\":" + badHeaderList + "}")))
                    .as(badHeaderList)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("passthrough header name");
            assertThat(creates).hasValue(createsBeforeTransportValidation);
            assertThat(updates).hasValue(writesBeforeTransportValidation);
        }

        // Support the existing 0.x/1.x dialects and valid HTTP token header names.
        GatewayResponse validLegacyProtocol = api.create(managementRequest(
                "POST",
                "/a2a",
                Map.of(),
                Map.of("content-type", List.of("application/json")),
                "{\"name\":\"protocol-0-3\",\"endpoint_url\":\"http://127.0.0.1:1234/a2a\","
                        + "\"protocol_version\":\"v0.3.0\","
                        + "\"passthrough_headers\":[\"X-Tenant-ID\",\"x_trace\"]}"));
        assertThat(validLegacyProtocol.status()).isEqualTo(201);
        assertThat(JSON.readTree(validLegacyProtocol.body())
                        .path("protocol_version")
                        .asText())
                .isEqualTo("v0.3.0");
        GatewayResponse validModernProtocol = api.update(managementRequest(
                "PUT",
                "/a2a/a1",
                Map.of("id", "a1"),
                Map.of("content-type", List.of("application/json")),
                "{\"protocol_version\":\"1.0.0\"," + "\"passthrough_headers\":[\"X-Request-ID\"]}"));
        assertThat(validModernProtocol.status()).isEqualTo(200);
        assertThat(records.getFirst().protocolVersion()).isEqualTo("1.0.0");
        assertThat(records.getFirst().passthroughHeaders()).containsExactly("X-Request-ID");
    }

    private static GatewayRequest managementRequest(
            String method,
            String path,
            Map<String, String> pathParams,
            Map<String, List<String>> headers,
            String body) {
        return new GatewayRequest(
                method,
                path,
                null,
                headers,
                body.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1),
                pathParams,
                Principal.bootstrap());
    }

    @Test
    void a2aInvocationRoutesRequireOneApplicationJsonContentTypeBeforeDispatch() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            UpstreamTargetPolicy targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            A2AExecutor executor =
                    new A2AExecutor(HttpClient.newHttpClient(), Duration.ofSeconds(2), 64 * 1024, targets);
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            A2AManagementApi api = new A2AManagementApi(fixedStore(agent), null, null, null, executor, targets);

            List<Map<String, List<String>>> invalidHeaders = List.of(
                    Map.of(),
                    Map.of("content-type", List.of("text/plain")),
                    Map.of("content-type", List.of("application/jsonp")),
                    Map.of("content-type", List.of("application/json, text/plain")),
                    Map.of("content-type", List.of("application/json\r\n")),
                    Map.of("content-type", List.of("\rapplication/json")),
                    Map.of("content-type", List.of("application/json\0")),
                    Map.of("content-type", List.of("application/json; charset=utf-8, text/plain")),
                    Map.of("content-type", List.of("application/json; profile=\"unfinished")),
                    Map.of("content-type", List.of("application/json; charset=")),
                    Map.of("content-type", List.of("application/json", "text/plain")));
            for (Map<String, List<String>> headers : invalidHeaders) {
                GatewayResponse invoke = api.invoke(routeRequest("invoke", headers, "{\"parameters\":{}}"));
                assertThat(invoke.status()).isEqualTo(415);
                assertThat(JSON.readTree(invoke.body()).path("detail").asText())
                        .isEqualTo("Content-Type must be application/json");

                GatewayResponse jsonrpc = api.jsonrpc(
                        routeRequest("jsonrpc", headers, "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7}"));
                JsonNode error = JSON.readTree(jsonrpc.body());
                assertThat(jsonrpc.status()).isEqualTo(415);
                assertThat(error.path("error").path("code").asInt()).isEqualTo(-32600);
                assertThat(error.get("id").isNull()).isTrue();
                assertThat(calls).hasValue(0);
            }

            // The public direct JSON-RPC endpoint reports malformed UTF-8 as
            // JSON-RPC -32700/HTTP 400; the simplified invoke reports input error.
            byte[] invalidBody =
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7}".getBytes(StandardCharsets.UTF_16);
            GatewayRequest invalidRpc = new GatewayRequest(
                    "POST",
                    "/a2a/planner/jsonrpc",
                    null,
                    Map.of("content-type", List.of("application/json")),
                    invalidBody,
                    new InetSocketAddress("127.0.0.1", 1),
                    Map.of("name", "planner"),
                    Principal.bootstrap());
            GatewayRequest invalidInvoke = new GatewayRequest(
                    "POST",
                    "/a2a/planner/invoke",
                    null,
                    Map.of("content-type", List.of("application/json")),
                    invalidBody,
                    new InetSocketAddress("127.0.0.1", 1),
                    Map.of("name", "planner"),
                    Principal.bootstrap());
            GatewayResponse parseError = api.jsonrpc(invalidRpc);
            assertThat(parseError.status()).isEqualTo(400);
            assertThat(JSON.readTree(parseError.body())
                            .path("error")
                            .path("code")
                            .asInt())
                    .isEqualTo(-32700);
            assertThat(JSON.readTree(parseError.body()).path("id").isNull()).isTrue();
            assertThatThrownBy(() -> api.invoke(invalidInvoke))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A2A invoke body must be valid JSON");
            assertThat(calls).hasValue(0);

            Map<String, List<String>> validHeaders =
                    Map.of("Content-Type", List.of("application/json; charset=utf-8; profile=\"urn:example,alpha\""));
            assertThat(api.invoke(routeRequest("invoke", validHeaders, "{\"parameters\":{}}"))
                            .status())
                    .isEqualTo(200);
            assertThat(calls).hasValue(1);
            assertThat(api.jsonrpc(routeRequest(
                                    "jsonrpc",
                                    validHeaders,
                                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7}"))
                            .status())
                    .isEqualTo(200);
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    private static GatewayRequest routeRequest(String route, Map<String, List<String>> headers, String body) {
        return new GatewayRequest(
                "POST",
                "/a2a/planner/" + route,
                null,
                headers,
                body.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1),
                Map.of("name", "planner"),
                Principal.bootstrap());
    }

    private static A2AAgentStore fixedStore(A2AAgentRecord agent) {
        return new A2AAgentStore() {
            @Override
            public List<A2AAgentRecord> list(boolean includeInactive) {
                return List.of(agent);
            }

            @Override
            public java.util.Optional<A2AAgentRecord> get(String id) {
                return agent.id().equals(id) ? java.util.Optional.of(agent) : java.util.Optional.empty();
            }

            @Override
            public java.util.Optional<A2AAgentRecord> findByName(String name) {
                return agent.name().equals(name) ? java.util.Optional.of(agent) : java.util.Optional.empty();
            }

            @Override
            public A2AAgentRecord create(A2AAgentRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public A2AAgentRecord update(A2AAgentRecord value, long expectedVersion) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }
        };
    }

    @Test
    void strictInboundA2AJsonRejectsAmbiguousAndTrailingDocumentsBeforeDispatch() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest direct =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            GatewayRequest simplified =
                    new GatewayRequest("POST", "/a2a/planner/invoke", null, Map.of(), new byte[0], null);

            for (String invalid : List.of(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"method\":\"GetTask\",\"id\":7}",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":\"one\",\"id\":\"two\"}",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"params\":{\"x\":1,\"x\":2},\"id\":7}",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7} {}",
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7} garbage",
                    "   ")) {
                assertThatThrownBy(() -> executor.invokeJsonRpc(
                                agent,
                                A2AManagementApi.parseJsonRpcBody(invalid.getBytes(StandardCharsets.UTF_8)),
                                direct))
                        .as(invalid)
                        .isInstanceOf(IOException.class);
                assertThat(calls).hasValue(0);
            }

            for (String invalid : List.of(
                    "{\"method\":\"SendMessage\",\"method\":\"GetTask\",\"parameters\":{}}",
                    "{\"method\":\"SendMessage\",\"parameters\":{\"x\":1,\"x\":2}}",
                    "{\"method\":\"SendMessage\",\"parameters\":{}} []",
                    "{\"method\":\"SendMessage\",\"parameters\":{}} trailing",
                    "  ")) {
                assertThatThrownBy(() -> executor.invokeEnvelope(
                                agent,
                                A2AManagementApi.parseInvokeBody(invalid.getBytes(StandardCharsets.UTF_8)),
                                simplified))
                        .as(invalid)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A2A invoke body must be valid JSON");
                assertThat(calls).hasValue(0);
            }

            byte[] rpcUtf16 =
                    "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7}".getBytes(StandardCharsets.UTF_16);
            byte[] envelopeUtf16Le = "{\"parameters\":{\"query\":\"hello\"}}".getBytes(StandardCharsets.UTF_16LE);
            byte[] malformedUtf8 = "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":\"broken\"}"
                    .getBytes(StandardCharsets.UTF_8);
            int broken = new String(malformedUtf8, StandardCharsets.UTF_8).indexOf("broken");
            malformedUtf8[broken] = (byte) 0xc3;
            for (byte[] invalid : List.of(rpcUtf16, envelopeUtf16Le, malformedUtf8)) {
                assertThatThrownBy(() -> A2AManagementApi.parseJsonRpcBody(invalid))
                        .isInstanceOf(IOException.class);
                assertThatThrownBy(() -> A2AManagementApi.parseInvokeBody(invalid))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A2A invoke body must be valid JSON");
                assertThatThrownBy(() -> A2AManagementApi.parseManagementBody(invalid))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A2A management body must be valid JSON");
                assertThat(calls).hasValue(0);
            }
            JsonNode multilingual =
                    A2AManagementApi.parseJsonRpcBody(("{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":7,"
                                    + "\"params\":{\"query\":\"日本語 / 中文 / 한국어\"}}")
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(multilingual.path("params").path("query").asText()).isEqualTo("日本語 / 中文 / 한국어");

            JsonNode validRpc =
                    A2AManagementApi.parseJsonRpcBody(" \n{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":42}\n "
                            .getBytes(StandardCharsets.UTF_8));
            assertThat(validRpc.path("id").asInt()).isEqualTo(42);
            assertThat(executor.invokeJsonRpc(agent, validRpc, direct).status()).isEqualTo(200);
            assertThat(calls).hasValue(1);

            JsonNode validInvoke = A2AManagementApi.parseInvokeBody(
                    "{\"parameters\":{\"query\":\"hello\"}}".getBytes(StandardCharsets.UTF_8));
            assertThat(executor.invokeEnvelope(agent, validInvoke, simplified).status())
                    .isEqualTo(200);
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void envelopeRejectsNonStringMethodBeforeDispatchAndPreservesVersionedDefaults() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<JsonNode> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                received.set(JSON.readTree(exchange.getRequestBody()));
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(2),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/invoke", null, Map.of(), new byte[0], null);
            ObjectNode envelope = JSON.createObjectNode();
            envelope.set("parameters", JSON.createObjectNode().put("query", "hello"));
            for (JsonNode invalid : List.of(
                    JSON.createObjectNode(),
                    JSON.createArrayNode(),
                    JSON.getNodeFactory().numberNode(42),
                    JSON.getNodeFactory().booleanNode(true))) {
                envelope.set("method", invalid);
                A2AAgentRecord agent = new A2AAgentRecord(
                        "a1",
                        "planner",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "none",
                        null,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                assertThatThrownBy(() -> executor.invokeEnvelope(agent, envelope, incoming))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("A2A envelope method must be a string");
                assertThat(calls).hasValue(0);
            }
            for (String version : List.of("0.2", "1.0")) {
                A2AAgentRecord agent = new A2AAgentRecord(
                        "a1",
                        "planner",
                        "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                        "jsonrpc",
                        version,
                        null,
                        List.of(),
                        "none",
                        null,
                        List.of(),
                        2_000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        0);
                envelope.remove("method");
                assertThat(executor.invokeEnvelope(agent, envelope, incoming).status())
                        .isEqualTo(200);
                assertThat(received.get().path("method").asText())
                        .isEqualTo("0.2".equals(version) ? "message/send" : "SendMessage");
                assertThat(received.get().path("params").path("query").asText()).isEqualTo("hello");
            }
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void malformedJsonRpcErrorRequestIdsAreNeverReflectedToClients() throws Exception {
        for (JsonNode invalid : List.of(
                JSON.createObjectNode(),
                JSON.createArrayNode(),
                JSON.getNodeFactory().booleanNode(true),
                JSON.getNodeFactory().booleanNode(false))) {
            GatewayResponse response = A2AManagementApi.jsonRpcError(400, -32600, "Invalid Request", invalid);
            JsonNode body = JSON.readTree(response.body());
            assertThat(response.status()).isEqualTo(400);
            assertThat(body.path("jsonrpc").asText()).isEqualTo("2.0");
            assertThat(body.path("error").path("code").asInt()).isEqualTo(-32600);
            assertThat(body.get("id").isNull()).isTrue();
        }
        for (JsonNode valid : List.of(
                JSON.getNodeFactory().textNode("request"), JSON.getNodeFactory().numberNode(19), JSON.nullNode())) {
            JsonNode body = JSON.readTree(A2AManagementApi.jsonRpcError(400, -32600, "Invalid Request", valid)
                    .body());
            assertThat(body.get("id")).isEqualTo(valid);
        }
    }

    @Test
    void a2aResponseBodyMustFinishWithinConfiguredDeadlineAfterHeadersArrive() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            byte[] response =
                    "{\"jsonrpc\":\"2.0\",\"result\":{\"ok\":true},\"id\":1}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
                exchange.getResponseBody().write(response);
            } catch (Exception ignored) {
                // The deadline should cancel an outstanding body subscription.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    250L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            ObjectNode request = JSON.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("method", "GetExtendedAgentCard");
            request.put("id", 1);

            long started = System.nanoTime();
            assertThatThrownBy(() -> executor.invokeJsonRpc(agent, request, incoming))
                    .isInstanceOf(HttpTimeoutException.class);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .isLessThan(1_000L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oversizedResponseFailsClosed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                byte[] response = "x".repeat(2048).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(5),
                    1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            GatewayRequest incoming =
                    new GatewayRequest("POST", "/a2a/planner/jsonrpc", null, Map.of(), new byte[0], null);
            ObjectNode request = JSON.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("method", "GetExtendedAgentCard");
            request.put("id", 1);

            assertThatThrownBy(() -> executor.invokeJsonRpc(agent, request, incoming))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("CLEVER_UPSTREAM_MAX_RESPONSE_BYTES");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tracingReplacesPassthroughTraceparentWithAChildSpan() throws Exception {
        AtomicReference<String> traceparent = new AtomicReference<>();
        AtomicReference<String> tracestate = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/a2a", exchange -> {
            try {
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                tracestate.set(exchange.getRequestHeaders().getFirst("tracestate"));
                byte[] response =
                        "{\"jsonrpc\":\"2.0\",\"result\":{\"ok\":true},\"id\":1}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            List<SpanData> spans = new ArrayList<>();
            TelemetryTracer tracer = new TelemetryTracer(true, 1.0, spans::add);
            A2AExecutor executor = new A2AExecutor(
                    HttpClient.newHttpClient(),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                    PlatformRuntimeMetrics.disabled(),
                    tracer);
            A2AAgentRecord agent = new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of("traceparent", "tracestate"),
                    "none",
                    null,
                    List.of(),
                    2_000L,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            String incomingTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
            GatewayRequest incoming = new GatewayRequest(
                    "POST",
                    "/a2a/planner/jsonrpc",
                    null,
                    Map.of("traceparent", List.of(incomingTraceparent), "tracestate", List.of("vendor=value")),
                    new byte[0],
                    null);
            ObjectNode request = JSON.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("method", "GetExtendedAgentCard");
            request.put("id", 1);

            try (TelemetryTracer.SpanScope ignored = tracer.startServerSpan(incoming, "POST", "/a2a/{name}/jsonrpc")) {
                assertThat(executor.invokeJsonRpc(agent, request, incoming).status())
                        .isEqualTo(200);
            }

            assertThat(traceparent.get())
                    .startsWith("00-4bf92f3577b34da6a3ce929d0e0e4736-")
                    .endsWith("-01");
            assertThat(traceparent.get()).isNotEqualTo(incomingTraceparent);
            assertThat(tracestate.get()).isEqualTo("vendor=value");
            assertThat(spans).hasSize(2);
        } finally {
            server.stop(0);
        }
    }
}
