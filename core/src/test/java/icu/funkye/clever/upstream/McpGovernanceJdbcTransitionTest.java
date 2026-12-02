package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.IdentityPropagationSettings;
import icu.funkye.clever.auth.IdentityPropagationSigner;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.governance.GatewayGovernanceStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Verifies that a newly added circuit policy applies to later attempts, not in-flight ones. */
class McpGovernanceJdbcTransitionTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void newGatewayWaitsForGovernanceBeforeDiscoveryAndFailsClosedIfUnavailable() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:registration-governance-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
        AtomicInteger network = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                network.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                var result = response.putObject("result");
                result.put("resultType", "complete").put("ttlMs", 0).put("cacheScope", "private");
                result.putArray("supportedVersions").add("2026-07-28");
                result.putObject("capabilities");
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var registry = new JdbcRegistryStore(database, SecretCipher.fromBase64(Optional.empty()));
            var control = new JdbcGatewayGovernanceStore(database);
            try (var governance =
                    new GatewayGovernanceService(control, registry, Duration.ofMillis(50), Duration.ofSeconds(2))) {
                var service = new GatewayRegistryService(registry, client(governance));
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
                var gateway = registrationGateway("new-gateway", url);
                assertThat(service.createAndRefresh(gateway).id()).isEqualTo(gateway.id());
                assertThat(network).hasValue(1);

                governance.close();
                var unavailable = registrationGateway("unavailable-gateway", url);
                assertThatThrownBy(() -> service.createAndRefresh(unavailable))
                        .isInstanceOf(icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException.class);
                assertThat(network).hasValue(1);
                assertThat(registry.getGateway(unavailable.id())).isEmpty();
            }
        } finally {
            server.stop(0);
        }
    }

    private static GatewayRecord registrationGateway(String id, String url) {
        return new GatewayRecord(
                id,
                id,
                url,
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
                0,
                0,
                0,
                0);
    }

    @Test
    void configuredPolicyUsesReplicaStateWithoutRequestThreadJdbc() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:replica-governance-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
        AtomicInteger network = new AtomicInteger();
        AtomicReference<String> receivedHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            network.incrementAndGet();
            receivedHeader.set(exchange.getRequestHeaders().getFirst("x-example"));
            byte[] body = "unavailable".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var gateway = new GatewayRecord(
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
            var registry = new JdbcRegistryStore(database, SecretCipher.fromBase64(Optional.empty()));
            registry.createGateway(gateway);
            var control = new JdbcGatewayGovernanceStore(database);
            control.saveCircuitBreakerPolicy(
                    new GatewayGovernanceStore.CircuitBreakerPolicy("g1", true, 1, 1, 30, 1, 0, 0), null);
            control.saveHeaderPolicy(
                    new GatewayGovernanceStore.HeaderPolicy("g1", Set.of("x-example"), Set.of(), 0, 0), null);
            var tracking = new TrackingDataSource(database);
            try (var first = new GatewayGovernanceService(
                            new JdbcGatewayGovernanceStore(tracking.dataSource()),
                            new JdbcRegistryStore(tracking.dataSource(), SecretCipher.fromBase64(Optional.empty())),
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5));
                    var second = new GatewayGovernanceService(
                            control, registry, Duration.ofMillis(100), Duration.ofSeconds(5))) {
                awaitLocalView(first, "g1");
                awaitLocalView(second, "g1");
                var client = client(first);
                var inbound = new GatewayRequest(
                        "POST", "/mcp", null, Map.of("x-example", List.of("allowed")), new byte[0], null);
                var params = JSON.createObjectNode().putObject("arguments");
                var policy = new JdbcGovernanceSnapshotLoader.Snapshot(true, true, true);
                var fastPath = new McpUpstreamClient.GovernanceFastPath(policy, () -> policy, true);
                tracking.caller.set(Thread.currentThread());
                assertThat(first.localView(gateway.id()).gateways()).containsExactly(gateway.id());
                var unknownGateway = registrationGateway("unregistered-gateway", gateway.url());
                assertThatThrownBy(() -> client.invoke(
                                unknownGateway, "tools/call", "echo", params, inbound, null, null, fastPath))
                        .isInstanceOf(icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException.class);
                assertThat(network).hasValue(0);
                var mismatch = new JdbcGovernanceSnapshotLoader.Snapshot(true, false, true);
                var stalePath = new McpUpstreamClient.GovernanceFastPath(mismatch, () -> mismatch, true);
                assertThatThrownBy(() ->
                                client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, stalePath))
                        .hasMessageContaining("snapshot is not synchronized");
                assertThat(network).hasValue(0);
                assertThatThrownBy(() ->
                                client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fastPath))
                        .isInstanceOf(Exception.class);
                assertThat(network).hasValue(1);
                assertThat(receivedHeader).hasValue("allowed");
                assertThat(first.localCircuitSnapshot("g1").state())
                        .isEqualTo(GatewayGovernanceStore.CircuitState.OPEN);
                assertThat(second.localCircuitSnapshot("g1").state())
                        .isEqualTo(GatewayGovernanceStore.CircuitState.CLOSED);
                assertThatThrownBy(() ->
                                client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fastPath))
                        .hasMessageContaining("circuit breaker is open");
                assertThat(network).hasValue(1);
                assertThat(tracking.connections).hasValue(0);
                assertThat(tracking.statements).hasValue(0);
                assertThat(tracking.commits).hasValue(0);
            }
        } finally {
            server.stop(0);
        }
    }

    private static void awaitLocalView(GatewayGovernanceService service, String gatewayId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                service.localView(gatewayId);
                return;
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                if (System.nanoTime() >= deadline) throw unavailable;
                Thread.sleep(10);
            }
        }
    }

    @Test
    void addingCircuitPolicyAfterDispatchDoesNotSettleOldAttemptButGovernsNext() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:governance-transition-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
        CountDownLatch dispatched = new CountDownLatch(1);
        CountDownLatch reply = new CountDownLatch(1);
        AtomicInteger network = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                network.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                dispatched.countDown();
                try {
                    if (!reply.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("response gate timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(e);
                }
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").put("resultType", "complete").putArray("content");
                byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var gateway = new GatewayRecord(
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
            new JdbcRegistryStore(database, SecretCipher.fromBase64(Optional.empty())).createGateway(gateway);
            var controlStore = new JdbcGatewayGovernanceStore(database);
            var tracking = new TrackingDataSource(database);
            var client = client(new JdbcGatewayGovernanceStore(tracking.dataSource()));
            var empty = loadPolicy(database);
            assertThat(empty.globallyEmpty()).isTrue();
            var current = new AtomicReference<>(empty);
            var fast = new McpUpstreamClient.GovernanceFastPath(empty, current::get);
            var inbound = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JSON.createObjectNode().putObject("arguments");
            var future = CompletableFuture.supplyAsync(() -> {
                tracking.caller.set(Thread.currentThread());
                try {
                    return client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, fast);
                } catch (Exception e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            });
            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(tracking.connections).hasValue(0);
            assertThat(tracking.statements).hasValue(0);
            assertThat(tracking.commits).hasValue(0);
            controlStore.saveCircuitBreakerPolicy(
                    new GatewayGovernanceStore.CircuitBreakerPolicy(gateway.id(), true, 3, 1, 30, 1, 0, 0), null);
            var circuit = loadPolicy(database);
            assertThat(circuit.circuitPoliciesPresent()).isTrue();
            current.set(circuit);
            reply.countDown();
            assertThat(future.get(10, TimeUnit.SECONDS).path("resultType").asText())
                    .isEqualTo("complete");
            assertThat(network).hasValue(1);
            assertThat(tracking.connections).hasValue(0);
            assertThat(tracking.statements).hasValue(0);
            assertThat(tracking.commits).hasValue(0);

            // A later attempt uses the established nonempty-policy path and acquires a permit.
            tracking.caller.set(Thread.currentThread());
            assertThat(client.invoke(gateway, "tools/call", "echo", params, inbound, null, null, null)
                            .path("resultType")
                            .asText())
                    .isEqualTo("complete");
            assertThat(network).hasValue(2);
            assertThat(tracking.connections.get()).isGreaterThanOrEqualTo(2);
            assertThat(tracking.statements.get()).isPositive();
            assertThat(tracking.commits.get()).isGreaterThanOrEqualTo(2);
        } finally {
            reply.countDown();
            server.stop(0);
        }
    }

    private static JdbcGovernanceSnapshotLoader.Snapshot loadPolicy(DataSource database) throws Exception {
        try (var connection = database.getConnection()) {
            connection.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            connection.setAutoCommit(false);
            var snapshot =
                    JdbcGovernanceSnapshotLoader.load(connection, new JdbcGovernanceSnapshotLoader.Capabilities(true));
            connection.commit();
            return snapshot;
        }
    }

    private static McpUpstreamClient client(GatewayGovernanceStore store) {
        return client(new GatewayGovernanceService(store));
    }

    private static McpUpstreamClient client(GatewayGovernanceService governance) {
        HttpClient http = HttpClient.newHttpClient();
        var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var oauth = new GatewayOAuthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, targets);
        return new McpUpstreamClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                targets,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                governance);
    }

    private static final class TrackingDataSource {
        private final DataSource underlying;
        final AtomicReference<Thread> caller = new AtomicReference<>();
        final AtomicInteger connections = new AtomicInteger();
        final AtomicInteger statements = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();

        TrackingDataSource(DataSource underlying) {
            this.underlying = underlying;
        }

        DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                        try {
                            Object value = method.invoke(underlying, args);
                            if (method.getName().equals("getConnection") && value instanceof Connection connection) {
                                if (Thread.currentThread() == caller.get()) connections.incrementAndGet();
                                return wrapConnection(connection);
                            }
                            return value;
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
        }

        Connection wrapConnection(Connection delegate) {
            return (Connection) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        try {
                            if (method.getName().equals("commit") && Thread.currentThread() == caller.get())
                                commits.incrementAndGet();
                            Object value = method.invoke(delegate, args);
                            if (value instanceof PreparedStatement statement) return wrapStatement(statement);
                            return value;
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
        }

        PreparedStatement wrapStatement(PreparedStatement delegate) {
            return (PreparedStatement) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        try {
                            if (method.getName().startsWith("execute") && Thread.currentThread() == caller.get())
                                statements.incrementAndGet();
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
        }
    }
}
