package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpUpstreamGovernanceOutcomeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void http200MalformedMcpResponseCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(store, request -> "{\"not\":\"json-rpc\"}")) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("invalid JSON-RPC envelope");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedCacheHintsCountAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\",\"tools\":[],\"ttlMs\":-1,\"cacheScope\":\"private\"}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("cacheable MCP result");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedTaskResultCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\",\"taskId\":\"task-1\","
                                + "\"status\":\"working\",\"createdAt\":\"2026-09-20T00:00:00Z\","
                                + "\"ttlMs\":60000}"))) {
            JsonNode params = JSON.createObjectNode().put("taskId", "task-1");
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tasks/get", "task-1", params, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("lastUpdatedAt");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200TaskWithoutNegotiatedCapabilityCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"task\",\"taskId\":\"task-1\","
                                + "\"status\":\"working\",\"createdAt\":\"2026-09-20T00:00:00Z\","
                                + "\"lastUpdatedAt\":\"2026-09-20T00:00:01Z\",\"ttlMs\":60000}"))) {
            JsonNode params = JSON.createObjectNode().put("name", "helper").set("arguments", JSON.createObjectNode());
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/call", "helper", params, null))
                    .isInstanceOfSatisfying(McpServiceException.class, failure -> {
                        assertThat(failure.code()).isEqualTo(-32021);
                        assertThat(failure.data()
                                        .path("requiredCapabilities")
                                        .path("extensions")
                                        .path("io.modelcontextprotocol/tasks")
                                        .isObject())
                                .isTrue();
                    });
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedToolContentCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\","
                                + "\"content\":[{\"type\":\"image\",\"data\":\"AQID\"}]}"))) {
            ObjectNode params = JSON.createObjectNode().put("name", "helper");
            params.putObject("arguments");
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/call", "helper", params, null))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("mimeType");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedListDescriptorCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\",\"tools\":[\"bad\"],"
                                + "\"ttlMs\":0,\"cacheScope\":\"private\"}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("tools entries");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedServerInfoCountsAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\",\"tools\":[],"
                                + "\"ttlMs\":0,\"cacheScope\":\"private\","
                                + "\"_meta\":{\"io.modelcontextprotocol/serverInfo\":\"bad\"}}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("serverInfo");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200MalformedDiscoverCapabilitiesCountAsCircuitFailure() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\","
                                + "\"supportedVersions\":[\"2026-07-28\"],"
                                + "\"capabilities\":{\"tools\":{\"listChanged\":\"yes\"}},"
                                + "\"ttlMs\":0,\"cacheScope\":\"private\"}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "server/discover"))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("listChanged");
        }
        assertThat(store.outcomes).containsExactly(false);
    }

    @Test
    void http200ValidCompleteResponseCountsAsCircuitSuccess() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store,
                request -> response(
                        request,
                        "\"result\":{\"resultType\":\"complete\",\"tools\":[],\"ttlMs\":0,\"cacheScope\":\"private\"}"))) {
            JsonNode result = harness.client().invoke(harness.gateway(), "tools/list");
            assertThat(result.path("resultType").asText()).isEqualTo("complete");
        }
        assertThat(store.outcomes).containsExactly(true);
    }

    @Test
    void validJsonRpcBusinessErrorDoesNotTripCircuit() throws Exception {
        RecordingStore store = new RecordingStore();
        try (Harness harness = harness(
                store, request -> response(request, "\"error\":{\"code\":-32042,\"message\":\"policy denied\"}"))) {
            assertThatThrownBy(() -> harness.client().invoke(harness.gateway(), "tools/list"))
                    .isInstanceOfSatisfying(McpServiceException.class, failure -> {
                        assertThat(failure.code()).isEqualTo(-32042);
                        assertThat(failure.getMessage()).isEqualTo("policy denied");
                    });
        }
        assertThat(store.outcomes).containsExactly(true);
    }

    private static Harness harness(RecordingStore store, Function<JsonNode, String> responseBody) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                byte[] response = responseBody.apply(request).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();

        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        GatewayGovernanceService governance = new GatewayGovernanceService(store);
        McpUpstreamClient client = new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                governance);
        GatewayRecord gateway = new GatewayRecord(
                "g1",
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
        return new Harness(server, client, gateway);
    }

    private static String response(JsonNode request, String member) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + quote(request.path("id").asText()) + "," + member + "}";
    }

    private static String quote(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record Harness(HttpServer server, McpUpstreamClient client, GatewayRecord gateway)
            implements AutoCloseable {
        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static final class RecordingStore implements GatewayGovernanceStore {
        private final List<Boolean> outcomes = new ArrayList<>();

        @Override
        public Optional<CircuitBreakerPolicy> circuitBreakerPolicy(String gatewayId) {
            return Optional.empty();
        }

        @Override
        public CircuitBreakerPolicy saveCircuitBreakerPolicy(CircuitBreakerPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteCircuitBreakerPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public Optional<HeaderPolicy> headerPolicy(String gatewayId) {
            return Optional.empty();
        }

        @Override
        public HeaderPolicy saveHeaderPolicy(HeaderPolicy policy, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteHeaderPolicy(String gatewayId, Long expectedVersion) {
            return false;
        }

        @Override
        public CircuitPermit acquireCircuitPermit(String gatewayId, long nowEpochMillis) {
            return CircuitPermit.closed();
        }

        @Override
        public void recordCircuitResult(String gatewayId, long nowEpochMillis, boolean success) {
            outcomes.add(success);
        }

        @Override
        public CircuitSnapshot circuitSnapshot(String gatewayId) {
            return new CircuitSnapshot(gatewayId, CircuitState.CLOSED, 0, 0, 0, 0, 0);
        }

        @Override
        public void resetCircuit(String gatewayId, long nowEpochMillis) {}
    }
}
