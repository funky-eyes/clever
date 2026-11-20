package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.*;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.plugins.ToolRetryDirective;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class SnapshotToolListTest {
    @Test
    void grpcSnapshotCountsAllMatchingMethodsAndFiltersServerBeforeSelection() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:grpc_snapshot_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var store = new JdbcGrpcServiceStore(ds, cipher);
        var one = store.create(new GrpcServiceRecord(
                "g1",
                "same-name",
                "localhost:443",
                null,
                true,
                true,
                null,
                null,
                null,
                List.of(),
                1000L,
                1000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                1));
        var two = store.create(new GrpcServiceRecord(
                "g2",
                "same_name",
                "localhost:443",
                null,
                true,
                true,
                null,
                null,
                null,
                List.of(),
                1000L,
                1000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                1));
        var schema = new ObjectMapper().createObjectNode().put("type", "object");
        var method = new GrpcMethodDefinition(
                "pkg.Service", "Method", "pkg.Service/Method", "Input", "Output", false, false, schema, null);
        store.saveDiscovery(
                new GrpcDiscoverySnapshot(one.id(), one.version(), true, 1, List.of(method, method), null, 1));
        store.saveDiscovery(new GrpcDiscoverySnapshot(two.id(), two.version(), true, 1, List.of(method), null, 1));
        var server = new JdbcServerStore(ds)
                .create(new ServerRecord(
                        "s",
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
                        Set.of(),
                        Set.of(two.id()),
                        1,
                        1,
                        1));
        var data = new JdbcCompositeSnapshotLoader(
                        ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, true))
                .load();
        RegistryStore noReads = (RegistryStore)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {RegistryStore.class}, (p, m, a) -> {
                    throw new AssertionError("Unexpected registry access: " + m.getName());
                });
        var noGrpcReads = (GrpcServiceStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GrpcServiceStore.class}, (p, m, a) -> {
                    throw new AssertionError("Unexpected gRPC store access: " + m.getName());
                });
        TaskStore tasks = (TaskStore)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (p, m, a) -> {
                    if (m.getName().equals("available")) return false;
                    throw new AssertionError(m.getName());
                });
        var sent = new AtomicInteger();
        GrpcUnaryInvoker invoker = new GrpcUnaryInvoker() {
            public JsonNode invokeUnary(
                    GrpcServiceRecord s, GrpcDiscoverySnapshot d, GrpcMethodDefinition m, JsonNode a) {
                throw new AssertionError("unfenced");
            }

            public JsonNode invokeUnary(
                    GrpcServiceRecord s,
                    GrpcDiscoverySnapshot d,
                    GrpcMethodDefinition m,
                    JsonNode a,
                    McpUpstreamClient.PreDispatchAuthorizationCheck fence)
                    throws Exception {
                fence.check();
                sent.incrementAndGet();
                return new ObjectMapper().createObjectNode();
            }
        };
        var provider = new GrpcMcpToolProvider(noGrpcReads, invoker);
        McpSnapshotAccess access = ignored -> new McpSnapshotAccess.View(data, Principal.bootstrap());
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        var params = new ObjectMapper().createObjectNode();
        params.putObject("arguments");
        var unscoped = new RegistryMcpGatewayService(
                noReads,
                null,
                tasks,
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                provider,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                false,
                false,
                null,
                access);
        assertThatThrownBy(() -> unscoped.callTool(GrpcMcpToolProvider.toolName(one, method), params, request))
                .isInstanceOf(McpServiceException.class);
        assertThat(sent).hasValue(0);
        var scoped = new RegistryMcpGatewayService(
                noReads,
                null,
                tasks,
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                provider,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                false,
                false,
                null,
                access);
        assertThatThrownBy(() -> unscoped.listTools(request)).isInstanceOf(IllegalStateException.class);
        assertThat(scoped.listTools(request)).hasSize(1);
        assertThat(scoped.listTools(request).get(0).path("name").asText())
                .isEqualTo(GrpcMcpToolProvider.toolName(two, method));
        assertThat(scoped.callTool(GrpcMcpToolProvider.toolName(two, method), params, request)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
        assertThat(sent).hasValue(1);
        var many = new ArrayList<GrpcMethodDefinition>();
        for (int i = 0; i < 4097; i++) {
            many.add(new GrpcMethodDefinition(
                    "pkg.Service",
                    "Method" + i,
                    "pkg.Service/Method" + i,
                    "Input",
                    "Output",
                    false,
                    false,
                    schema,
                    null));
        }
        store.saveDiscovery(new GrpcDiscoverySnapshot(one.id(), one.version(), true, 1, many, null, 2));
        var larger = new JdbcCompositeSnapshotLoader(
                        ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, true))
                .load();
        McpSnapshotAccess largerAccess = ignored -> new McpSnapshotAccess.View(larger, Principal.bootstrap());
        var boundedScoped = new RegistryMcpGatewayService(
                noReads,
                null,
                tasks,
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                provider,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                false,
                false,
                null,
                largerAccess);
        assertThat(boundedScoped.listTools(request)).hasSize(1);
        assertThat(boundedScoped.listTools(request).get(0).path("name").asText())
                .isEqualTo(GrpcMcpToolProvider.toolName(two, method));
    }

    @Test
    void federatedCallUsesSnapshotAndStopsBeforeSendWhenRegistrationChanges() throws Exception {
        var calls = new AtomicInteger();
        var upstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamServer.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                var json = new ObjectMapper();
                var request = json.readTree(exchange.getRequestBody());
                var response = json.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").put("resultType", "complete").putArray("content");
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        upstreamServer.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:call_snapshot_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.empty());
            var jdbc = new JdbcRegistryStore(ds, cipher);
            var gateway = new GatewayRecord(
                    "g",
                    "gw",
                    "http://127.0.0.1:" + upstreamServer.getAddress().getPort() + "/mcp",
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
            jdbc.createGateway(gateway);
            var schema = new ObjectMapper().createObjectNode().put("type", "object");
            jdbc.replaceSnapshot(
                    "g",
                    List.of(new ToolRecord(
                            "t",
                            "g",
                            "echo",
                            "desc",
                            schema,
                            null,
                            null,
                            null,
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            1,
                            1,
                            1)),
                    List.of(),
                    List.of());
            var servers = new JdbcServerStore(ds);
            var server = servers.create(new ServerRecord(
                    "s",
                    "server",
                    "before",
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of("t"),
                    Set.of(),
                    Set.of(),
                    1,
                    1,
                    1));
            var loader = new JdbcCompositeSnapshotLoader(
                    ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false));
            var original = loader.load();
            servers.update(new ServerRecord(
                    server.id(),
                    server.name(),
                    "after",
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of("t"),
                    Set.of(),
                    Set.of(),
                    server.createdAt(),
                    server.updatedAt(),
                    server.version()));
            var changedServer = loader.load();
            jdbc.createGateway(new GatewayRecord(
                    "g2",
                    "gw2",
                    gateway.url(),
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
                    0));
            jdbc.replaceSnapshot(
                    "g2",
                    List.of(new ToolRecord(
                            "t2",
                            "g2",
                            "echo",
                            "desc",
                            schema,
                            null,
                            null,
                            null,
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            1,
                            1,
                            1)),
                    List.of(),
                    List.of());
            var ambiguous = loader.load();
            servers.delete("s");
            jdbc.deleteGateway("g");
            var deleted = loader.load();
            RegistryStore noReads = (RegistryStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {RegistryStore.class}, (p, m, a) -> {
                        throw new AssertionError("Unexpected registry access: " + m.getName());
                    });
            TaskStore tasks = (TaskStore)
                    Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (p, m, a) -> {
                        if (m.getName().equals("available")) return false;
                        throw new AssertionError(m.getName());
                    });
            var target = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var oauth = UpstreamTestAccess.oauthTokenProvider(client, Duration.ofSeconds(5), 65536, 0, target);
            var upstream = UpstreamTestAccess.mcpClient(
                    client,
                    Duration.ofSeconds(5),
                    65536,
                    target,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled());
            var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = new ObjectMapper().createObjectNode();
            params.putObject("arguments");
            McpSnapshotAccess stable = r -> new McpSnapshotAccess.View(original, Principal.bootstrap());
            var good = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    tasks,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    false,
                    false,
                    null,
                    stable);
            assertThat(good.callTool("echo", params, request).path("resultType").asText())
                    .isEqualTo("complete");
            assertThat(calls).hasValue(1);
            var reads = new AtomicInteger();
            McpSnapshotAccess changed = r -> new McpSnapshotAccess.View(
                    reads.incrementAndGet() == 1 ? original : deleted, Principal.bootstrap());
            var stale = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    tasks,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    false,
                    false,
                    null,
                    changed);
            assertThatThrownBy(() -> stale.callTool("echo", params, request)).isInstanceOf(McpServiceException.class);
            assertThat(calls).hasValue(1);
            var conflictReads = new AtomicInteger();
            McpSnapshotAccess conflict = r -> new McpSnapshotAccess.View(
                    conflictReads.incrementAndGet() == 1 ? original : ambiguous, Principal.bootstrap());
            var collision = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    tasks,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    false,
                    false,
                    null,
                    conflict);
            assertThatThrownBy(() -> collision.callTool("echo", params, request))
                    .isInstanceOf(McpServiceException.class);
            assertThat(calls).hasValue(1);
            var expirationReads = new AtomicInteger();
            McpSnapshotAccess expiredAtSend = r -> {
                if (expirationReads.incrementAndGet() == 4) throw new BoundedSnapshot.SnapshotUnavailableException();
                return new McpSnapshotAccess.View(original, Principal.bootstrap());
            };
            var expired = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    tasks,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    false,
                    false,
                    null,
                    expiredAtSend);
            assertThatThrownBy(() -> expired.callTool("echo", params, request))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            assertThat(expirationReads).hasValue(4);
            assertThat(calls).hasValue(1);
            var serverReads = new AtomicInteger();
            McpSnapshotAccess serverChanged = r -> new McpSnapshotAccess.View(
                    serverReads.incrementAndGet() == 1 ? original : changedServer, Principal.bootstrap());
            var scoped = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    tasks,
                    null,
                    server,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    false,
                    false,
                    null,
                    serverChanged);
            assertThatThrownBy(() -> scoped.callTool("echo", params, request)).isInstanceOf(McpServiceException.class);
            assertThat(calls).hasValue(1);
            var current = new AtomicReference<>(original);
            CleverPlugin retry = new CleverPlugin() {
                public String name() {
                    return "snapshot-retry-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public ToolRetryDirective onToolRetry(
                        ToolPostInvokeContext context, int attempt, com.fasterxml.jackson.databind.JsonNode config) {
                    current.set(deleted);
                    return ToolRetryDirective.retryAfter(0);
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(retry)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                McpSnapshotAccess changing = r -> new McpSnapshotAccess.View(current.get(), Principal.bootstrap());
                var retrying = new RegistryMcpGatewayService(
                        noReads,
                        upstream,
                        tasks,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        changing);
                assertThatThrownBy(() -> retrying.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(2);
            }
            current.set(original);
            CleverPlugin mutate = new CleverPlugin() {
                public String name() {
                    return "snapshot-pre-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    current.set(deleted);
                    return PluginDecision.allow(context.arguments());
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(mutate)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                McpSnapshotAccess changing = r -> new McpSnapshotAccess.View(current.get(), Principal.bootstrap());
                var blocked = new RegistryMcpGatewayService(
                        noReads,
                        upstream,
                        tasks,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        changing);
                assertThatThrownBy(() -> blocked.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(2);
            }
            var authorization = new AtomicReference<>(Principal.bootstrap());
            CleverPlugin revoke = new CleverPlugin() {
                public String name() {
                    return "snapshot-permission-retry-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public ToolRetryDirective onToolRetry(
                        ToolPostInvokeContext context, int attempt, com.fasterxml.jackson.databind.JsonNode config) {
                    authorization.set(new Principal("user", CredentialType.SESSION, Set.of(), Set.of(), false));
                    return ToolRetryDirective.retryAfter(0);
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(revoke)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                McpSnapshotAccess changing = r -> new McpSnapshotAccess.View(original, authorization.get());
                var denied = new RegistryMcpGatewayService(
                        noReads,
                        upstream,
                        tasks,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        changing);
                assertThatThrownBy(() -> denied.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(3);
            }
            authorization.set(Principal.bootstrap());
            CleverPlugin narrow = new CleverPlugin() {
                public String name() {
                    return "snapshot-narrow-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    authorization.set(new Principal(
                            "bootstrap", CredentialType.BOOTSTRAP_SESSION, Set.of("*"), Set.of("team"), true));
                    return PluginDecision.allow(context.arguments());
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(narrow)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                McpSnapshotAccess changing = r -> new McpSnapshotAccess.View(original, authorization.get());
                var narrowed = new RegistryMcpGatewayService(
                        noReads,
                        upstream,
                        tasks,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        null,
                        new McpAppsPolicy(false),
                        pipeline,
                        false,
                        false,
                        null,
                        changing);
                assertThatThrownBy(() -> narrowed.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(3);
            }
        } finally {
            upstreamServer.stop(0);
        }
    }

    @Test
    void listUsesSnapshotWithoutStoreReadsAndUnavailableSnapshotFailsClosed() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:list_snapshot_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var jdbc = new JdbcRegistryStore(ds, cipher);
        jdbc.createGateway(new GatewayRecord(
                "g",
                "gw",
                "http://localhost:8080/mcp",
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
                0));
        var schema = new ObjectMapper().createObjectNode().put("type", "object");
        jdbc.replaceSnapshot(
                "g",
                List.of(new ToolRecord(
                        "t",
                        "g",
                        "echo",
                        "desc",
                        schema,
                        null,
                        null,
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        1)),
                List.of(),
                List.of());
        var composite = new JdbcCompositeSnapshotLoader(
                        ds, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false))
                .load();
        RegistryStore noReads = (RegistryStore)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {RegistryStore.class}, (p, m, a) -> {
                    throw new AssertionError("Unexpected registry access: " + m.getName());
                });
        TaskStore tasks = (TaskStore)
                Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (p, m, a) -> {
                    if (m.getName().equals("available")) return false;
                    throw new AssertionError(m.getName());
                });
        var principal = Principal.bootstrap();
        McpSnapshotAccess access = request -> new McpSnapshotAccess.View(composite, principal);
        var svc = service(noReads, tasks, access);
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        assertThat(svc.listTools(request)).hasSize(1);
        assertThat(svc.listTools(request).get(0).path("name").asText()).isEqualTo("echo");
        var unavailable = service(noReads, tasks, ignored -> {
            throw new BoundedSnapshot.SnapshotUnavailableException();
        });
        assertThatThrownBy(() -> unavailable.listTools(request))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
    }

    private static RegistryMcpGatewayService service(RegistryStore store, TaskStore tasks, McpSnapshotAccess access) {
        return new RegistryMcpGatewayService(
                store,
                null,
                tasks,
                null,
                null,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                false,
                false,
                null,
                access);
    }
}
