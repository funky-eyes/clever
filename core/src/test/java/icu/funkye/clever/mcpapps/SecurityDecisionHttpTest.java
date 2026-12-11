package icu.funkye.clever.mcpapps;

import icu.funkye.clever.audit.*;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.mcp.*;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.plugins.*;
import icu.funkye.clever.ratelimit.*;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.VirtualServerMcpHandler;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityDecisionHttpTest {
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String VERSION = McpGatewayHandler.PROTOCOL_VERSION;
    private static final String PING =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                    + VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    private static final Map<String, List<String>> MCP_HEADERS =
            Map.of("Accept", List.of("application/json, text/event-stream"), "Mcp-Protocol-Version", List.of(VERSION));

    @Test
    void localDenialsAndBuiltInRateLimitsAreClassifiedOnceWithoutChangingWireBehavior() throws Exception {
        var db = new JdbcDataSource();
        db.setURL(
                "jdbc:h2:mem:security_decisions_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        var viewer = identities.createUser("private-viewer", null, null, "hash", false, List.of());
        var owner = identities.createUser("private-owner", null, null, "hash", false, List.of());
        var jwt = new LocalJwtService(Optional.of("security-decisions-session-secret-for-tests"));
        var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
        var auth = new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(db), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String token = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();
        var auditStore = new JdbcAuditTrailStore(db);
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var registry = new JdbcRegistryStore(db, cipher);
        var tasks = new JdbcTaskStore(db, cipher);
        var servers = new JdbcServerStore(db);
        var server = new ServerRecord(
                "server-1",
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
                1L,
                1L,
                1L);
        servers.create(server);
        servers.create(new ServerRecord(
                "server-private",
                "private-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                owner.id(),
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                1L));
        var apps = new McpAppsPolicy(true);
        var catalog = new JdbcLocalCatalogStore(db, cipher);
        catalog.createResource(new LocalResourceRecord(
                "hidden-resource",
                "ui://hidden",
                "hidden-resource",
                null,
                McpAppsPolicy.RESOURCE_MIME_TYPE,
                "<p>private page</p>",
                null,
                true,
                Visibility.PRIVATE,
                null,
                owner.id(),
                1L,
                1L,
                1L));
        catalog.createResource(new LocalResourceRecord(
                "public-resource",
                "ui://public",
                "public-resource",
                null,
                McpAppsPolicy.RESOURCE_MIME_TYPE,
                "<p>public page</p>",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1L,
                1L,
                1L));
        var exactServer = new ServerRecord(
                "server-exact",
                "exact",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of("hidden-resource", "public-resource"),
                Set.of(),
                1L,
                1L,
                1L);
        servers.create(exactServer);
        var rateStore = new ReplicaRateLimitStore();
        var limiter = new DistributedRateLimitPlugin(
                new RateLimitSettings(true, 1, Duration.ofMinutes(1), RateLimitScope.GLOBAL), rateStore);
        CleverPlugin untrusted = new CleverPlugin() {
            public String name() {
                return "untrusted-rate-claim";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.MCP_PRE_REQUEST);
            }

            public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                return PluginDecision.rateLimit("pretend quota");
            }
        };
        try (var untrustedPipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(untrusted)),
                        new PluginExecutionSettings(Duration.ofSeconds(2), 4));
                var queue = new DataPlaneAuditService(
                        new AuditTrailService(auditStore, identities), new DataPlaneAuditSettings(false));
                var pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(limiter)),
                        new PluginExecutionSettings(Duration.ofSeconds(2), 4))) {
            var security = new SecurityAuditService(queue, true, false);
            var plainService = new RegistryMcpGatewayService(registry, null, tasks);
            var scopedService = new RegistryMcpGatewayService(
                    registry,
                    null,
                    tasks,
                    servers,
                    server,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    apps,
                    pipeline);
            var exactService = new RegistryMcpGatewayService(
                    registry,
                    null,
                    tasks,
                    servers,
                    exactServer,
                    catalog,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    apps,
                    PluginPipeline.disabled());
            var router = new Router();
            router.post(
                    "/mcp/exact",
                    security.authentication(
                            SecurityAuditService.Operation.MCP, new McpGatewayHandler(exactService, auth, true)));
            router.post(
                    "/mcp/permission",
                    security.authentication(
                            SecurityAuditService.Operation.MCP, new McpGatewayHandler(plainService, auth, true)));
            router.post(
                    "/mcp/limit",
                    security.authentication(
                            SecurityAuditService.Operation.MCP,
                            new McpGatewayHandler(
                                    plainService,
                                    auth,
                                    true,
                                    null,
                                    null,
                                    PlatformRuntimeMetrics.disabled(),
                                    pipeline)));
            router.post(
                    "/mcp/untrusted",
                    security.authentication(
                            SecurityAuditService.Operation.MCP,
                            new McpGatewayHandler(
                                    plainService,
                                    auth,
                                    true,
                                    null,
                                    null,
                                    PlatformRuntimeMetrics.disabled(),
                                    untrustedPipeline)));
            router.post(
                    "/servers/{id}/mcp",
                    security.authentication(
                            SecurityAuditService.Operation.MCP,
                            new VirtualServerMcpHandler(servers, registry, null, tasks, auth, true, null)));
            new AppBridgeApi(
                            auth,
                            servers,
                            apps,
                            new AppBridgeSessionService(
                                    apps, new JdbcAppBridgeSessionStore(db), Duration.ofMinutes(15)),
                            selected -> "server-exact".equals(selected.id()) ? exactService : scopedService)
                    .register(router, security);
            try (var http = new NettyHttp1TestServer(router)) {
                String deniedMcp = null;
                String deniedApp = null;
                for (String uri : List.of("ui://hidden", "ui://absent", "ui://public")) {
                    var rpc = JSON.createObjectNode()
                            .put("jsonrpc", "2.0")
                            .put("id", 21)
                            .put("method", "resources/read");
                    var params = rpc.putObject("params").put("uri", uri);
                    params.putObject("_meta")
                            .put("io.modelcontextprotocol/protocolVersion", VERSION)
                            .putObject("io.modelcontextprotocol/clientCapabilities");
                    var headers = new HashMap<>(MCP_HEADERS);
                    headers.put("Mcp-Method", List.of("resources/read"));
                    headers.put("Mcp-Name", List.of(uri));
                    var read = http.post("/mcp/exact", token, rpc.toString(), headers);
                    var open = http.post(
                            "/appbridge/sessions",
                            token,
                            JSON.createObjectNode()
                                    .put("serverId", "server-exact")
                                    .put("resourceUri", uri)
                                    .toString(),
                            Map.of("Mcp-Session-Id", List.of("exact-host")));
                    assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
                    if ("ui://public".equals(uri)) {
                        assertThat(JSON.readTree(read.body()).has("result")).isTrue();
                        assertThat(open.statusCode()).as(open.body()).isEqualTo(201);
                    } else {
                        assertThat(JSON.readTree(read.body())
                                        .path("error")
                                        .path("code")
                                        .asInt())
                                .isEqualTo(-32602);
                        assertThat(open.statusCode()).isEqualTo(404);
                        if (deniedMcp != null) {
                            assertThat(read.body()).isEqualTo(deniedMcp.replace("ui://hidden", uri));
                            assertThat(open.body()).isEqualTo(deniedApp.replace("ui://hidden", uri));
                        }
                        deniedMcp = read.body();
                        deniedApp = open.body();
                    }
                }

                String call =
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"secret-tool\",\"arguments\":{},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                + VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
                var callHeaders = new java.util.HashMap<>(MCP_HEADERS);
                callHeaders.put("Mcp-Method", List.of("tools/call"));
                callHeaders.put("Mcp-Name", List.of("secret-tool"));
                var denied = http.post("/mcp/permission", token, call, callHeaders);
                assertThat(denied.statusCode()).as(denied.body()).isEqualTo(200);
                assertThat(JSON.readTree(denied.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32003);
                String appCall =
                        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"secret-tool\"}}";
                assertThat(http.post("/appbridge/sessions/unknown/rpc", token, appCall)
                                .statusCode())
                        .isEqualTo(403);
                var pingHeaders = new java.util.HashMap<>(MCP_HEADERS);
                pingHeaders.put("Mcp-Method", List.of("tools/list"));
                assertThat(http.post("/mcp/limit", token, PING, pingHeaders).statusCode())
                        .isEqualTo(200);
                var spoofed = http.post("/mcp/untrusted", token, PING, pingHeaders);
                assertThat(spoofed.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(spoofed.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32004);
                for (String serverId : List.of("server-private", "server-missing")) {
                    assertThat(http.post("/servers/" + serverId + "/mcp", token, PING, pingHeaders)
                                    .statusCode())
                            .isEqualTo(404);
                }
                var limited = http.post("/mcp/limit", token, PING, pingHeaders);
                assertThat(limited.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(limited.body())
                                .path("error")
                                .path("code")
                                .asInt())
                        .isEqualTo(-32004);
                String notification =
                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                + VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
                var notificationHeaders = new java.util.HashMap<>(MCP_HEADERS);
                notificationHeaders.put("Mcp-Method", List.of("notifications/progress"));
                assertThat(http.post("/mcp/limit", token, notification, notificationHeaders)
                                .statusCode())
                        .isEqualTo(202);
                var appLimited = http.post(
                        "/appbridge/sessions",
                        token,
                        "{\"serverId\":\"server-1\",\"resourceUri\":\"ui://private\"}",
                        Map.of("Mcp-Session-Id", List.of("host-session-secret")));
                assertThat(appLimited.statusCode()).isEqualTo(403);
                for (String serverId : List.of("server-private", "server-missing")) {
                    var hidden = http.post(
                            "/appbridge/sessions",
                            token,
                            "{\"serverId\":\"" + serverId + "\",\"resourceUri\":\"ui://private\"}",
                            Map.of("Mcp-Session-Id", List.of("host-session-secret")));
                    assertThat(hidden.statusCode()).isEqualTo(404);
                }
            }
        } finally {
            rateStore.close();
        }
        var events = auditStore.search(new AuditQuery(null, null, "security_event", null, null, null, null, 20, 0));
        assertThat(events).hasSize(9);
        assertThat(events)
                .filteredOn(e -> e.contextJson().contains("access_denied"))
                .hasSize(6);
        assertThat(events)
                .filteredOn(e -> e.contextJson().contains("quota_exceeded"))
                .hasSize(3);
        assertThat(events).filteredOn(e -> e.resourceName().equals("mcp")).hasSize(5);
        assertThat(events).filteredOn(e -> e.resourceName().equals("appbridge")).hasSize(4);
        assertThat(events).allSatisfy(e -> assertThat(e.contextJson()).doesNotContain("http_status"));
        assertThat(events.toString())
                .doesNotContain(
                        token, "private-viewer", "secret-tool", "host-session-secret", "ui://hidden", "exact-host");
        try (var connection = db.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }
}
