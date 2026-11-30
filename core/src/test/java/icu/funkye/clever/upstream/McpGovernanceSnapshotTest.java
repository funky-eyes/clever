package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.ToolRetryExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.plugins.ToolRetryDirective;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpGovernanceSnapshotTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final JdbcGovernanceSnapshotLoader.Snapshot EMPTY =
            new JdbcGovernanceSnapshotLoader.Snapshot(true, false, false);
    private static final JdbcGovernanceSnapshotLoader.Snapshot CIRCUIT =
            new JdbcGovernanceSnapshotLoader.Snapshot(true, false, true);
    private static final JdbcGovernanceSnapshotLoader.Snapshot UNAVAILABLE =
            new JdbcGovernanceSnapshotLoader.Snapshot(false, false, false);

    @Test
    void rechecksBeforeDispatchAndDoesNotSettleANewPolicyAfterDispatch() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<JdbcGovernanceSnapshotLoader.Snapshot> current = new AtomicReference<>(EMPTY);
        AtomicReference<JdbcGovernanceSnapshotLoader.Snapshot> afterSend = new AtomicReference<>(EMPTY);
        GatewayGovernanceStore store = (GatewayGovernanceStore) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {GatewayGovernanceStore.class},
                (p, m, a) -> switch (m.getName()) {
                    case "headerPolicy" -> {
                        reads.incrementAndGet();
                        yield Optional.empty();
                    }
                    case "acquireCircuitPermit" -> {
                        reads.incrementAndGet();
                        yield GatewayGovernanceStore.CircuitPermit.closed();
                    }
                    case "recordCircuitResult" -> {
                        writes.incrementAndGet();
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                network.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                current.set(afterSend.get());
                var result = JSON.createObjectNode().put("jsonrpc", "2.0");
                result.set("id", request.get("id"));
                result.putObject("result").put("resultType", "complete").putArray("content");
                byte[] body = result.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var client = client(store);
            var gateway = gateway(server);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JSON.createObjectNode().putObject("arguments");

            current.set(CIRCUIT);
            var fast = new McpUpstreamClient.GovernanceFastPath(EMPTY, current::get);
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(e -> {
                        var error = (McpServiceException) e;
                        assertThat(error.code()).isEqualTo(-32003);
                        assertThat(error.data()).isNull();
                    });
            assertThat(network).hasValue(0);
            assertThat(reads).hasValue(0);
            assertThat(writes).hasValue(0);

            current.set(EMPTY);
            afterSend.set(EMPTY);
            client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast);
            assertThat(network).hasValue(1);
            assertThat(writes).hasValue(0);
            assertThat(reads).hasValue(0);

            current.set(EMPTY);
            afterSend.set(CIRCUIT);
            client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast);
            assertThat(network).hasValue(2);
            assertThat(writes).hasValue(0);
            assertThat(reads).hasValue(0);

            current.set(EMPTY);
            afterSend.set(UNAVAILABLE);
            assertThatThrownBy(() -> client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(McpGovernanceSnapshotTest::assertUnknownOutcome);
            assertThat(network).hasValue(3);
            assertThat(writes).hasValue(0);

            current.set(EMPTY);
            afterSend.set(UNAVAILABLE);
            AtomicInteger retryPolicyInvocations = new AtomicInteger();
            var throwingLookup = new McpUpstreamClient.GovernanceFastPath(EMPTY, () -> {
                if (current.get() == UNAVAILABLE) throw new IllegalStateException("secret-do-not-expose");
                return current.get();
            });
            assertThatThrownBy(() -> ToolRetryExecutor.execute(
                            () -> client.invoke(
                                    gateway, "tools/call", "echo", params, inbound, null, null, throwingLookup),
                            (result, count) -> {
                                retryPolicyInvocations.incrementAndGet();
                                return ToolRetryDirective.retryAfter(0);
                            }))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(McpGovernanceSnapshotTest::assertUnknownOutcome)
                    .hasMessageNotContaining("secret-do-not-expose");
            assertThat(network).hasValue(4);
            assertThat(retryPolicyInvocations).hasValue(0);
            assertThat(writes).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    private static void assertUnknownOutcome(Throwable failure) {
        var error = (McpServiceException) failure;
        assertThat(error.code()).isEqualTo(-32003);
        assertThat(error.getMessage()).contains("outcome unknown", "Do not retry automatically");
        assertThat(error.data().path("dispatch_attempted").asBoolean()).isTrue();
        assertThat(error.data().path("response_received").asBoolean()).isTrue();
        assertThat(error.data().path("outcome").asText()).isEqualTo("unknown");
        assertThat(error.data().path("retryable").asBoolean(true)).isFalse();
        assertThat(error.data().toString()).doesNotContain("secret-do-not-expose");
    }

    private static McpUpstreamClient client(GatewayGovernanceStore store) {
        HttpClient http = HttpClient.newHttpClient();
        var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return new McpUpstreamClient(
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
                new GatewayGovernanceService(store));
    }

    private static GatewayRecord gateway(HttpServer server) {
        return new GatewayRecord(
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
    }
}
