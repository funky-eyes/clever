package icu.funkye.clever.upstream;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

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

/** Verifies that a newly added circuit policy applies to later attempts, not in-flight ones. */
class McpGovernanceJdbcTransitionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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
        HttpClient http = HttpClient.newHttpClient();
        var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        var oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(5), 64 * 1024, 0, targets);
        return new McpUpstreamClient(
                http,
                Duration.ofSeconds(5),
                64 * 1024,
                targets,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                PerUserCredentialProvider.disabled(),
                IdentityPropagationSettings.disabled(),
                IdentityPropagationSigner.disabled(),
                new GatewayGovernanceService(store));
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
