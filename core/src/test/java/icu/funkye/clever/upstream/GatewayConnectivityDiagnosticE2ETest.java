package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayDiagnosticService;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayConnectivityDiagnosticE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void getUsesMcpSafeAcceptAndParsesJsonResponse() throws Exception {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> accept = new AtomicReference<>();
        try (TestServer server = new TestServer(exchange -> {
            method.set(exchange.getRequestMethod());
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            respondJson(exchange, 200, "{\"ok\":true}");
        })) {
            GatewayDiagnosticService.ConnectivityResult result = service(client(Set.of("127.0.0.1")))
                    .testConnectivity(openGateway(server.url()), null, "GET", null, Map.of());

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body().path("ok").asBoolean()).isTrue();
            assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
            assertThat(method.get()).isEqualTo("GET");
            assertThat(accept.get()).isEqualTo("text/event-stream");
        }
    }

    @Test
    void callerCanOverrideAcceptButCannotOverrideHost() throws Exception {
        AtomicReference<String> accept = new AtomicReference<>();
        AtomicReference<String> host = new AtomicReference<>();
        try (TestServer server = new TestServer(exchange -> {
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            host.set(exchange.getRequestHeaders().getFirst("Host"));
            respondJson(exchange, 200, "{\"ok\":true}");
        })) {
            GatewayDiagnosticService.ConnectivityResult result = service(client(Set.of("127.0.0.1")))
                    .testConnectivity(
                            openGateway(server.url()),
                            null,
                            "GET",
                            null,
                            Map.of("Accept", "application/custom", "Host", "evil.example"));

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(accept.get()).isEqualTo("application/custom");
            assertThat(host.get()).startsWith("127.0.0.1:");
            assertThat(host.get()).doesNotContain("evil.example");
        }
    }

    @Test
    void postForwardsJsonBodyAndPassesThroughUpstreamStatus() throws Exception {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> accept = new AtomicReference<>();
        AtomicReference<String> custom = new AtomicReference<>();
        AtomicReference<JsonNode> body = new AtomicReference<>();
        try (TestServer server = new TestServer(exchange -> {
            method.set(exchange.getRequestMethod());
            accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            custom.set(exchange.getRequestHeaders().getFirst("X-Custom-Header"));
            body.set(JSON.readTree(exchange.getRequestBody()));
            respondJson(exchange, 404, "{\"error\":\"not found\"}");
        })) {
            ObjectNode requestBody = JSON.createObjectNode().put("key", "value");
            GatewayDiagnosticService.ConnectivityResult result = service(client(Set.of("127.0.0.1")))
                    .testConnectivity(
                            openGateway(server.url()), null, "POST", requestBody, Map.of("X-Custom-Header", "value"));

            assertThat(result.statusCode()).isEqualTo(404);
            assertThat(result.body().path("error").asText()).isEqualTo("not found");
            assertThat(method.get()).isEqualTo("POST");
            assertThat(accept.get()).isEqualTo("application/json, text/event-stream");
            assertThat(custom.get()).isEqualTo("value");
            assertThat(body.get().path("key").asText()).isEqualTo("value");
        }
    }

    @Test
    void nonJsonResponseIsWrappedAsDetails() throws Exception {
        try (TestServer server = new TestServer(exchange -> respondText(exchange, 200, "plain text response"))) {
            GatewayDiagnosticService.ConnectivityResult result = service(client(Set.of("127.0.0.1")))
                    .testConnectivity(openGateway(server.url()), null, "GET", null, Map.of());

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body().path("details").asText()).isEqualTo("plain text response");
        }
    }

    @Test
    void targetPolicyRejectionMapsTo400WithoutDialingTarget() {
        GatewayDiagnosticService.ConnectivityResult result = service(client(Set.of()))
                .testConnectivity(openGateway("http://127.0.0.1:1/mcp"), null, "GET", null, Map.of());

        assertThat(result.statusCode()).isEqualTo(400);
        assertThat(result.body().path("error").asText()).contains("not allowed");
    }

    @Test
    void perUserCredentialIsResolvedButCallerIdentityIsNotPropagated() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> userHeader = new AtomicReference<>();
        try (TestServer server = new TestServer(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            userHeader.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Id"));
            respondJson(exchange, 200, "{\"ok\":true}");
        })) {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
            AtomicReference<Principal> credentialPrincipal = new AtomicReference<>();
            PerUserCredentialProvider perUser = (gateway, principal) -> {
                credentialPrincipal.set(principal);
                return Map.of("Authorization", "Bearer per-user-secret");
            };
            McpUpstreamClient upstream = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(2),
                    1024 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    perUser,
                    new IdentityPropagationSettings(true, IdentityPropagationCodec.HeaderMode.BOTH));
            GatewayDiagnosticService diagnostics = new GatewayDiagnosticService(upstream);
            GatewayRecord gateway = new GatewayRecord(
                    "g1",
                    "probe",
                    server.url(),
                    "STREAMABLEHTTP",
                    GatewayCredentialResolver.STATIC_BEARER,
                    null,
                    true,
                    Visibility.TEAM,
                    "finance",
                    null,
                    Map.of("Authorization", "Bearer stored-fallback"),
                    List.of(),
                    1,
                    1,
                    0,
                    0,
                    0,
                    0);
            Principal principal = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("gateways.read"),
                    Map.of(),
                    Set.of("finance"),
                    false,
                    new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                    new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));
            GatewayRequest inbound = new GatewayRequest(
                            "POST", "/v1/mcp-servers/test", null, Map.of(), new byte[0], null)
                    .withPrincipal(principal);

            GatewayDiagnosticService.ConnectivityResult result =
                    diagnostics.testConnectivity(gateway, inbound, "GET", null, Map.of());

            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(credentialPrincipal.get()).isNotNull();
            assertThat(credentialPrincipal.get().subject()).isEqualTo("user-1");
            assertThat(credentialPrincipal.get().teams()).containsExactly("finance");
            assertThat(credentialPrincipal.get().userIdentity()).isNull();
            assertThat(credentialPrincipal.get().workloadIdentity()).isNull();
            assertThat(authorization.get()).isEqualTo("Bearer per-user-secret");
            assertThat(userHeader.get()).isNull();
        }
    }

    private static GatewayDiagnosticService service(McpUpstreamClient client) {
        return new GatewayDiagnosticService(client);
    }

    private static McpUpstreamClient client(Set<String> allowedPrivateHosts) {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(allowedPrivateHosts, false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, policy, oauth);
    }

    private static GatewayRecord openGateway(String url) {
        return new GatewayRecord(
                "probe-gateway",
                "probe",
                url,
                "STREAMABLEHTTP",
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
                0,
                0,
                0,
                0);
    }

    private static void respondJson(HttpExchange exchange, int status, String payload) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        respond(exchange, status, payload);
    }

    private static void respondText(HttpExchange exchange, int status, String payload) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        respond(exchange, status, payload);
    }

    private static void respond(HttpExchange exchange, int status, String payload) throws Exception {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws Exception;
    }

    private static final class TestServer implements AutoCloseable {
        private final HttpServer server;

        TestServer(Handler handler) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    handler.handle(exchange);
                } catch (Exception failure) {
                    try {
                        exchange.sendResponseHeaders(500, -1);
                    } catch (Exception ignored) {
                    }
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
