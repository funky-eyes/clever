package icu.funkye.clever.a2a;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentStore;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.AgentPreInvokeContext;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotA2AFreshnessTest {
    @Test
    void refreshedOrExpiredSnapshotFencesA2AWithoutRequestThreadDatabaseReads() throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var calls = new AtomicInteger();
        var authorization = new AtomicReference<String>();
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            try {
                calls.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = json.readTree(exchange.getRequestBody());
                var response = json.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").put("ok", true);
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        http.start();
        try (var client = HttpClient.newHttpClient()) {
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:snapshot_a2a_fence_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var agents = new JdbcA2AAgentStore(ds, cipher);
            var servers = new JdbcServerStore(ds);
            var original = agents.create(new A2AAgentRecord(
                    "a1",
                    "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a",
                    "jsonrpc",
                    "1.0",
                    null,
                    List.of(),
                    "bearer",
                    json.createObjectNode().put("token", "old-secret"),
                    List.of(),
                    2000L,
                    true,
                    Visibility.PUBLIC,
                    "agent-team",
                    null,
                    1,
                    1,
                    0));
            var bindings = new JdbcA2AAgentPluginBindingStore(ds);
            bindings.upsert(
                    new A2AAgentPluginBindingStore.Seed(
                            "agent-team", "planner", "test-refresh", PluginMode.ENFORCE, 1, "{}", "fail", null),
                    "test");
            var server = servers.create(new ServerRecord(
                    "s1",
                    "server",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    Set.of(original.id()),
                    Set.of(),
                    1,
                    1,
                    1));
            var loader = new JdbcCompositeSnapshotLoader(
                    ds,
                    cipher,
                    new JdbcToolDiscoverySnapshotData.Capabilities(false, true, false),
                    true,
                    new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true));
            var generation = new AtomicReference<>(loader.load());
            var originalGeneration = generation.get();
            var expired = new AtomicBoolean();
            var swapOnNextAgentHook = new AtomicBoolean();
            var replacement = new AtomicReference<JdbcCompositeSnapshotLoader.Snapshot>();
            var boundAgentCalls = new AtomicInteger();
            McpSnapshotAccess snapshot = ignored -> {
                if (expired.get()) throw new BoundedSnapshot.SnapshotUnavailableException();
                return new McpSnapshotAccess.View(generation.get(), Principal.bootstrap());
            };
            var executor = new A2AExecutor(
                    ApacheHttpTestClients.bounded(client),
                    Duration.ofSeconds(2),
                    65536,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            TaskStore tasks = (TaskStore)
                    Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (p, m, a) -> {
                        if (m.getName().equals("available")) return false;
                        throw new AssertionError(m.getName());
                    });
            RegistryStore noRegistryReads = (RegistryStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {RegistryStore.class}, (p, m, a) -> {
                        throw new AssertionError("Unexpected request registry read: " + m.getName());
                    });
            A2AAgentStore noAgentReads = (A2AAgentStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {A2AAgentStore.class}, (p, m, a) -> {
                        throw new AssertionError("Unexpected request A2A read: " + m.getName());
                    });
            ServerStore noServerReads = (ServerStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ServerStore.class}, (p, m, a) -> {
                        throw new AssertionError("Unexpected request Server read: " + m.getName());
                    });
            var swapPlugin = new CleverPlugin() {
                public String name() {
                    return "test-refresh";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.AGENT_PRE_INVOKE);
                }

                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
                    if (swapOnNextAgentHook.compareAndSet(true, false)) generation.set(replacement.get());
                    return PluginDecision.allow(context.mutablePayload());
                }

                public PluginDecision onAgentPreInvoke(
                        AgentPreInvokeContext context, tools.jackson.databind.JsonNode config) {
                    boundAgentCalls.incrementAndGet();
                    return onAgentPreInvoke(context);
                }
            };
            A2AAgentPluginBindingStore noBindingReads = (A2AAgentPluginBindingStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {A2AAgentPluginBindingStore.class}, (p, m, a) -> {
                        throw new AssertionError("Unexpected request A2A binding read: " + m.getName());
                    });
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(swapPlugin)),
                    new PluginExecutionSettings(Duration.ofSeconds(2)),
                    null,
                    noBindingReads)) {
                var service = new RegistryMcpGatewayService(
                        noRegistryReads,
                        null,
                        tasks,
                        noServerReads,
                        server,
                        null,
                        null,
                        noAgentReads,
                        executor,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        snapshot);
                var params = json.createObjectNode();
                params.putObject("arguments").putObject("params");
                var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);

                assertThat(service.callTool("a2a_planner", params, request)
                                .path("isError")
                                .asBoolean())
                        .isFalse();
                assertThat(calls).hasValue(1);
                assertThat(boundAgentCalls).hasValue(1);
                assertThat(authorization).hasValue("Bearer old-secret");

                var changed = agents.update(
                        new A2AAgentRecord(
                                original.id(),
                                original.name(),
                                original.endpointUrl(),
                                original.agentType(),
                                original.protocolVersion(),
                                original.description(),
                                original.passthroughHeaders(),
                                original.authType(),
                                json.createObjectNode().put("token", "new-secret"),
                                original.tags(),
                                original.timeoutMs(),
                                true,
                                original.visibility(),
                                original.teamId(),
                                original.ownerId(),
                                original.createdAt(),
                                original.updatedAt(),
                                original.version()),
                        original.version());
                // The old generation is still usable within the configured freshness bound.
                assertThat(service.callTool("a2a_planner", params, request)
                                .path("isError")
                                .asBoolean())
                        .isFalse();
                assertThat(calls).hasValue(2);
                assertThat(authorization).hasValue("Bearer old-secret");
                replacement.set(loader.load());
                swapOnNextAgentHook.set(true);
                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32003));
                assertThat(calls).hasValue(2);

                assertThat(service.callTool("a2a_planner", params, request)
                                .path("isError")
                                .asBoolean())
                        .isFalse();
                assertThat(calls).hasValue(3);
                assertThat(authorization).hasValue("Bearer new-secret");
                assertThat(changed.authConfig().path("token").asText()).isEqualTo("new-secret");

                servers.update(new ServerRecord(
                        server.id(),
                        server.name(),
                        server.description(),
                        server.icon(),
                        server.tags(),
                        server.enabled(),
                        server.visibility(),
                        server.teamId(),
                        server.ownerId(),
                        server.toolIds(),
                        server.resourceIds(),
                        server.promptIds(),
                        Set.of(),
                        server.grpcServiceIds(),
                        server.createdAt(),
                        server.updatedAt(),
                        server.version()));
                assertThat(service.callTool("a2a_planner", params, request)
                                .path("isError")
                                .asBoolean())
                        .isFalse();
                assertThat(calls).hasValue(4);
                expired.set(true);
                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request))
                        .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
                assertThat(calls).hasValue(4);
                expired.set(false);
                generation.set(loader.load());
                assertThatThrownBy(() -> service.callTool("a2a_planner", params, request))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
                assertThat(calls).hasValue(4);
            }
            assertDirectDispatchFences(
                    noAgentReads, executor, originalGeneration, replacement.get(), calls, authorization);
        } finally {
            http.stop(0);
        }
    }

    private static void assertDirectDispatchFences(
            A2AAgentStore store,
            A2AExecutor executor,
            JdbcCompositeSnapshotLoader.Snapshot oldGeneration,
            JdbcCompositeSnapshotLoader.Snapshot newGeneration,
            AtomicInteger calls,
            AtomicReference<String> authorization)
            throws Exception {
        var selected = new AtomicReference<>(oldGeneration);
        var failure = new AtomicReference<Exception>();
        var access = new McpSnapshotAccess() {
            @Override
            public View current(GatewayRequest request) {
                return new View(selected.get(), Principal.bootstrap());
            }

            @Override
            public View current(GatewayRequest request, View previous) throws Exception {
                assertThat(previous.snapshot()).isSameAs(selected.get());
                if (failure.get() != null) throw failure.get();
                return new View(newGeneration, Principal.bootstrap());
            }
        };
        var router = new Router();
        new A2AManagementApi(store, null, null, null, executor, null, null, null, null, access).register(router);
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"SendMessage\",\"id\":\"a2a-42\"}";
        try (var netty = new NettyHttp1TestServer(router)) {
            int before = calls.get();
            var rotated = netty.post("/a2a/planner/jsonrpc", "test", body);
            assertThat(rotated.statusCode()).isEqualTo(409);
            assertThat(JsonMapper.builder()
                            .build()
                            .readTree(rotated.body())
                            .path("id")
                            .asText())
                    .isEqualTo("a2a-42");
            assertThat(calls).hasValue(before);

            selected.set(newGeneration);
            failure.set(new icu.funkye.clever.auth.AuthenticationException("test revocation"));
            assertThat(netty.post("/a2a/planner/jsonrpc", "test", body).statusCode())
                    .isEqualTo(409);
            failure.set(new BoundedSnapshot.SnapshotUnavailableException());
            var expired = netty.post("/a2a/planner/jsonrpc", "test", body);
            assertThat(expired.statusCode()).isEqualTo(503);
            assertThat(expired.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(calls).hasValue(before);

            failure.set(null);
            assertThat(netty.post("/a2a/planner/jsonrpc", "test", body).statusCode())
                    .isEqualTo(200);
            assertThat(calls).hasValue(before + 1);
            assertThat(authorization).hasValue("Bearer new-secret");
        }
    }
}
