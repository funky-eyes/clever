package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.VirtualServerMcpHandler;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.*;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class McpJdbcRequestProbeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String PROTOCOL = "2026-07-28";

    @Test
    void probeCountsExecutedStatementsNotPreparationAndHandlesReusedConnections() throws Exception {
        var raw = new JdbcDataSource();
        raw.setURL("jdbc:h2:mem:probe_self_" + UUID.randomUUID());
        var probe = new JdbcRequestProbe(raw);
        try (var connection = probe.dataSource().getConnection();
                var statement = connection.createStatement();
                var prepared = connection.prepareStatement("SELECT 1")) {
            probe.start();
            statement.execute("SELECT 1");
            prepared.executeQuery().close();
            connection.commit();
            assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 2, 1));
            probe.start();
            assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
        }
    }

    @Test
    void realMcpRequestsCountJdbcAcrossNettyThreadsForBothCredentialTypes() throws Exception {
        var raw = new JdbcDataSource();
        raw.setURL("jdbc:h2:mem:mcp_probe_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var probe = new JdbcRequestProbe(raw);
        var ds = probe.dataSource();
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        var user = identities.createUser("probe-admin", null, null, "hash", true, List.of());
        var jwt = new LocalJwtService(Optional.of("mcp-jdbc-probe-secret-at-least-32-characters"));
        var sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        var tokens = new JdbcApiTokenStore(ds);
        var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        long now = Instant.now().getEpochSecond();
        String session = sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600)
                .token();
        var apiToken = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                user.id(),
                "probe",
                Set.of("tools.read", "tools.execute", "servers.use"),
                Set.of(),
                false,
                now,
                now + 3600,
                null);
        tokens.create(apiToken);
        String api = jwt.issueApiToken(apiToken);

        var calls = new AtomicInteger();
        HttpServer upstreamServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreamServer.createContext("/mcp", exchange -> {
            try {
                calls.incrementAndGet();
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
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
            String url = "http://127.0.0.1:" + upstreamServer.getAddress().getPort() + "/mcp";
            var registry = new JdbcRegistryStore(ds, SecretCipher.fromBase64(Optional.empty()));
            var gateway = new GatewayRecord(
                    "g1",
                    "gateway",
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
                    1L,
                    1L,
                    2L,
                    1,
                    0,
                    0);
            var tool = new ToolRecord(
                    "t1",
                    "g1",
                    "echo",
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    3L);
            registry.createGateway(gateway);
            registry.replaceSnapshot("g1", List.of(tool), List.of(), List.of());
            var serverStore = new JdbcServerStore(ds);
            serverStore.create(new ServerRecord(
                    "server-1",
                    "server",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of("t1"),
                    Set.of(),
                    Set.of(),
                    1L,
                    1L,
                    1L));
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
            var tasks = (TaskStore) Proxy.newProxyInstance(
                    TaskStore.class.getClassLoader(), new Class<?>[] {TaskStore.class}, (ignored, method, args) -> {
                        if (method.getName().equals("available")) return false;
                        throw new AssertionError("Unexpected task operation: " + method.getName());
                    });
            var service = new RegistryMcpGatewayService(registry, upstream, tasks);
            var router = new Router();
            router.post("/mcp", new McpGatewayHandler(service, auth, true));
            try (var netty = new NettyHttp1TestServer(router)) {
                for (String credential : List.of(session, api)) {
                    for (String method : List.of("tools/list", "tools/call")) {
                        var params = JSON.createObjectNode();
                        if (method.equals("tools/call")) {
                            params.put("name", "echo");
                            params.putObject("arguments");
                        }
                        params.putObject("_meta")
                                .put("io.modelcontextprotocol/protocolVersion", PROTOCOL)
                                .putObject("io.modelcontextprotocol/clientCapabilities");
                        var rpc = JSON.createObjectNode()
                                .put("jsonrpc", "2.0")
                                .put("id", 1)
                                .put("method", method);
                        rpc.set("params", params);
                        var headers = new LinkedHashMap<String, List<String>>();
                        headers.put("Accept", List.of("application/json, text/event-stream"));
                        headers.put("MCP-Protocol-Version", List.of(PROTOCOL));
                        headers.put("Mcp-Method", List.of(method));
                        if (method.equals("tools/call")) headers.put("Mcp-Name", List.of("echo"));
                        probe.start();
                        var response = netty.post("/mcp", credential, rpc.toString(), headers);
                        var counts = probe.stop();
                        System.out.printf(
                                "jdbc-probe auth=%s method=%s connections=%d executions=%d commits=%d%n",
                                credential.equals(session) ? "session" : "api-token",
                                method,
                                counts.connections(),
                                counts.executions(),
                                counts.commits());
                        assertThat(response.statusCode()).isEqualTo(200);
                        assertThat(JSON.readTree(response.body()).has("result"))
                                .as(response.body())
                                .isTrue();
                        assertThat(counts.executions())
                                .as("%s JDBC executions", method)
                                .isPositive();
                        assertThat(counts.connections()).isPositive();
                    }
                }
                assertThat(calls).hasValue(2);
            }
            var snapshot = new JdbcCompositeSnapshotLoader(
                            ds,
                            SecretCipher.fromBase64(Optional.empty()),
                            new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                            true,
                            new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                                    false, false, false),
                            new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Capabilities(true))
                    .load();
            var expiry = new java.util.concurrent.atomic.AtomicBoolean();
            var accessCalls = new AtomicInteger();
            var expireAt = new AtomicInteger(Integer.MAX_VALUE);
            var switchAt = new AtomicInteger(Integer.MAX_VALUE);
            var changedSnapshot =
                    new java.util.concurrent.atomic.AtomicReference<JdbcCompositeSnapshotLoader.Snapshot>();
            McpSnapshotAccess access = r -> {
                int attempt = accessCalls.incrementAndGet();
                if (expiry.get() || attempt == expireAt.get()) throw new BoundedSnapshot.SnapshotUnavailableException();
                var generation = attempt >= switchAt.get() ? changedSnapshot.get() : snapshot;
                return new McpSnapshotAccess.View(
                        generation, auth.authenticateMcpSnapshot(r, generation.authentication()));
            };
            var snapshotService = new RegistryMcpGatewayService(
                    registry,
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
                    access);
            var snapshotRouter = new Router();
            snapshotRouter.post(
                    "/mcp",
                    new McpGatewayHandler(
                            snapshotService,
                            auth,
                            true,
                            null,
                            null,
                            PlatformRuntimeMetrics.disabled(),
                            PluginPipeline.disabled(),
                            access));
            snapshotRouter.post(
                    "/servers/{id}/mcp",
                    new VirtualServerMcpHandler(
                            serverStore,
                            registry,
                            upstream,
                            tasks,
                            auth,
                            true,
                            null,
                            null,
                            null,
                            null,
                            null,
                            PlatformRuntimeMetrics.disabled(),
                            null,
                            new McpAppsPolicy(false),
                            PluginPipeline.disabled(),
                            null,
                            access));
            try (var netty = new NettyHttp1TestServer(snapshotRouter)) {
                for (String credential : List.of(session, api)) {
                    for (String method : List.of("tools/list", "tools/call")) {
                        var params = JSON.createObjectNode();
                        if (method.equals("tools/call")) {
                            params.put("name", "echo");
                            params.putObject("arguments");
                        }
                        params.putObject("_meta")
                                .put("io.modelcontextprotocol/protocolVersion", PROTOCOL)
                                .putObject("io.modelcontextprotocol/clientCapabilities");
                        var rpc = JSON.createObjectNode()
                                .put("jsonrpc", "2.0")
                                .put("id", 1)
                                .put("method", method);
                        rpc.set("params", params);
                        var headers = new LinkedHashMap<String, List<String>>();
                        headers.put("Accept", List.of("application/json, text/event-stream"));
                        headers.put("MCP-Protocol-Version", List.of(PROTOCOL));
                        headers.put("Mcp-Method", List.of(method));
                        if (method.equals("tools/call")) headers.put("Mcp-Name", List.of("echo"));
                        probe.start();
                        var response = netty.post("/mcp", credential, rpc.toString(), headers);
                        var counts = probe.stop();
                        assertThat(response.statusCode()).isEqualTo(200);
                        assertThat(JSON.readTree(response.body()).has("result"))
                                .as(response.body())
                                .isTrue();
                        if (credential.equals(session)) {
                            assertThat(counts).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                        } else {
                            assertThat(counts.connections()).isPositive();
                            assertThat(counts.executions()).isPositive();
                            assertThat(counts.commits()).isZero();
                        }
                        probe.start();
                        var virtual = netty.post("/servers/server-1/mcp", credential, rpc.toString(), headers);
                        var virtualCounts = probe.stop();
                        assertThat(virtual.statusCode()).isEqualTo(200);
                        assertThat(JSON.readTree(virtual.body()).has("result"))
                                .as(virtual.body())
                                .isTrue();
                        if (credential.equals(session)) {
                            assertThat(virtualCounts).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                        } else {
                            assertThat(virtualCounts.connections()).isPositive();
                            assertThat(virtualCounts.executions()).isPositive();
                            assertThat(virtualCounts.commits()).isZero();
                        }
                    }
                }
                var params = JSON.createObjectNode();
                params.putObject("_meta")
                        .put("io.modelcontextprotocol/protocolVersion", PROTOCOL)
                        .putObject("io.modelcontextprotocol/clientCapabilities");
                var rpc = JSON.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", 1)
                        .put("method", "tools/list");
                rpc.set("params", params);
                var headers = Map.of(
                        "Accept",
                        List.of("application/json, text/event-stream"),
                        "MCP-Protocol-Version",
                        List.of(PROTOCOL),
                        "Mcp-Method",
                        List.of("tools/list"));
                probe.start();
                var invalid = netty.post("/mcp", "invalid.token.value", rpc.toString(), headers);
                assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                assertThat(invalid.statusCode()).isEqualTo(401);
                accessCalls.set(0);
                expireAt.set(4);
                var callParams = JSON.createObjectNode().put("name", "echo");
                callParams.putObject("arguments");
                callParams
                        .putObject("_meta")
                        .put("io.modelcontextprotocol/protocolVersion", PROTOCOL)
                        .putObject("io.modelcontextprotocol/clientCapabilities");
                var call = JSON.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", 2)
                        .put("method", "tools/call");
                call.set("params", callParams);
                var callHeaders = Map.of(
                        "Accept",
                        List.of("application/json, text/event-stream"),
                        "MCP-Protocol-Version",
                        List.of(PROTOCOL),
                        "Mcp-Method",
                        List.of("tools/call"),
                        "Mcp-Name",
                        List.of("echo"));
                probe.start();
                var expiredDuringCall = netty.post("/mcp", session, call.toString(), callHeaders);
                assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                assertThat(expiredDuringCall.statusCode()).isEqualTo(503);
                assertThat(calls).hasValue(6);
                expiry.set(true);
                probe.start();
                var expired = netty.post("/mcp", session, rpc.toString(), headers);
                assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                assertThat(expired.statusCode()).isEqualTo(503);
                probe.start();
                var expiredVirtual = netty.post("/servers/server-1/mcp", session, rpc.toString(), headers);
                assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                assertThat(expiredVirtual.statusCode()).isEqualTo(503);
                assertThat(calls).hasValue(6);

                // A virtual Server removed after request authorization must not be used at dispatch.
                expiry.set(false);
                expireAt.set(Integer.MAX_VALUE);
                assertThat(serverStore.delete("server-1")).isTrue();
                changedSnapshot.set(new JdbcCompositeSnapshotLoader(
                                ds,
                                SecretCipher.fromBase64(Optional.empty()),
                                new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                                true,
                                new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(
                                        false, false, false),
                                new icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader.Capabilities(true))
                        .load());
                accessCalls.set(0);
                switchAt.set(4);
                probe.start();
                var removed = netty.post("/servers/server-1/mcp", session, call.toString(), callHeaders);
                assertThat(probe.stop()).isEqualTo(new JdbcRequestProbe.Counts(0, 0, 0));
                assertThat(removed.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(removed.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32003);
                assertThat(calls).hasValue(6);
            }
        } finally {
            upstreamServer.stop(0);
        }
    }
}
