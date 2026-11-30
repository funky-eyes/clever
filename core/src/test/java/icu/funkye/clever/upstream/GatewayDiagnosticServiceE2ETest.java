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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayDiagnosticServiceE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void modernDiscoveryReturnsContextForgeShapedCapabilitiesAndCounts() throws Exception {
        try (ProbeServer server = ProbeServer.modern()) {
            GatewayDiagnosticService.HandshakeResult result =
                    service().testHandshake(gateway(server.url()), null, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.negotiationPath()).isEqualTo("server_discover");
            assertThat(result.protocolVersion()).isEqualTo("2026-07-28");
            assertThat(result.serverName()).isEqualTo("modern-server");
            assertThat(result.serverVersion()).isEqualTo("1.2.3");
            assertThat(result.componentCounts()).containsEntry("tools", 2).containsEntry("resources", 1);
            assertThat(result.componentCounts()).doesNotContainKey("prompts");
            assertThat(result.countsPartial()).isTrue();
            assertThat(result.credentialSource()).isEqualTo("none");
            assertThat(result.failureClass()).isNull();
            assertThat(result.rawPreview()).contains("supportedVersions");
            assertThat(server.protocols()).containsOnly("2026-07-28");
        }
    }

    @Test
    void methodNotFoundFallsBackToLegacyInitializeWithoutRelaxingProductionProtocol() throws Exception {
        try (ProbeServer server = ProbeServer.legacy()) {
            GatewayDiagnosticService.HandshakeResult result =
                    service().testHandshake(gateway(server.url()), null, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.negotiationPath()).isEqualTo("initialize");
            assertThat(result.protocolVersion()).isEqualTo("2025-11-25");
            assertThat(result.serverName()).isEqualTo("legacy-server");
            assertThat(result.serverVersion()).isEqualTo("2.0.0");
            assertThat(server.methods()).containsExactly("server/discover", "initialize");
            assertThat(server.protocols()).containsExactly("2026-07-28", "2025-11-25");
            assertThat(server.initializeParamsValid()).isTrue();
        }
    }

    @Test
    void rejectedCredentialsAreClassifiedAsAuthAndDoNotFallback() throws Exception {
        try (ProbeServer server = ProbeServer.unauthorized()) {
            GatewayDiagnosticService.HandshakeResult result =
                    service().testHandshake(gateway(server.url()), null, Map.of("Authorization", "Bearer rejected"));

            assertThat(result.success()).isFalse();
            assertThat(result.failureClass()).isEqualTo("auth");
            assertThat(result.credentialSource()).isEqualTo("form");
            assertThat(result.error()).contains("rejected the credentials");
            assertThat(server.methods()).containsExactly("server/discover");
            assertThat(server.authorization()).isEqualTo("Bearer rejected");
        }
    }

    @Test
    void diagnosticUsesCallerSubjectForPerUserCredentialWithoutPropagatingCallerIdentity() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> userHeader = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                userHeader.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Id"));
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                requestBody.set(request);
                ObjectNode result = JSON.createObjectNode();
                result.put("resultType", "complete");
                result.putArray("supportedVersions").add("2026-07-28");
                result.putObject("capabilities");
                ObjectNode envelope = JSON.createObjectNode();
                envelope.put("jsonrpc", "2.0");
                envelope.set("id", request.get("id"));
                envelope.set("result", result);
                byte[] payload = JSON.writeValueAsBytes(envelope);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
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
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                    "STREAMABLEHTTP",
                    GatewayCredentialResolver.STATIC_BEARER,
                    null,
                    true,
                    Visibility.TEAM,
                    "finance",
                    null,
                    Map.of(),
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
                            "POST", "/v1/mcp-servers/test-handshake", null, Map.of(), new byte[0], null)
                    .withPrincipal(principal);

            GatewayDiagnosticService.HandshakeResult result = diagnostics.testHandshake(gateway, inbound, Map.of());

            assertThat(result.success()).isTrue();
            assertThat(result.credentialSource()).isEqualTo("stored");
            assertThat(credentialPrincipal.get()).isNotNull();
            assertThat(credentialPrincipal.get().subject()).isEqualTo("user-1");
            assertThat(credentialPrincipal.get().teams()).containsExactly("finance");
            assertThat(credentialPrincipal.get().userIdentity()).isNull();
            assertThat(credentialPrincipal.get().workloadIdentity()).isNull();
            assertThat(authorization.get()).isEqualTo("Bearer per-user-secret");
            assertThat(userHeader.get()).isNull();
            assertThat(requestBody.get().path("params").path("_meta").has(IdentityPropagationCodec.META_KEY))
                    .isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static GatewayDiagnosticService service() {
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, 0, policy);
        return new GatewayDiagnosticService(new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1024 * 1024, policy, oauth));
    }

    private static GatewayRecord gateway(String url) {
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

    private static final class ProbeServer implements AutoCloseable {
        private enum Mode {
            MODERN,
            LEGACY,
            UNAUTHORIZED
        }

        private final HttpServer server;
        private final Mode mode;
        private final List<String> methods = new ArrayList<>();
        private final List<String> protocols = new ArrayList<>();
        private final AtomicBoolean initializeParamsValid = new AtomicBoolean();
        private final AtomicReference<String> authorization = new AtomicReference<>();

        private ProbeServer(Mode mode) throws Exception {
            this.mode = mode;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", this::handle);
            server.start();
        }

        static ProbeServer modern() throws Exception {
            return new ProbeServer(Mode.MODERN);
        }

        static ProbeServer legacy() throws Exception {
            return new ProbeServer(Mode.LEGACY);
        }

        static ProbeServer unauthorized() throws Exception {
            return new ProbeServer(Mode.UNAUTHORIZED);
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        List<String> methods() {
            return List.copyOf(methods);
        }

        List<String> protocols() {
            return List.copyOf(protocols);
        }

        boolean initializeParamsValid() {
            return initializeParamsValid.get();
        }

        String authorization() {
            return authorization.get();
        }

        private void handle(HttpExchange exchange) {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                methods.add(method);
                protocols.add(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));

                if (mode == Mode.UNAUTHORIZED) {
                    byte[] payload = "unauthorized".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/plain");
                    exchange.sendResponseHeaders(401, payload.length);
                    exchange.getResponseBody().write(payload);
                    return;
                }

                ObjectNode envelope = JSON.createObjectNode();
                envelope.put("jsonrpc", "2.0");
                envelope.set("id", request.get("id"));
                if (mode == Mode.LEGACY && "server/discover".equals(method)) {
                    ObjectNode error = envelope.putObject("error");
                    error.put("code", -32601);
                    error.put("message", "Method not found");
                } else {
                    envelope.set("result", result(method, request.path("params")));
                }
                byte[] payload = JSON.writeValueAsBytes(envelope);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (Exception failure) {
                try {
                    exchange.sendResponseHeaders(500, -1);
                } catch (Exception ignored) {
                }
            } finally {
                exchange.close();
            }
        }

        private ObjectNode result(String method, JsonNode params) {
            ObjectNode result = JSON.createObjectNode();
            if ("server/discover".equals(method)) {
                result.put("resultType", "complete");
                result.putArray("supportedVersions").add("2026-07-28");
                ObjectNode caps = result.putObject("capabilities");
                caps.putObject("tools");
                caps.putObject("resources");
                ObjectNode meta = result.putObject("_meta");
                ObjectNode info = meta.putObject("io.modelcontextprotocol/serverInfo");
                info.put("name", "modern-server");
                info.put("version", "1.2.3");
                return result;
            }
            if ("tools/list".equals(method)) {
                result.putArray("tools")
                        .addObject()
                        .put("name", "a")
                        .putObject("inputSchema")
                        .put("type", "object");
                result.withArray("tools")
                        .addObject()
                        .put("name", "b")
                        .putObject("inputSchema")
                        .put("type", "object");
                result.put("nextCursor", "next-page");
                return result;
            }
            if ("resources/list".equals(method)) {
                result.putArray("resources").addObject().put("uri", "demo://one");
                return result;
            }
            if ("initialize".equals(method)) {
                initializeParamsValid.set("2025-11-25"
                                .equals(params.path("protocolVersion").asText())
                        && params.path("capabilities").isObject()
                        && "clever"
                                .equals(params.path("clientInfo").path("name").asText()));
                result.put("protocolVersion", "2025-11-25");
                result.putObject("capabilities").putObject("tools");
                ObjectNode info = result.putObject("serverInfo");
                info.put("name", "legacy-server");
                info.put("version", "2.0.0");
                return result;
            }
            throw new IllegalArgumentException("Unexpected method " + method);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
