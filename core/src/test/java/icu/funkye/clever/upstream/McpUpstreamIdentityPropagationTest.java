package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityPropagationCodec;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class McpUpstreamIdentityPropagationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void rebuildsDualIdentityFromPrincipalAndRejectsCallerOrStaticSpoofing() throws Exception {
        AtomicReference<String> userId = new AtomicReference<>();
        AtomicReference<String> workloadId = new AtomicReference<>();
        AtomicReference<String> forwardedEmail = new AtomicReference<>();
        AtomicReference<String> forwardedTeam = new AtomicReference<>();
        AtomicReference<String> workloadAuthorization = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            userId.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Id"));
            workloadId.set(exchange.getRequestHeaders().getFirst("X-Clever-Workload-Id"));
            forwardedEmail.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Email"));
            forwardedTeam.set(exchange.getRequestHeaders().getFirst("X-Forwarded-User-Team-Id"));
            workloadAuthorization.set(exchange.getRequestHeaders().getFirst("Clever-Workload-Authorization"));
            JsonNode inbound = JSON.readTree(exchange.getRequestBody());
            requestBody.set(inbound);
            respond(exchange, inbound);
        });
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    new IdentityPropagationSettings(true, IdentityPropagationCodec.HeaderMode.BOTH));
            GatewayRecord gateway = gateway(
                    server,
                    Map.of(
                            "X-Clever-User-Id", "static-attacker",
                            "X-Forwarded-User-Email", "static-attacker@example.com"));
            Principal principal = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("tools.execute"),
                    Map.of(),
                    Set.of("finance"),
                    false,
                    new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                    new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));
            ObjectNode params = JSON.createObjectNode();
            params.putObject("_meta")
                    .putObject(IdentityPropagationCodec.META_KEY)
                    .put("spoofed", true)
                    .putObject("user")
                    .put("id", "attacker");
            GatewayRequest request = new GatewayRequest(
                            "POST",
                            "/mcp",
                            null,
                            Map.of(
                                    "x-clever-user-id", List.of("header-attacker"),
                                    "x-forwarded-user-email", List.of("header-attacker@example.com"),
                                    "clever-workload-authorization", List.of("Bearer attacker")),
                            new byte[0],
                            null)
                    .withPrincipal(principal);

            assertThat(client.invoke(gateway, "tools/call", "finance_report", params, request, "finance"))
                    .isNotNull();

            assertThat(userId.get()).isEqualTo("user-1");
            assertThat(workloadId.get()).isEqualTo("agent-1");
            assertThat(forwardedEmail.get()).isEqualTo("alice@example.com");
            assertThat(forwardedTeam.get()).isEqualTo("finance");
            assertThat(workloadAuthorization.get()).isNull();
            JsonNode identity = requestBody.get().path("params").path("_meta").path(IdentityPropagationCodec.META_KEY);
            assertThat(identity.path("user").path("id").asText()).isEqualTo("user-1");
            assertThat(identity.path("workload").path("id").asText()).isEqualTo("agent-1");
            assertThat(identity.path("delegated").asBoolean()).isTrue();
            assertThat(identity.path("teamId").asText()).isEqualTo("finance");
            assertThat(identity.has("spoofed")).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayRemovalCannotDetachSignatureFromEmittedIdentityEnvelope() throws Exception {
        AtomicReference<String> userId = new AtomicReference<>();
        AtomicReference<String> email = new AtomicReference<>();
        AtomicReference<String> timestamp = new AtomicReference<>();
        AtomicReference<String> signature = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            userId.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Id"));
            email.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Email"));
            timestamp.set(exchange.getRequestHeaders().getFirst(IdentityPropagationSigner.TIMESTAMP_HEADER));
            signature.set(exchange.getRequestHeaders().getFirst(IdentityPropagationSigner.SIGNATURE_HEADER));
            JsonNode inbound = JSON.readTree(exchange.getRequestBody());
            respond(exchange, inbound);
        });
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    PerUserCredentialProvider.disabled(),
                    new IdentityPropagationSettings(true, IdentityPropagationCodec.HeaderMode.CLEVER),
                    IdentityPropagationSigner.configured("0123456789abcdef0123456789abcdef", Set.of("127.0.0.1")));
            Principal principal = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("tools.execute"),
                    Map.of(),
                    Set.of("finance"),
                    false,
                    new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                    new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));
            GatewayRequest request =
                    new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);
            GatewayRecord gateway = gateway(
                    server, Map.of(), List.of(IdentityPropagationSigner.SIGNATURE_HEADER, "X-Clever-User-Email"));

            assertThat(client.invoke(gateway, "tools/list", null, JSON.createObjectNode(), request, "finance"))
                    .isNotNull();

            assertThat(userId.get()).isEqualTo("user-1");
            assertThat(email.get()).isNull();
            assertThat(timestamp.get()).isNotBlank();
            assertThat(signature.get()).startsWith("v1=");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void secureDefaultStripsReservedMetaAndEmitsNoIdentityHeaders() throws Exception {
        AtomicReference<String> userId = new AtomicReference<>();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            userId.set(exchange.getRequestHeaders().getFirst("X-Clever-User-Id"));
            JsonNode inbound = JSON.readTree(exchange.getRequestBody());
            requestBody.set(inbound);
            respond(exchange, inbound);
        });
        try {
            HttpClient http = HttpClient.newHttpClient();
            UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                    ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
            McpUpstreamClient client = new McpUpstreamClient(
                    ApacheHttpTestClients.bounded(http),
                    Duration.ofSeconds(5),
                    64 * 1024,
                    policy,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled());
            ObjectNode params = JSON.createObjectNode();
            params.putObject("_meta")
                    .putObject(IdentityPropagationCodec.META_KEY)
                    .putObject("user")
                    .put("id", "attacker");
            Principal principal = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of(),
                    Map.of(),
                    Set.of("finance"),
                    false,
                    new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                    null);
            GatewayRequest request =
                    new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null).withPrincipal(principal);

            assertThat(client.invoke(gateway(server, Map.of()), "tools/list", null, params, request, "finance"))
                    .isNotNull();

            assertThat(userId.get()).isNull();
            assertThat(requestBody.get().path("params").path("_meta").has(IdentityPropagationCodec.META_KEY))
                    .isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer server(ExchangeHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                handler.handle(exchange);
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static GatewayRecord gateway(HttpServer server, Map<String, String> addHeaders) {
        return gateway(server, addHeaders, List.of());
    }

    private static GatewayRecord gateway(
            HttpServer server, Map<String, String> addHeaders, List<String> removeHeaders) {
        return new GatewayRecord(
                "g1",
                "gateway",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.TEAM,
                "finance",
                null,
                addHeaders,
                removeHeaders,
                1,
                1,
                1,
                0,
                0,
                0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, JsonNode request) throws IOException {
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        switch (request.path("method").asText()) {
            case "tools/list" -> {
                result.put("ttlMs", 0);
                result.put("cacheScope", "private");
                result.putArray("tools");
            }
            case "tools/call" -> result.putArray("content");
            default -> throw new IllegalArgumentException("unexpected test method");
        }
        ObjectNode envelope = JSON.createObjectNode().put("jsonrpc", "2.0");
        envelope.set("id", request.get("id"));
        envelope.set("result", result);
        byte[] response = JSON.writeValueAsBytes(envelope);
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
    }

    @FunctionalInterface
    private interface ExchangeHandler {
        void handle(com.sun.net.httpserver.HttpExchange exchange) throws IOException;
    }
}
