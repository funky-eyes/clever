package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.AuditTrailStore;
import icu.funkye.clever.audit.AuditedMcpGatewayService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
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
import icu.funkye.clever.plugins.McpPreRequestContext;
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
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
    void grpcSnapshotPreservesLegacyFirstMatchBeforeServerFiltering() throws Exception {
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
                "g1\nX",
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
        var schema = JsonMapper.builderWithJackson2Defaults()
                .build()
                .createObjectNode()
                .put("type", "object");
        var method = new GrpcMethodDefinition(
                "pkg.Service", "Method", "X\nY", "Input", "Output", false, false, schema, null);
        var secondMethod =
                new GrpcMethodDefinition("pkg.Service", "Method", "Y", "Input", "Output", false, false, schema, null);
        // Distinct identifiers and full names can yield an identical digest input.
        assertThat(GrpcMcpToolProvider.toolName(one, method))
                .isEqualTo(GrpcMcpToolProvider.toolName(two, secondMethod));
        store.saveDiscovery(
                new GrpcDiscoverySnapshot(one.id(), one.version(), true, 1, List.of(method, method), null, 1));
        store.saveDiscovery(
                new GrpcDiscoverySnapshot(two.id(), two.version(), true, 1, List.of(secondMethod), null, 1));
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
                return JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
            }
        };
        var provider = new GrpcMcpToolProvider(noGrpcReads, invoker);
        var legacyProvider = new GrpcMcpToolProvider(store, invoker);
        assertThat(legacyProvider.findForInvoke(GrpcMcpToolProvider.toolName(one, method), Principal.bootstrap()))
                .get()
                .extracting(binding -> binding.service().id())
                .isEqualTo(one.id());
        McpSnapshotAccess access = ignored -> new McpSnapshotAccess.View(data, Principal.bootstrap());
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        var params = JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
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
        assertThat(unscoped.callTool(GrpcMcpToolProvider.toolName(one, method), params, request)
                        .path("resultType")
                        .asText())
                .isEqualTo("complete");
        assertThat(sent).hasValue(1);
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
                .isEqualTo(GrpcMcpToolProvider.toolName(two, secondMethod));
        assertThatThrownBy(() -> scoped.callTool(GrpcMcpToolProvider.toolName(two, secondMethod), params, request))
                .isInstanceOf(McpServiceException.class);
        assertThat(sent)
                .as("a Server containing only the second match must not dispatch")
                .hasValue(1);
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
                .isEqualTo(GrpcMcpToolProvider.toolName(two, secondMethod));
    }

    @Test
    void federatedCallUsesSnapshotAndStopsBeforeSendWhenRegistrationChanges() throws Exception {
        var calls = new AtomicInteger();
        var taskResponse = new java.util.concurrent.atomic.AtomicBoolean();
        var upstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamServer.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                var json = JsonMapper.builderWithJackson2Defaults().build();
                var request = json.readTree(exchange.getRequestBody());
                var response = json.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                if (taskResponse.get()) {
                    response.putObject("result")
                            .put("resultType", "task")
                            .put("taskId", "private-upstream-task")
                            .put("status", "working")
                            .put("createdAt", "2026-09-22T00:00:00Z")
                            .put("lastUpdatedAt", "2026-09-22T00:00:01Z")
                            .put("ttlMs", 60_000);
                } else {
                    response.putObject("result").put("resultType", "complete").putArray("content");
                }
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
            var schema = JsonMapper.builderWithJackson2Defaults()
                    .build()
                    .createObjectNode()
                    .put("type", "object");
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
                    ds,
                    cipher,
                    new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                    true,
                    new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                            true, false, false),
                    new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Capabilities(true));
            var original = loader.load();
            var equivalentNextGeneration = loader.load();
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
            var oauth = UpstreamTestAccess.oauthTokenProvider(
                    ApacheHttpTestClients.bounded(client), Duration.ofSeconds(5), 65536, 0, target);
            var upstream = UpstreamTestAccess.mcpClient(
                    ApacheHttpTestClients.bounded(client),
                    Duration.ofSeconds(5),
                    65536,
                    target,
                    oauth,
                    PlatformRuntimeMetrics.disabled(),
                    TelemetryTracer.disabled(),
                    new icu.funkye.clever.governance.GatewayGovernanceService(
                            new icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore(ds)));
            var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
            var params = JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
            params.putObject("arguments");
            McpSnapshotAccess stable = r -> new McpSnapshotAccess.View(original, Principal.bootstrap());
            var generation = new AtomicReference<>(original);
            McpSnapshotAccess auditedAccess = r -> new McpSnapshotAccess.View(generation.get(), Principal.bootstrap());
            var auditRecords = new ArrayList<AuditRecord>();
            AuditTrailStore auditStore = (AuditTrailStore) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {AuditTrailStore.class}, (p, m, a) -> {
                        if (m.getName().equals("append")) {
                            auditRecords.add((AuditRecord) a[0]);
                            return null;
                        }
                        throw new AssertionError(m.getName());
                    });
            CleverPlugin refreshDuringHook = new CleverPlugin() {
                public String name() {
                    return "audit-generation-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.MCP_PRE_REQUEST);
                }

                public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                    generation.set(equivalentNextGeneration);
                    return PluginDecision.allow(null);
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(refreshDuringHook)),
                    new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                var delegate = new RegistryMcpGatewayService(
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
                        auditedAccess);
                var audit = new DataPlaneAuditService(
                        new AuditTrailService(auditStore, null), new DataPlaneAuditSettings(true));
                var handler = new McpGatewayHandler(
                        new AuditedMcpGatewayService(delegate, audit, null),
                        null,
                        true,
                        null,
                        null,
                        PlatformRuntimeMetrics.disabled(),
                        pipeline,
                        auditedAccess);
                for (String method : List.of("tools/list", "tools/call")) {
                    generation.set(original);
                    var response = handler.handle(rpcRequest(method));
                    assertThat(JsonMapper.builderWithJackson2Defaults()
                                    .build()
                                    .readTree(response.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32003);
                }
                assertThat(calls).hasValue(0);
                audit.close();
                assertThat(auditRecords).hasSize(2).allMatch(record -> !record.success());
            }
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
            var changedPolicy = new JdbcCompositeSnapshotLoader.Snapshot(
                    original.authentication(),
                    original.catalog(),
                    new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot(
                            original.pluginPolicy().capabilities(),
                            new icu.funkye.clever.plugins.PluginRuntimeStore.Snapshot(
                                    true,
                                    Map.of("snapshot-pre-fence", icu.funkye.clever.plugins.PluginMode.ENFORCE),
                                    99),
                            List.of(),
                            List.of()),
                    original.governancePolicy());
            CleverPlugin enablePolicy = new CleverPlugin() {
                public String name() {
                    return "snapshot-pre-fence";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    current.set(changedPolicy);
                    return PluginDecision.allow(context.arguments());
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(enablePolicy)),
                    new PluginExecutionSettings(Duration.ofSeconds(1)))) {
                McpSnapshotAccess changingPolicy =
                        r -> new McpSnapshotAccess.View(current.get(), Principal.bootstrap());
                var fenced = new RegistryMcpGatewayService(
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
                        changingPolicy);
                assertThatThrownBy(() -> fenced.callTool("echo", params, request))
                        .isInstanceOf(McpServiceException.class);
                assertThat(calls).hasValue(1);
            }
            current.set(original);
            CleverPlugin retry = new CleverPlugin() {
                public String name() {
                    return "snapshot-retry-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public ToolRetryDirective onToolRetry(
                        ToolPostInvokeContext context, int attempt, tools.jackson.databind.JsonNode config) {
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
                        ToolPostInvokeContext context, int attempt, tools.jackson.databind.JsonNode config) {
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
            current.set(original);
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
                var handler = new McpGatewayHandler(
                        retrying, null, true, null, null, PlatformRuntimeMetrics.disabled(), pipeline, changing);
                var response = handler.handle(rpcRequest("tools/call"));
                assertThat(JsonMapper.builderWithJackson2Defaults()
                                .build()
                                .readTree(response.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32003);
                assertThat(calls).hasValue(4); // first dispatch succeeded; retry's fresh generation rejected it
            }
            var retryChosen = new java.util.concurrent.CountDownLatch(1);
            CleverPlugin delayedRetry = new CleverPlugin() {
                public String name() {
                    return "snapshot-interrupt-retry-test";
                }

                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_POST_INVOKE);
                }

                public ToolRetryDirective onToolRetry(ToolPostInvokeContext context, int attempt, JsonNode config) {
                    retryChosen.countDown();
                    return ToolRetryDirective.retryAfter(30_000);
                }
            };
            try (var pipeline = new PluginPipeline(
                    new PluginRegistry(true, List.of(delayedRetry)),
                    new PluginExecutionSettings(Duration.ofSeconds(1)))) {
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
                        stable);
                var failure = new AtomicReference<Throwable>();
                var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
                Thread caller = new Thread(() -> {
                    try {
                        retrying.callTool("echo", params, request);
                    } catch (Throwable caught) {
                        failure.set(caught);
                        interrupted.set(Thread.currentThread().isInterrupted());
                    }
                });
                caller.start();
                assertThat(retryChosen.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isTrue();
                long sleepDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (java.util.Arrays.stream(caller.getStackTrace())
                                .noneMatch(frame -> frame.getClassName().equals("java.lang.Thread")
                                        && frame.getMethodName().equals("sleep"))
                        && System.nanoTime() < sleepDeadline) Thread.onSpinWait();
                boolean sleeping = java.util.Arrays.stream(caller.getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals("java.lang.Thread")
                                && frame.getMethodName().equals("sleep"));
                caller.interrupt();
                caller.join(5000);
                assertThat(sleeping).as("caller reached retry sleep").isTrue();
                assertThat(caller.isAlive()).isFalse();
                assertThat(interrupted).isTrue();
                assertThat(failure.get()).isInstanceOf(McpServiceException.class);
                var data = ((McpServiceException) failure.get()).data();
                assertThat(data.path("prior_attempt_completed").asBoolean()).isTrue();
                assertThat(data.path("latest_attempt_outcome").asText()).isEqualTo("not_dispatched");
                assertThat(data.path("retryable").asBoolean(true)).isFalse();
                assertThat(calls).hasValue(5);
            }
            taskResponse.set(true);
            AtomicInteger taskWrites = new AtomicInteger();
            TaskStore failingTaskStore = (TaskStore)
                    Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {TaskStore.class}, (p, m, a) -> {
                        if (m.getName().equals("available")) return true;
                        if (m.getName().equals("create")) {
                            taskWrites.incrementAndGet();
                            throw new java.sql.SQLException("private-task-secret");
                        }
                        throw new AssertionError("unexpected task store access: " + m.getName());
                    });
            var taskAware = new RegistryMcpGatewayService(
                    noReads,
                    upstream,
                    failingTaskStore,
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
            var taskRequestBody =
                    JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
            var taskParams = params.deepCopy();
            taskParams
                    .putObject("_meta")
                    .putObject("io.modelcontextprotocol/clientCapabilities")
                    .putObject("extensions")
                    .putObject("io.modelcontextprotocol/tasks");
            taskRequestBody.set("params", taskParams);
            var taskRequest = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of(),
                    JsonMapper.builderWithJackson2Defaults().build().writeValueAsBytes(taskRequestBody),
                    null);
            try {
                taskAware.callTool("echo", taskParams, taskRequest);
                throw new AssertionError("task binding failure expected");
            } catch (McpServiceException failure) {
                assertThat(failure.data().path("task_binding_outcome").asText()).isEqualTo("unknown");
                assertThat(failure.data().path("response_received").asBoolean()).isTrue();
                assertThat(failure.data().path("retryable").asBoolean(true)).isFalse();
                assertThat(failure.getMessage()).doesNotContain("private-task-secret", "private-upstream-task");
            }
            assertThat(taskWrites).hasValue(1);
            assertThat(calls).hasValue(6);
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
        var schema = JsonMapper.builderWithJackson2Defaults()
                .build()
                .createObjectNode()
                .put("type", "object");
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
        var loader = new JdbcCompositeSnapshotLoader(
                ds,
                cipher,
                new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                true,
                new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                        false, false, false));
        var composite = loader.load();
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
        var firstList = svc.listTools(request);
        assertThat(firstList).hasSize(1);
        var echo = (tools.jackson.databind.node.ObjectNode) firstList.get(0);
        echo.put("name", "mutated");
        ((tools.jackson.databind.node.ObjectNode) echo.get("inputSchema")).put("type", "array");
        var nextList = svc.listTools(request);
        assertThat(nextList.get(0).path("name").asText()).isEqualTo("echo");
        assertThat(nextList.get(0).path("inputSchema").path("type").asText()).isEqualTo("object");
        var listReads = new AtomicInteger();
        var expiresBeforeReturn = service(noReads, tasks, ignored -> {
            if (listReads.incrementAndGet() == 2) throw new BoundedSnapshot.SnapshotUnavailableException();
            return new McpSnapshotAccess.View(composite, principal);
        });
        assertThatThrownBy(() -> expiresBeforeReturn.listTools(request))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        var unavailable = service(noReads, tasks, ignored -> {
            throw new BoundedSnapshot.SnapshotUnavailableException();
        });
        assertThatThrownBy(() -> unavailable.listTools(request))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);

        // Every refreshed listing must still check both access boundaries, even for an administrator.
        try (var connection = ds.getConnection();
                var sql = connection.createStatement()) {
            for (String mutation : List.of(
                    "UPDATE clever_tool SET visibility='private', owner_id='someone-else' WHERE id='t'",
                    "UPDATE clever_gateway SET visibility='private', owner_id='someone-else' WHERE id='g'",
                    "UPDATE clever_tool SET enabled=FALSE WHERE id='t'",
                    "UPDATE clever_gateway SET enabled=FALSE WHERE id='g'",
                    "UPDATE clever_gateway SET gateway_mode='direct_proxy' WHERE id='g'")) {
                assertThat(sql.executeUpdate(mutation)).as(mutation).isOne();
                var restricted = new McpSnapshotAccess.View(loader.load(), principal);
                assertThat(service(noReads, tasks, ignored -> restricted).listTools(request))
                        .as(mutation)
                        .isEmpty();
                sql.executeUpdate(
                        "UPDATE clever_tool SET visibility='public', owner_id=NULL, enabled=TRUE WHERE id='t'");
                sql.executeUpdate(
                        "UPDATE clever_gateway SET visibility='public', owner_id=NULL, enabled=TRUE, gateway_mode='catalog' WHERE id='g'");
            }
        }
        var restored = new McpSnapshotAccess.View(loader.load(), principal);
        assertThat(service(noReads, tasks, ignored -> restored).listTools(request))
                .hasSize(1);

        // The plugin sees the initial identity; a later generation must not be silently
        // substituted for the catalog that follows that policy decision.
        jdbc.deleteGateway("g");
        var next = new JdbcCompositeSnapshotLoader(
                        ds,
                        cipher,
                        new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                        true,
                        new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                                false, false, false))
                .load();
        var current = new AtomicReference<>(composite);
        var currentPrincipal = new AtomicReference<>(principal);
        var observedSubject = new AtomicReference<String>();
        var mutate = new java.util.concurrent.atomic.AtomicBoolean();
        var revoke = new java.util.concurrent.atomic.AtomicBoolean();
        CleverPlugin plugin = new CleverPlugin() {
            public String name() {
                return "generation-test";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.MCP_PRE_REQUEST);
            }

            public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                observedSubject.set(context.subject());
                if (mutate.get()) current.set(next);
                if (revoke.get()) currentPrincipal.set(Principal.anonymous());
                return PluginDecision.allow(null);
            }
        };
        try (var pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            McpSnapshotAccess changing = r -> new McpSnapshotAccess.View(current.get(), currentPrincipal.get());
            var handler = new McpGatewayHandler(
                    service(noReads, tasks, changing),
                    null,
                    true,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    pipeline,
                    changing);
            var stableResponse = handler.handle(rpcRequest("tools/list"));
            assertThat(stableResponse.status()).isEqualTo(200);
            var json = JsonMapper.builderWithJackson2Defaults().build();
            assertThat(json.readTree(stableResponse.body()).path("result").path("tools"))
                    .hasSize(1);
            assertThat(observedSubject.get()).isEqualTo(principal.subject());
            var unsafeBindings = new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot(
                    new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                            false, true, false),
                    null,
                    List.of(new icu.funkye.clever.plugins.ToolPluginBindingStore.Binding(
                            "binding",
                            "team",
                            "*",
                            "missing",
                            icu.funkye.clever.plugins.PluginMode.ENFORCE,
                            1,
                            "{}",
                            null,
                            1,
                            "actor",
                            1,
                            "actor",
                            1)),
                    List.of());
            current.set(new JdbcCompositeSnapshotLoader.Snapshot(
                    composite.authentication(), composite.catalog(), unsafeBindings));
            observedSubject.set(null);
            assertThat(handler.handle(rpcRequest("tools/list")).status()).isEqualTo(200);
            assertThat(observedSubject.get()).isEqualTo(principal.subject());
            var unavailableRuntime = new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot(
                    new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                            true, true, false),
                    null,
                    unsafeBindings.toolBindings(),
                    List.of());
            current.set(new JdbcCompositeSnapshotLoader.Snapshot(
                    composite.authentication(), composite.catalog(), unavailableRuntime));
            observedSubject.set(null);
            assertThat(handler.handle(rpcRequest("tools/list")).status()).isEqualTo(503);
            assertThat(observedSubject.get()).isNull();
            current.set(composite);
            mutate.set(true);
            for (String method : List.of("tools/list", "tools/call")) {
                current.set(composite);
                var response = handler.handle(rpcRequest(method));
                assertThat(response.status()).isEqualTo(200);
                assertThat(json.readTree(response.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32003);
                assertThat(observedSubject.get()).isEqualTo(principal.subject());
            }
            mutate.set(false);
            revoke.set(true);
            current.set(composite);
            currentPrincipal.set(principal);
            var revoked = handler.handle(rpcRequest("tools/list"));
            assertThat(json.readTree(revoked.body()).path("error").path("code").asInt())
                    .isEqualTo(-32003);
            assertThat(observedSubject.get()).isEqualTo(principal.subject());
        }
        var postCalls = new AtomicInteger();
        CleverPlugin observer = new CleverPlugin() {
            public String name() {
                return "agent-post-observer";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.AGENT_POST_INVOKE);
            }

            public PluginDecision onAgentPostInvoke(icu.funkye.clever.plugins.AgentPostInvokeContext context) {
                postCalls.incrementAndGet();
                return PluginDecision.allow(context.response());
            }
        };
        var postExpired = new java.util.concurrent.atomic.AtomicBoolean();
        McpSnapshotAccess postAccess = ignored -> {
            if (postExpired.get()) throw new BoundedSnapshot.SnapshotUnavailableException();
            return new McpSnapshotAccess.View(composite, principal);
        };
        var agent = new icu.funkye.clever.a2a.A2AAgentRecord(
                "a",
                "agent",
                "http://127.0.0.1:1",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                null,
                List.of(),
                2000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        try (var postPipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(observer)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            var postService = new RegistryMcpGatewayService(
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
                    null,
                    new McpAppsPolicy(false),
                    postPipeline,
                    false,
                    false,
                    null,
                    postAccess);
            var completed = JsonMapper.builderWithJackson2Defaults()
                    .build()
                    .createObjectNode()
                    .put("ok", true);
            postService.observeAgentPostSafely(
                    agent, completed, true, request.withPrincipal(principal), "model", composite.pluginPolicy());
            assertThat(postCalls).hasValue(1);
            postExpired.set(true);
            postService.observeAgentPostSafely(
                    agent, completed, true, request.withPrincipal(principal), "model", composite.pluginPolicy());
            assertThat(postCalls).hasValue(1);
            assertThat(completed.path("ok").asBoolean()).isTrue();
        }
        var freshReads = new AtomicInteger();
        McpSnapshotAccess expires = r -> {
            if (freshReads.incrementAndGet() > 1) throw new BoundedSnapshot.SnapshotUnavailableException();
            return new McpSnapshotAccess.View(composite, principal);
        };
        var expiredHandler = new McpGatewayHandler(
                service(noReads, tasks, expires),
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                expires);
        assertThat(expiredHandler.handle(rpcRequest("tools/list")).status()).isEqualTo(503);
        var unsupported = new McpGatewayHandler(
                McpGatewayService.empty(JsonMapper.builderWithJackson2Defaults().build()),
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                r -> new McpSnapshotAccess.View(composite, principal));
        for (String method : List.of("tools/list", "tools/call")) {
            var response = unsupported.handle(rpcRequest(method));
            assertThat(JsonMapper.builderWithJackson2Defaults()
                            .build()
                            .readTree(response.body())
                            .path("error")
                            .path("code")
                            .asInt())
                    .isEqualTo(-32603);
        }
    }

    private static GatewayRequest rpcRequest(String method) throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var rpc = json.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method);
        var params = rpc.putObject("params");
        if ("tools/call".equals(method)) {
            params.put("name", "echo");
            params.putObject("arguments");
        }
        var meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        Map<String, List<String>> headers = new LinkedHashMap<>(Map.of(
                "content-type", List.of("application/json"),
                "accept", List.of("application/json, text/event-stream"),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of(method)));
        if ("tools/call".equals(method)) headers.put("mcp-name", List.of("echo"));
        return new GatewayRequest("POST", "/mcp", "", headers, json.writeValueAsBytes(rpc), null);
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
