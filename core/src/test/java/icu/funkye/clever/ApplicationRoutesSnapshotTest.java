package icu.funkye.clever;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.DirectProxySettings;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.HttpPostRequestContext;
import icu.funkye.clever.plugins.HttpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the actual production route assembly through Netty using an instrumented JDBC driver. */
class ApplicationRoutesSnapshotTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    // Several generation-change probes need a fresh publication within four seconds,
    // or three distinct commits within eight. Use their original 1.25 s cadence
    // independently of production defaults and keep the normal freshness limit.
    private static ProductionSnapshotSettings probeSettings(String mode) {
        return ProductionSnapshotSettings.from(Map.of(
                icu.funkye.clever.snapshot.ShadowSnapshotSettings.REFRESH_INTERVAL,
                "1250",
                ProductionSnapshotSettings.AUTHORIZATION_MODE,
                mode));
    }

    private static ApplicationRoutes.Routes refreshProbeRoutes(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle)
            throws Exception {
        return ApplicationRoutes.create(
                core,
                identity,
                gateway,
                plugins,
                lifecycle,
                DirectProxySettings.fromSystem(),
                SecurityAuditService.fromSystem(gateway.dataPlaneAudit()),
                probeSettings("memory"));
    }

    // These fixtures deliberately exercise immediate delegation revocation and JDBC failure signals.
    private static ApplicationRoutes.Routes liveDelegationRoutes(
            ApplicationComponents.Core core,
            ApplicationComponents.Identity identity,
            ApplicationComponents.Gateway gateway,
            ApplicationComponents.Plugins plugins,
            ApplicationLifecycle lifecycle,
            DirectProxySettings direct)
            throws Exception {
        return ApplicationRoutes.create(
                core,
                identity,
                gateway,
                plugins,
                lifecycle,
                direct,
                SecurityAuditService.fromSystem(gateway.dataPlaneAudit()),
                probeSettings("database"));
    }

    @Test
    void memoryModeUsesNoForegroundSqlForDelegatedToolsAndObservesRevocation() throws Exception {
        var driver = new ProbeDriver(
                "jdbc:h2:mem:mcp-memory-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        DriverManager.registerDriver(driver);
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                var result = response.putObject("result").put("resultType", "complete");
                if (request.path("method").asText().equals("tools/list")) {
                    result.put("ttlMs", 0)
                            .put("cacheScope", "private")
                            .putArray("tools")
                            .addObject()
                            .put("name", "remote")
                            .putObject("inputSchema")
                            .put("type", "object");
                } else {
                    result.putArray("content").addObject().put("type", "text").put("text", "memory-ok");
                }
                byte[] body = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config("jdbc:clever-probe:" + driver.rawUrl));
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var owner = identity.identities().createUser("memory-owner", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "delegated",
                    Set.of("tools.read", "tools.execute", "servers.use", "resources.read", "prompts.read"),
                    Set.of(),
                    false,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(token);
            String bearer = identity.jwt().issueApiToken(token);
            var restricted = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "read-only",
                    Set.of("tools.read", "servers.use"),
                    Set.of(),
                    false,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(restricted);
            var readOnly = identity.jwt().issueApiToken(restricted);
            var gatewayRecord = new GatewayRecord(
                    "mem-g",
                    "mem-gateway",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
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
                    "mem-t",
                    gatewayRecord.id(),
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
            core.store().createGateway(gatewayRecord);
            core.store()
                    .createGateway(new GatewayRecord(
                            "mem-direct",
                            "direct-gateway",
                            gatewayRecord.url(),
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
                            1L,
                            0,
                            0,
                            0,
                            icu.funkye.clever.registry.GatewayMode.DIRECT_PROXY));
            var resource = new icu.funkye.clever.registry.ResourceRecord(
                    "mem-r",
                    gatewayRecord.id(),
                    "test://mem",
                    "mem",
                    null,
                    "text/plain",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    1L);
            var prompt = new icu.funkye.clever.registry.PromptRecord(
                    "mem-p",
                    gatewayRecord.id(),
                    "mem-prompt",
                    null,
                    JSON.createArrayNode(),
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    1L);
            core.store().replaceSnapshot(gatewayRecord.id(), List.of(tool), List.of(resource), List.of(prompt));
            core.serverStore()
                    .create(new ServerRecord(
                            "mem-s",
                            "memory-server",
                            null,
                            null,
                            List.of(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            Set.of(tool.id()),
                            Set.of(resource.id()),
                            Set.of(prompt.id()),
                            1L,
                            1L,
                            1L));
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var routes = ApplicationRoutes.create(
                    core, identity, gateway, plugins, lifecycle, new DirectProxySettings(true, true));
            try (var http = new NettyHttp1TestServer(routes.router())) {
                awaitStatus(http, bearer, 200, 10);
                awaitListStatus(http, bearer, "resources/list", 200, 10);
                driver.measuring.set(true);
                assertThat(core.store().getGateway(gatewayRecord.id())).isPresent();
                assertThat(driver.executions.getAndSet(0)).isPositive();
                driver.traces.clear();
                for (String path : List.of("/mcp", "/servers/mem-s/mcp")) {
                    for (String method : List.of("tools/list", "tools/call", "resources/list", "prompts/list")) {
                        var result = post(http, path, bearer, method);
                        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                        assertThat(JSON.readTree(result.body()).has("result"))
                                .as(result.body())
                                .isTrue();
                        if (method.equals("tools/call"))
                            assertThat(result.body()).contains("memory-ok");
                        if (method.equals("tools/list"))
                            assertThat(result.body()).contains("echo");
                    }
                    var denied = post(http, path, readOnly, "tools/call");
                    assertThat(JSON.readTree(denied.body()).has("error"))
                            .as(denied.body())
                            .isTrue();
                    assertThat(denied.body()).doesNotContain("memory-ok");
                    assertThat(post(http, path, bearer + ".broken", "tools/call")
                                    .statusCode())
                            .isEqualTo(401);
                }
                assertThat(calls).hasValue(2);
                var direct = post(http, "/mcp", bearer, "tools/list", "mem-direct");
                assertThat(direct.body()).contains("remote");
                assertThat(calls).hasValue(3);
                driver.measuring.set(false);
                assertThat(driver.executions.get())
                        .as(
                                "MCP memory reads: %s",
                                driver.traces.stream().limit(1).toList())
                        .isZero();
                driver.failDatabaseStatements.set(true);
                try {
                    assertThat(post(http, bearer, "tools/call").body()).contains("memory-ok");
                } finally {
                    driver.failDatabaseStatements.set(false);
                }
                assertThat(identity.tokenStore().revoke(token.jti(), owner.id(), false, now + 1))
                        .isTrue();
                awaitStatus(http, bearer, 401, 14);
                assertThat(post(http, bearer, "tools/call").statusCode()).isEqualTo(401);
                assertThat(post(http, "/mcp", bearer, "tools/list", "mem-direct")
                                .statusCode())
                        .isEqualTo(401);
                assertThat(calls).hasValue(4);
            }
        } finally {
            upstream.stop(0);
            DriverManager.deregisterDriver(driver);
        }
    }

    @Test
    void productionIngressRecordsOneCredentialRejectionPerRequest() throws Exception {
        String url = "jdbc:h2:mem:security-routes-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config(url));
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var audit = new SecurityAuditService(gateway.dataPlaneAudit(), true, false);
            var routes = ApplicationRoutes.create(
                    core, identity, gateway, plugins, lifecycle, DirectProxySettings.fromSystem(), audit);
            try (var http = new NettyHttp1TestServer(routes.router())) {
                var mcp = Map.of(
                        "Mcp-Protocol-Version",
                        List.of("2026-07-28"),
                        "Mcp-Method",
                        List.of("tools/list"),
                        "Accept",
                        List.of("application/json, text/event-stream"));
                assertThat(http.post("/mcp", "invalid-test-bearer", "{}", mcp).statusCode())
                        .isEqualTo(401);
                assertThat(http.post("/appbridge/sessions", "invalid-test-bearer", "{}")
                                .statusCode())
                        .isEqualTo(401);
                var a2a = http.post("/a2a/test-agent/invoke", "invalid-test-bearer", "{}");
                assertThat(a2a.statusCode()).isEqualTo(401);
                assertThat(a2a.headers().firstValue("cache-control")).contains("no-store");
                assertThat(http.get("/audit", null).statusCode()).isEqualTo(401);
            }
            gateway.dataPlaneAudit().close();
            var events = gateway.auditStore()
                    .search(new AuditQuery(null, null, "security_event", null, null, null, null, 20, 0));
            assertThat(events)
                    .extracting(AuditRecord::resourceName)
                    .containsExactlyInAnyOrder("mcp", "appbridge", "a2a");
            assertThat(events.toString()).doesNotContain("invalid-test-bearer", "test-agent");
        }
    }

    @Test
    void httpCandidateClassificationSkipsKnownHotRequestsAndRunsOnceForUnknownHeaders() {
        var calls = new AtomicInteger();
        java.util.function.Function<
                        icu.funkye.clever.routing.GatewayRequest, icu.funkye.clever.routing.Router.McpMessageKind>
                classifier = request -> {
                    calls.incrementAndGet();
                    return icu.funkye.clever.routing.Router.McpMessageKind.EXTENSION;
                };
        var call = new icu.funkye.clever.routing.GatewayRequest(
                "POST", "/mcp", "", Map.of("Mcp-Method", List.of("tools/call")), new byte[0], null);
        assertThat(ApplicationRoutes.classifyHttpCandidate(call, classifier)).isNull();
        assertThat(calls).hasValue(0);
        var extension = new icu.funkye.clever.routing.GatewayRequest(
                "POST", "/mcp", "", Map.of("Mcp-Method", List.of("notifications/progress")), new byte[0], null);
        assertThat(ApplicationRoutes.classifyHttpCandidate(extension, classifier))
                .isEqualTo(icu.funkye.clever.routing.Router.McpMessageKind.EXTENSION);
        assertThat(calls).hasValue(1);
        var ambiguous = new icu.funkye.clever.routing.GatewayRequest(
                "POST", "/mcp", "", Map.of("Mcp-Method", List.of("tools/list", "resources/list")), new byte[0], null);
        assertThat(ApplicationRoutes.classifyHttpCandidate(ambiguous, classifier))
                .isNull();
        assertThat(calls).hasValue(1);
    }

    @Test
    void localResourceSnapshotPreservesScopePluginsAndFederationAcrossDatabaseRestart(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        int databasePort = database.getPort();
        String rawUrl = "jdbc:h2:tcp://127.0.0.1:" + databasePort + "/resource;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var driver = new ProbeDriver(rawUrl);
        var upstreamCalls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                var result = JSON.createObjectNode().put("jsonrpc", "2.0");
                result.set("id", request.path("id"));
                result.putObject("result")
                        .put("resultType", "complete")
                        .put("ttlMs", 0)
                        .put("cacheScope", "private")
                        .putArray("contents")
                        .addObject()
                        .put("uri", "test://remote")
                        .put("mimeType", "text/plain")
                        .put("text", "federated");
                byte[] bytes = JSON.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        DriverManager.registerDriver(driver);
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config("jdbc:clever-probe:" + rawUrl));
            var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                        driver.borrows.incrementAndGet();
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities().createUser("resource-owner", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            var credential = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "resource-caller",
                    Set.of("resources.read", "servers.use"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            var restricted = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "no-resource",
                    Set.of("tools.read"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(credential);
            identity.tokenStore().create(restricted);
            String bearer = identity.jwt().issueApiToken(credential);
            String restrictedBearer = identity.jwt().issueApiToken(restricted);
            core.localCatalog()
                    .createResource(new icu.funkye.clever.localcatalog.LocalResourceRecord(
                            "local-r",
                            "test://first",
                            "first",
                            null,
                            "text/plain",
                            "first-content",
                            JSON.createArrayNode(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            now,
                            now,
                            1));
            core.localCatalog()
                    .createResource(new icu.funkye.clever.localcatalog.LocalResourceRecord(
                            "local-other",
                            "test://second",
                            "second",
                            null,
                            "text/plain",
                            "second-content",
                            JSON.createArrayNode(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            now,
                            now,
                            1));
            core.serverStore()
                    .create(new ServerRecord(
                            "resource-server",
                            "resource-server",
                            null,
                            null,
                            List.of(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            Set.of(),
                            Set.of("local-r"),
                            Set.of(),
                            now,
                            now,
                            1));
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var originalPlugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var pluginCalls = new AtomicInteger();
            var resourceHttpCalls = new AtomicInteger();
            var resourceRewrite = new AtomicReference<>("test://second");
            var deny = new AtomicBoolean();
            var enteredResourceHook = new AtomicReference<CountDownLatch>();
            var releaseResourceHook = new AtomicReference<CountDownLatch>();
            var plugin = new CleverPlugin() {
                @Override
                public String name() {
                    return "resource-route-probe";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(
                            PluginHook.RESOURCE_PRE_FETCH, PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                }

                @Override
                public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                    resourceHttpCalls.incrementAndGet();
                    var headers = context.headers();
                    headers.put("mcp-method", "prompts/get");
                    headers.put("mcp-name", "spoofed");
                    return PluginDecision.allow(headers);
                }

                @Override
                public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                    resourceHttpCalls.incrementAndGet();
                    return PluginDecision.allow(context.responseHeaders());
                }

                @Override
                public PluginDecision onResourcePreFetch(icu.funkye.clever.plugins.ResourcePreFetchContext context) {
                    pluginCalls.incrementAndGet();
                    var entered = enteredResourceHook.get();
                    var release = releaseResourceHook.get();
                    if (entered != null && release != null) {
                        entered.countDown();
                        try {
                            if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("hook timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    if (deny.get()) return PluginDecision.deny("resource blocked");
                    var payload = context.payload();
                    payload.put("uri", resourceRewrite.get());
                    return PluginDecision.allow(payload);
                }
            };
            originalPlugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
            var pluginRegistry = new PluginRegistry(true, List.of(plugin), originalPlugins.pluginRuntimeStore());
            try (var pipeline = new PluginPipeline(
                    pluginRegistry,
                    new PluginExecutionSettings(java.time.Duration.ofSeconds(20)),
                    originalPlugins.toolPluginBindings(),
                    originalPlugins.a2aPluginBindings())) {
                var plugins = new ApplicationComponents.Plugins(
                        originalPlugins.pluginRuntimeStore(),
                        pluginRegistry,
                        originalPlugins.toolPluginBindings(),
                        originalPlugins.a2aPluginBindings(),
                        pipeline,
                        originalPlugins.mcpAppsPolicy(),
                        originalPlugins.appBridgeCleanup(),
                        originalPlugins.appBridgeSessionService());
                try (var netty =
                        new NettyHttp1TestServer(refreshProbeRoutes(core, identity, gateway, plugins, lifecycle)
                                .router())) {
                    awaitRefreshes(driver, 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var root = postResource(netty, "/mcp", bearer, "test://first");
                    var scoped = postResource(netty, "/servers/resource-server/mcp", bearer, "test://first");
                    var outside = postResource(netty, "/servers/resource-server/mcp", bearer, "test://second");
                    var denied = postResource(netty, "/mcp", restrictedBearer, "test://first");
                    driver.measuring.set(false);
                    assertThat(root.body()).contains("first-content");
                    assertThat(scoped.body()).contains("first-content");
                    assertThat(resourceHttpCalls).hasValue(0);
                    assertThat(JSON.readTree(outside.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32602);
                    assertThat(JSON.readTree(denied.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32003);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(pluginCalls).hasValue(0);

                    database.stop();
                    try {
                        Thread.sleep(5500);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var outage = postResource(netty, "/mcp", bearer, "test://first");
                        var scopedOutage = postResource(netty, "/servers/resource-server/mcp", bearer, "test://first");
                        driver.measuring.set(false);
                        assertThat(outage.body()).contains("first-content");
                        assertThat(scopedOutage.body()).contains("first-content");
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                        assertThat(resourceHttpCalls).hasValue(0);
                    } finally {
                        driver.measuring.set(false);
                        database = org.h2.tools.Server.createTcpServer(
                                        "-tcpPort",
                                        Integer.toString(databasePort),
                                        "-baseDir",
                                        directory.toString(),
                                        "-ifNotExists")
                                .start();
                    }

                    int previous = driver.refreshCommits.get();
                    try (var c = pool.getConnection();
                            var s = c.prepareStatement("UPDATE clever_local_resource SET enabled=FALSE WHERE id=?")) {
                        s.setString(1, "local-r");
                        assertThat(s.executeUpdate()).isOne();
                    }
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    var disabled = postResource(netty, "/mcp", bearer, "test://first");
                    driver.measuring.set(false);
                    assertThat(disabled.body()).doesNotContain("first-content");
                    assertThat(JSON.readTree(disabled.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32602);
                    assertThat(driver.executions).hasValue(0);
                    previous = driver.refreshCommits.get();
                    try (var c = pool.getConnection();
                            var s = c.prepareStatement("UPDATE clever_local_resource SET enabled=TRUE WHERE id=?")) {
                        s.setString(1, "local-r");
                        assertThat(s.executeUpdate()).isOne();
                    }
                    plugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var transformed = postResource(netty, "/mcp", bearer, "test://first");
                    driver.measuring.set(false);
                    assertThat(transformed.body()).contains("second-content");
                    assertThat(pluginCalls).hasValue(1);
                    assertThat(resourceHttpCalls).hasValue(2);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var invalidMethod = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\",\"params\":{\"uri\":\"test://first\"}}",
                            Map.of(
                                    "Accept", List.of("application/json, text/event-stream"),
                                    "Mcp-Protocol-Version", List.of("2026-07-28"),
                                    "Mcp-Method", List.of("prompts/get"),
                                    "Mcp-Name", List.of("spoofed")));
                    assertThat(invalidMethod.statusCode()).isEqualTo(400);
                    assertThat(invalidMethod.body()).doesNotContain("first-content", "second-content");
                    var spoofCall = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{}}}",
                            Map.of(
                                    "Accept",
                                    List.of("application/json, text/event-stream"),
                                    "Mcp-Protocol-Version",
                                    List.of("2026-07-28"),
                                    "Mcp-Method",
                                    List.of("prompts/get"),
                                    "Mcp-Name",
                                    List.of("hello")));
                    assertThat(spoofCall.statusCode()).isEqualTo(400);
                    var batch = netty.post(
                            "/mcp",
                            bearer,
                            "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}]",
                            Map.of(
                                    "Accept",
                                    List.of("application/json, text/event-stream"),
                                    "Mcp-Protocol-Version",
                                    List.of("2026-07-28"),
                                    "Mcp-Method",
                                    List.of("prompts/get"),
                                    "Mcp-Name",
                                    List.of("hello")));
                    assertThat(batch.statusCode()).isEqualTo(400);
                    driver.measuring.set(false);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(pluginCalls).hasValue(1);
                    assertThat(upstreamCalls).hasValue(0);
                    assertThat(postNotification(netty, "/mcp", bearer, "prompts/get")
                                    .statusCode())
                            .isEqualTo(202);
                    assertThat(pluginCalls).hasValue(1);
                    assertThat(upstreamCalls).hasValue(0);
                    var rejectedTransform = postResource(netty, "/servers/resource-server/mcp", bearer, "test://first");
                    assertThat(JSON.readTree(rejectedTransform.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32602);
                    assertThat(rejectedTransform.body()).doesNotContain("second-content");
                    assertThat(pluginCalls).hasValue(2);
                    deny.set(true);
                    var blocked = postResource(netty, "/mcp", bearer, "test://first");
                    assertThat(JSON.readTree(blocked.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32003);
                    assertThat(pluginCalls).hasValue(3);

                    deny.set(false);
                    database.stop();
                    try {
                        Thread.sleep(5500);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var outage = postResource(netty, "/mcp", bearer, "test://first");
                        driver.measuring.set(false);
                        assertThat(outage.body()).contains("second-content");
                        assertThat(pluginCalls).hasValue(4);
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    } finally {
                        driver.measuring.set(false);
                        database = org.h2.tools.Server.createTcpServer(
                                        "-tcpPort",
                                        Integer.toString(databasePort),
                                        "-baseDir",
                                        directory.toString(),
                                        "-ifNotExists")
                                .start();
                    }

                    previous = driver.refreshCommits.get();
                    var entered = new CountDownLatch(1);
                    var release = new CountDownLatch(1);
                    enteredResourceHook.set(entered);
                    releaseResourceHook.set(release);
                    var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return postResource(netty, "/mcp", bearer, "test://first");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    try {
                        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                        plugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                        awaitRefreshes(driver, previous + 4);
                    } finally {
                        release.countDown();
                    }
                    var stale = inFlight.get(20, TimeUnit.SECONDS);
                    assertThat(stale.body()).doesNotContain("first-content", "second-content");
                    assertThat(stale.statusCode()).isEqualTo(503);
                    enteredResourceHook.set(null);
                    releaseResourceHook.set(null);
                    assertThat(postResource(netty, "/mcp", bearer, "test://first")
                                    .body())
                            .contains("first-content");
                    assertThat(pluginCalls).hasValue(5);

                    previous = driver.refreshCommits.get();
                    core.store()
                            .createGateway(new GatewayRecord(
                                    "g",
                                    "gateway",
                                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
                                    "streamable-http",
                                    "open",
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    Map.of(),
                                    List.of(),
                                    now,
                                    now,
                                    now,
                                    1,
                                    0,
                                    0));
                    core.store()
                            .replaceSnapshot(
                                    "g",
                                    List.of(),
                                    List.of(
                                            new icu.funkye.clever.registry.ResourceRecord(
                                                    "f",
                                                    "g",
                                                    "test://first",
                                                    "first",
                                                    null,
                                                    "text/plain",
                                                    null,
                                                    true,
                                                    Visibility.PUBLIC,
                                                    null,
                                                    null,
                                                    now,
                                                    now,
                                                    1),
                                            new icu.funkye.clever.registry.ResourceRecord(
                                                    "f2",
                                                    "g",
                                                    "test://remote",
                                                    "remote",
                                                    null,
                                                    "text/plain",
                                                    null,
                                                    true,
                                                    Visibility.PUBLIC,
                                                    null,
                                                    null,
                                                    now,
                                                    now,
                                                    1)),
                                    List.of());
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var unrelated = postResource(netty, "/mcp", bearer, "test://second");
                    driver.measuring.set(false);
                    assertThat(unrelated.body()).contains("second-content");
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    var spoof = JSON.createObjectNode()
                            .put("jsonrpc", "2.0")
                            .put("id", 8)
                            .put("method", "resources/read");
                    spoof.putObject("params").put("uri", "test://first");
                    var spoofed = netty.post(
                            "/mcp",
                            bearer,
                            spoof.toString(),
                            Map.of(
                                    "Accept", List.of("application/json, text/event-stream"),
                                    "Mcp-Protocol-Version", List.of("2026-07-28"),
                                    "Mcp-Method", List.of("resources/read"),
                                    "Mcp-Name", List.of("test://second")));
                    assertThat(spoofed.statusCode()).isEqualTo(400);
                    assertThat(spoofed.body()).doesNotContain("first-content", "second-content", "federated");
                    assertThat(upstreamCalls).hasValue(0);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    var collision = postResource(netty, "/mcp", bearer, "test://first");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(collision.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32002);
                    assertThat(upstreamCalls).hasValue(0);
                    assertThat(driver.executions.get()).isPositive();
                    assertThat(pluginCalls).hasValue(5);
                    awaitGatewayPolicy(gateway, "g");
                    var remote = postResource(netty, "/mcp", bearer, "test://remote");
                    assertThat(remote.body()).contains("federated");
                    assertThat(upstreamCalls).hasValue(1);
                    // An enabled plugin can rewrite a safe local target to an ambiguous
                    // federated target. It must continue through the established route.
                    resourceRewrite.set("test://first");
                    previous = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    var rewrittenCollision = postResource(netty, "/mcp", bearer, "test://second");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(rewrittenCollision.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32002);
                    assertThat(driver.executions.get()).isPositive();
                    assertThat(upstreamCalls).hasValue(1);
                    previous = driver.refreshCommits.get();
                    assertThat(identity.tokenStore().revoke(credential.jti(), "bootstrap", false, now + 1))
                            .isTrue();
                    awaitRefreshes(driver, previous + 4);
                    assertThat(postResource(netty, "/mcp", bearer, "test://first")
                                    .statusCode())
                            .isEqualTo(401);
                }
            }
        } finally {
            DriverManager.deregisterDriver(driver);
            database.stop();
            upstream.stop(0);
            assertThat(database.isRunning(false)).isFalse();
        }
    }

    private static java.net.http.HttpResponse<String> postResource(
            NettyHttp1TestServer netty, String path, String credential, String uri) throws Exception {
        var params = JSON.createObjectNode().put("uri", uri);
        params.putObject("_meta")
                .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "resources/read");
        body.set("params", params);
        return netty.post(
                path,
                credential,
                body.toString(),
                Map.of(
                        "Accept",
                        List.of("application/json, text/event-stream"),
                        "Mcp-Protocol-Version",
                        List.of("2026-07-28"),
                        "Mcp-Method",
                        List.of("resources/read"),
                        "Mcp-Name",
                        List.of(uri)));
    }

    @Test
    void extensionNotificationsRunEnabledMcpHooksFromOneSnapshotThroughDatabaseOutage(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        int port = database.getPort();
        String rawUrl = "jdbc:h2:tcp://127.0.0.1:" + port + "/notification;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var driver = new ProbeDriver(rawUrl);
        DriverManager.registerDriver(driver);
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config("jdbc:clever-probe:" + rawUrl));
            var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                        driver.borrows.incrementAndGet();
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities().createUser("notification-snapshot", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            var issuedSession =
                    identity.sessions().issue(identity.jwt(), user.id(), null, user.version(), now, now + 3600);
            String session = issuedSession.token();
            core.serverStore()
                    .create(new ServerRecord(
                            "notification-server",
                            "notification-server",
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
                            now,
                            now,
                            1));
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var original = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var calls = new AtomicInteger();
            var observed = new AtomicInteger();
            var deny = new AtomicBoolean();
            var gate = new AtomicReference<Gate>();
            var first = new CleverPlugin() {
                @Override
                public String name() {
                    return "a-notification-policy";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.MCP_PRE_REQUEST);
                }

                @Override
                public PluginDecision onMcpPreRequest(icu.funkye.clever.plugins.McpPreRequestContext context) {
                    if (!context.notification() || !context.method().equals("notifications/progress"))
                        return PluginDecision.allow(null);
                    calls.incrementAndGet();
                    Gate selected = gate.getAndSet(null);
                    if (selected != null) {
                        selected.reached.countDown();
                        try {
                            if (!selected.resume.await(8, TimeUnit.SECONDS))
                                throw new IllegalStateException("gate timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    return deny.get() ? PluginDecision.deny("blocked") : PluginDecision.allow(null);
                }
            };
            var second = new CleverPlugin() {
                @Override
                public String name() {
                    return "z-notification-observer";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.MCP_PRE_REQUEST);
                }

                @Override
                public PluginDecision onMcpPreRequest(icu.funkye.clever.plugins.McpPreRequestContext context) {
                    if (context.notification() && context.method().equals("notifications/progress"))
                        observed.incrementAndGet();
                    return PluginDecision.allow(null);
                }
            };
            var registry = new PluginRegistry(true, List.of(first, second), original.pluginRuntimeStore());
            try (var pipeline = new PluginPipeline(
                    registry,
                    PluginExecutionSettings.fromSystem(),
                    original.toolPluginBindings(),
                    original.a2aPluginBindings())) {
                var plugins = new ApplicationComponents.Plugins(
                        original.pluginRuntimeStore(),
                        registry,
                        original.toolPluginBindings(),
                        original.a2aPluginBindings(),
                        pipeline,
                        original.mcpAppsPolicy(),
                        original.appBridgeCleanup(),
                        original.appBridgeSessionService());
                original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                try (var netty =
                        new NettyHttp1TestServer(refreshProbeRoutes(core, identity, gateway, plugins, lifecycle)
                                .router())) {
                    awaitRefreshes(driver, 4);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(202);
                    assertThat(calls).hasValue(0);
                    int refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, refresh + 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(202);
                    assertThat(postNotification(
                                            netty,
                                            "/servers/notification-server/mcp",
                                            session,
                                            "notifications/progress")
                                    .statusCode())
                            .isEqualTo(202);
                    driver.measuring.set(false);
                    assertThat(calls).hasValue(2);
                    assertThat(observed).hasValue(2);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);

                    var invalidId = netty.post(
                            "/mcp",
                            session,
                            "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"notifications/progress\"}",
                            Map.of("Accept", List.of("application/json, text/event-stream")));
                    assertThat(invalidId.statusCode()).isNotEqualTo(202);
                    var invalidMethod = netty.post(
                            "/mcp",
                            session,
                            "{\"jsonrpc\":\"2.0\",\"method\":123}",
                            Map.of("Accept", List.of("application/json, text/event-stream")));
                    assertThat(invalidMethod.statusCode()).isNotEqualTo(202);
                    assertThat(calls).hasValue(2);
                    assertThat(observed).hasValue(2);

                    deny.set(true);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(202);
                    assertThat(calls).hasValue(3);
                    assertThat(observed).hasValue(2);
                    refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setPluginMode(first.name(), PluginMode.PERMISSIVE, "test");
                    awaitRefreshes(driver, refresh + 4);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(202);
                    assertThat(calls).hasValue(4);
                    assertThat(observed).hasValue(3);
                    deny.set(false);

                    Gate held = new Gate();
                    gate.set(held);
                    var pending = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return postNotification(netty, "/mcp", session, null);
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(held.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                    awaitRefreshes(driver, refresh + 4);
                    held.resume.countDown();
                    assertThat(pending.get(8, TimeUnit.SECONDS).statusCode()).isEqualTo(503);
                    assertThat(calls).hasValue(5);
                    assertThat(observed).hasValue(4);
                    refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, refresh + 4);

                    database.stop();
                    try {
                        Thread.sleep(5500);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        assertThat(postNotification(netty, "/mcp", session, null)
                                        .statusCode())
                                .isEqualTo(202);
                        assertThat(postNotification(
                                                netty,
                                                "/servers/notification-server/mcp",
                                                session,
                                                "notifications/progress")
                                        .statusCode())
                                .isEqualTo(202);
                        driver.measuring.set(false);
                        assertThat(calls).hasValue(7);
                        assertThat(observed).hasValue(6);
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    } finally {
                        driver.measuring.set(false);
                        database = org.h2.tools.Server.createTcpServer(
                                        "-tcpPort",
                                        Integer.toString(port),
                                        "-baseDir",
                                        directory.toString(),
                                        "-ifNotExists")
                                .start();
                    }
                    refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                    awaitRefreshes(driver, refresh + 4);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(202);
                    assertThat(calls).hasValue(7);

                    refresh = driver.refreshCommits.get();
                    original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, refresh + 4);
                    Gate revocationGate = new Gate();
                    gate.set(revocationGate);
                    var beforeRevocation = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return postNotification(netty, "/mcp", session, null);
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(revocationGate.reached.await(5, TimeUnit.SECONDS))
                            .isTrue();
                    refresh = driver.refreshCommits.get();
                    assertThat(core.stores()
                                    .require(icu.funkye.clever.auth.SessionTokenStore.class)
                                    .revoke(issuedSession.record().jti(), user.id(), now + 1))
                            .isTrue();
                    awaitRefreshes(driver, refresh + 4);
                    revocationGate.resume.countDown();
                    assertThat(beforeRevocation.get(8, TimeUnit.SECONDS).statusCode())
                            .isEqualTo(503);
                    assertThat(postNotification(netty, "/mcp", session, null).statusCode())
                            .isEqualTo(401);
                    assertThat(calls).hasValue(8);
                }
            }
        } finally {
            DriverManager.deregisterDriver(driver);
            database.stop();
        }
    }

    @Test
    void localPromptUsesSnapshotThroughOutageAndRetainsLegacyFallbacks(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        localPromptHttpHooksRespectDisabledSnapshot(directory, true);
    }

    @Test
    void localPromptHttpHooksRespectDisabledStartupDefault(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        localPromptHttpHooksRespectDisabledSnapshot(directory, false);
    }

    private void localPromptHttpHooksRespectDisabledSnapshot(java.nio.file.Path directory, boolean configuredEnabled)
            throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        int databasePort = database.getPort();
        String rawUrl = "jdbc:h2:tcp://127.0.0.1:" + databasePort + "/prompt;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var driver = new ProbeDriver(rawUrl);
        var upstreamCalls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                var request = JSON.readTree(exchange.getRequestBody());
                var result = JSON.createObjectNode().put("jsonrpc", "2.0");
                result.set("id", request.path("id"));
                result.putObject("result")
                        .put("resultType", "complete")
                        .putArray("messages")
                        .addObject()
                        .put("role", "user")
                        .putObject("content")
                        .put("type", "text")
                        .put("text", "federated");
                byte[] bytes = JSON.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        DriverManager.registerDriver(driver);
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config("jdbc:clever-probe:" + rawUrl));
            var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                        driver.borrows.incrementAndGet();
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities().createUser("prompt-owner", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            var credential = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "prompt-caller",
                    Set.of("prompts.read", "servers.use"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(credential);
            String bearer = identity.jwt().issueApiToken(credential);
            var restricted = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "no-prompts",
                    Set.of("tools.read"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(restricted);
            String restrictedBearer = identity.jwt().issueApiToken(restricted);
            var definition = JSON.createArrayNode();
            definition.addObject().put("name", "who").put("required", true);
            core.localCatalog()
                    .createPrompt(new icu.funkye.clever.localcatalog.LocalPromptRecord(
                            "local-p",
                            "hello",
                            "hello",
                            null,
                            "Hello {{who}}",
                            definition,
                            JSON.createArrayNode(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            now,
                            now,
                            1));
            core.serverStore()
                    .create(new ServerRecord(
                            "prompt-server",
                            "prompt-server",
                            null,
                            null,
                            List.of(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            Set.of(),
                            Set.of(),
                            Set.of("local-p"),
                            now,
                            now,
                            1));
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var originalPlugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var pluginCalls = new AtomicInteger();
            var preHttpCalls = new AtomicInteger();
            var postHttpCalls = new AtomicInteger();
            var promptPreCalls = new AtomicInteger();
            var promptPostCalls = new AtomicInteger();
            var denyPlugin = new AtomicBoolean();
            var plugin = new CleverPlugin() {
                @Override
                public String name() {
                    return "prompt-route-probe";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(
                            PluginHook.MCP_PRE_REQUEST,
                            PluginHook.HTTP_PRE_REQUEST,
                            PluginHook.HTTP_POST_REQUEST,
                            PluginHook.PROMPT_PRE_FETCH,
                            PluginHook.PROMPT_POST_FETCH);
                }

                @Override
                public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                    preHttpCalls.incrementAndGet();
                    return PluginDecision.allow(context.headers());
                }

                @Override
                public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                    postHttpCalls.incrementAndGet();
                    return PluginDecision.allow(context.responseHeaders());
                }

                @Override
                public PluginDecision onMcpPreRequest(icu.funkye.clever.plugins.McpPreRequestContext context) {
                    pluginCalls.incrementAndGet();
                    return denyPlugin.get() ? PluginDecision.deny("prompt blocked") : PluginDecision.allow(null);
                }

                @Override
                public PluginDecision onPromptPreFetch(icu.funkye.clever.plugins.PromptPreFetchContext context) {
                    promptPreCalls.incrementAndGet();
                    var arguments = (tools.jackson.databind.node.ObjectNode)
                            context.arguments().deepCopy();
                    arguments.put("who", "Bob");
                    return PluginDecision.allow(arguments);
                }

                @Override
                public PluginDecision onPromptPostFetch(icu.funkye.clever.plugins.PromptPostFetchContext context) {
                    promptPostCalls.incrementAndGet();
                    return PluginDecision.allow(context.result());
                }
            };
            // Test both the disabled startup default and a durable override of an enabled default.
            if (configuredEnabled) originalPlugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
            var pluginRegistry =
                    new PluginRegistry(configuredEnabled, List.of(plugin), originalPlugins.pluginRuntimeStore());
            try (var pipeline = new PluginPipeline(
                    pluginRegistry,
                    PluginExecutionSettings.fromSystem(),
                    originalPlugins.toolPluginBindings(),
                    originalPlugins.a2aPluginBindings())) {
                var plugins = new ApplicationComponents.Plugins(
                        originalPlugins.pluginRuntimeStore(),
                        pluginRegistry,
                        originalPlugins.toolPluginBindings(),
                        originalPlugins.a2aPluginBindings(),
                        pipeline,
                        originalPlugins.mcpAppsPolicy(),
                        originalPlugins.appBridgeCleanup(),
                        originalPlugins.appBridgeSessionService());
                try (var netty =
                        new NettyHttp1TestServer(refreshProbeRoutes(core, identity, gateway, plugins, lifecycle)
                                .router())) {
                    awaitRefreshes(driver, 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var first = postPrompt(netty, bearer);
                    var scoped = postPrompt(netty, "/servers/prompt-server/mcp", bearer);
                    driver.measuring.set(false);
                    assertThat(first.statusCode()).isEqualTo(200);
                    assertThat(first.body()).contains("Hello Ada");
                    assertThat(scoped.statusCode()).isEqualTo(200);
                    assertThat(scoped.body()).contains("Hello Ada");
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(pluginCalls).hasValue(0);
                    assertThat(preHttpCalls).hasValue(0);
                    assertThat(postHttpCalls).hasValue(0);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    assertThat(postNotification(netty, "/mcp", bearer, null).statusCode())
                            .isEqualTo(202);
                    assertThat(postNotification(netty, "/servers/prompt-server/mcp", bearer, "notifications/progress")
                                    .statusCode())
                            .isEqualTo(202);
                    assertThat(postNotification(netty, "/mcp", bearer, "notifications/other")
                                    .statusCode())
                            .isEqualTo(202);
                    driver.measuring.set(false);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(pluginCalls).hasValue(0);
                    // Notifications with known request headers retain their established routing.
                    assertThat(postNotification(netty, "/mcp", bearer, "tools/list")
                                    .statusCode())
                            .isEqualTo(202);
                    assertThat(postNotification(netty, "/mcp", bearer, "resources/list")
                                    .statusCode())
                            .isEqualTo(202);
                    var notificationHeaders = Map.of("Accept", List.of("application/json, text/event-stream"));
                    var explicitNullId = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"notifications/progress\"}",
                            notificationHeaders);
                    assertThat(explicitNullId.statusCode()).isNotEqualTo(202);
                    var requestId = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"notifications/progress\"}",
                            notificationHeaders);
                    assertThat(requestId.statusCode()).isNotEqualTo(202);
                    var initialized = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                            notificationHeaders);
                    assertThat(initialized.statusCode()).isEqualTo(404);
                    var duplicateMethod = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                            Map.of(
                                    "Accept",
                                    List.of("application/json, text/event-stream"),
                                    "Mcp-Method",
                                    List.of("tools/list", "resources/list")));
                    assertThat(duplicateMethod.statusCode()).isEqualTo(202);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var deniedOrigin = netty.post(
                            "/mcp",
                            bearer,
                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}",
                            Map.of("Origin", List.of("null")));
                    driver.measuring.set(false);
                    assertThat(deniedOrigin.statusCode()).isEqualTo(403);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(preHttpCalls).hasValue(0);
                    assertThat(postHttpCalls).hasValue(0);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    var denied = postPrompt(netty, restrictedBearer);
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(denied.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32003);
                    assertThat(driver.executions).hasValue(0);

                    // Stop the actual TCP database beyond the normal five-second freshness limit.
                    database.stop();
                    try {
                        Thread.sleep(5500);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var duringOutage = postPrompt(netty, bearer);
                        var scopedOutage = postPrompt(netty, "/servers/prompt-server/mcp", bearer);
                        assertThat(duringOutage.statusCode()).isEqualTo(200);
                        assertThat(duringOutage.body()).contains("Hello Ada");
                        assertThat(scopedOutage.statusCode()).isEqualTo(200);
                        assertThat(scopedOutage.body()).contains("Hello Ada");
                        assertThat(postNotification(netty, "/mcp", bearer, null).statusCode())
                                .isEqualTo(202);
                        assertThat(postNotification(
                                                netty, "/servers/prompt-server/mcp", bearer, "notifications/progress")
                                        .statusCode())
                                .isEqualTo(202);
                        assertGuardRejections(netty, bearer);
                        driver.measuring.set(false);
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                        assertThat(preHttpCalls).hasValue(0);
                        assertThat(postHttpCalls).hasValue(0);
                    } finally {
                        driver.measuring.set(false);
                        database = org.h2.tools.Server.createTcpServer(
                                        "-tcpPort",
                                        Integer.toString(databasePort),
                                        "-baseDir",
                                        directory.toString(),
                                        "-ifNotExists")
                                .start();
                    }

                    int previous = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var withPlugin = postPrompt(netty, bearer);
                    driver.measuring.set(false);
                    assertThat(withPlugin.statusCode()).isEqualTo(200);
                    assertThat(withPlugin.body()).contains("Hello Bob");
                    assertThat(pluginCalls).hasValue(1);
                    assertThat(preHttpCalls).hasValue(1);
                    assertThat(postHttpCalls).hasValue(1);
                    assertThat(promptPreCalls).hasValue(1);
                    assertThat(promptPostCalls).hasValue(1);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    assertThat(postNotification(netty, "/mcp", bearer, null).statusCode())
                            .isEqualTo(202);
                    driver.measuring.set(false);
                    assertThat(pluginCalls).hasValue(2);
                    assertThat(preHttpCalls).hasValue(2);
                    assertThat(postHttpCalls).hasValue(2);
                    assertThat(driver.executions.get()).isPositive();
                    denyPlugin.set(true);
                    var blocked = postPrompt(netty, bearer);
                    assertThat(JSON.readTree(blocked.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32004);
                    assertThat(pluginCalls).hasValue(3);
                    assertThat(postNotification(netty, "/mcp", bearer, null).statusCode())
                            .isEqualTo(202);
                    assertThat(pluginCalls).hasValue(4);
                    assertThat(preHttpCalls).hasValue(4);
                    assertThat(postHttpCalls).hasValue(4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    assertGuardRejections(netty, bearer);
                    driver.measuring.set(false);
                    assertThat(preHttpCalls).hasValue(4);
                    assertThat(postHttpCalls).hasValue(7);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);

                    denyPlugin.set(false);
                    database.stop();
                    try {
                        Thread.sleep(5500);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var outage = postPrompt(netty, bearer);
                        var scopedOutage = postPrompt(netty, "/servers/prompt-server/mcp", bearer);
                        driver.measuring.set(false);
                        assertThat(outage.body()).contains("Hello Bob");
                        assertThat(scopedOutage.body()).contains("Hello Bob");
                        assertThat(pluginCalls).hasValue(6);
                        assertThat(preHttpCalls).hasValue(6);
                        assertThat(postHttpCalls).hasValue(9);
                        assertThat(promptPreCalls).hasValue(3);
                        assertThat(promptPostCalls).hasValue(3);
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    } finally {
                        driver.measuring.set(false);
                        database = org.h2.tools.Server.createTcpServer(
                                        "-tcpPort",
                                        Integer.toString(databasePort),
                                        "-baseDir",
                                        directory.toString(),
                                        "-ifNotExists")
                                .start();
                    }

                    previous = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                    core.store()
                            .createGateway(new GatewayRecord(
                                    "g",
                                    "gateway",
                                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
                                    "streamable-http",
                                    "open",
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    Map.of(),
                                    List.of(),
                                    now,
                                    now,
                                    now,
                                    1,
                                    0,
                                    0));
                    core.store()
                            .replaceSnapshot(
                                    "g",
                                    List.of(),
                                    List.of(),
                                    List.of(
                                            new icu.funkye.clever.registry.PromptRecord(
                                                    "f",
                                                    "g",
                                                    "hello",
                                                    null,
                                                    JSON.createArrayNode(),
                                                    null,
                                                    true,
                                                    Visibility.PUBLIC,
                                                    null,
                                                    null,
                                                    now,
                                                    now,
                                                    1),
                                            new icu.funkye.clever.registry.PromptRecord(
                                                    "f2",
                                                    "g",
                                                    "remote",
                                                    null,
                                                    JSON.createArrayNode(),
                                                    null,
                                                    true,
                                                    Visibility.PUBLIC,
                                                    null,
                                                    null,
                                                    now,
                                                    now,
                                                    1)));
                    core.localCatalog()
                            .createPrompt(new icu.funkye.clever.localcatalog.LocalPromptRecord(
                                    "local-p2",
                                    "second",
                                    "second",
                                    null,
                                    "Hello {{who}}",
                                    definition,
                                    JSON.createArrayNode(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    now,
                                    now,
                                    1));
                    awaitRefreshes(driver, previous + 4);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var unrelated = postPrompt(netty, "/mcp", bearer, "second");
                    driver.measuring.set(false);
                    assertThat(unrelated.body()).contains("Hello Ada");
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    driver.executions.set(0);
                    driver.measuring.set(true);
                    var collision = postPrompt(netty, bearer);
                    driver.measuring.set(false);
                    assertThat(collision.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(collision.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .isEqualTo(-32002);
                    assertThat(upstreamCalls).hasValue(0);
                    assertThat(driver.executions.get()).isPositive();
                    assertThat(pluginCalls).hasValue(6);
                    awaitGatewayPolicy(gateway, "g");
                    var remote = postPrompt(netty, "/mcp", bearer, "remote");
                    assertThat(remote.statusCode()).isEqualTo(200);
                    assertThat(remote.body()).contains("federated");
                    assertThat(upstreamCalls).hasValue(1);

                    previous = driver.refreshCommits.get();
                    assertThat(identity.tokenStore().revoke(credential.jti(), "bootstrap", false, now + 1))
                            .isTrue();
                    awaitRefreshes(driver, previous + 4);
                    assertThat(postPrompt(netty, bearer).statusCode()).isEqualTo(401);
                    assertThat(postNotification(netty, "/mcp", bearer, null).statusCode())
                            .isEqualTo(401);
                }
            }
        } finally {
            DriverManager.deregisterDriver(driver);
            database.stop();
            upstream.stop(0);
            assertThat(database.isRunning(false)).isFalse();
        }
    }

    static java.net.http.HttpResponse<String> postNotification(
            NettyHttp1TestServer netty, String path, String credential, String header) throws Exception {
        var headers = new java.util.HashMap<String, List<String>>();
        headers.put("Accept", List.of("application/json, text/event-stream"));
        if (header != null) headers.put("Mcp-Method", List.of(header));
        return netty.post(
                path, credential, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}", headers);
    }

    private static void assertGuardRejections(NettyHttp1TestServer netty, String credential) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}";
        var duplicate = netty.post(
                "/mcp",
                credential,
                body,
                Map.of("Origin", List.of("null"), "Mcp-Method", List.of("tools/list", "resources/list")));
        var direct = netty.post(
                "/mcp",
                credential,
                body,
                Map.of("Origin", List.of("null"), "X-Context-Forge-Gateway-Id", List.of("gateway")));
        var external = netty.post(
                "/mcp",
                null,
                body,
                Map.of("Origin", List.of("null"), "Authorization", List.of("Bearer external.oidc.token")));
        for (var response : List.of(duplicate, direct, external)) {
            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(response.body()).contains("origin_not_allowed");
        }
    }

    private static java.net.http.HttpResponse<String> postPrompt(NettyHttp1TestServer netty, String credential)
            throws Exception {
        return postPrompt(netty, "/mcp", credential);
    }

    private static java.net.http.HttpResponse<String> postPrompt(
            NettyHttp1TestServer netty, String path, String credential) throws Exception {
        return postPrompt(netty, path, credential, "hello");
    }

    private static java.net.http.HttpResponse<String> postPrompt(
            NettyHttp1TestServer netty, String path, String credential, String prompt) throws Exception {
        var params = JSON.createObjectNode().put("name", prompt);
        params.putObject("arguments").put("who", "Ada");
        params.putObject("_meta")
                .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "prompts/get");
        body.set("params", params);
        return netty.post(
                path,
                credential,
                body.toString(),
                Map.of(
                        "Accept",
                        List.of("application/json, text/event-stream"),
                        "Mcp-Protocol-Version",
                        List.of("2026-07-28"),
                        "Mcp-Method",
                        List.of("prompts/get"),
                        "Mcp-Name",
                        List.of(prompt)));
    }

    @Test
    void localPromptSelectionNeverFallsBackAfterGenerationChangesOrLoadFailure() throws Exception {
        String url = "jdbc:h2:mem:prompt-selection-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config(url));
            var loader = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader.forVerifiedResourcePromptLists(
                    core.stores(), core.secretCipher());
            var first = new icu.funkye.clever.mcp.McpSnapshotAccess.View(
                    loader.load(), icu.funkye.clever.auth.Principal.bootstrap());
            var second = new icu.funkye.clever.mcp.McpSnapshotAccess.View(
                    loader.load(), icu.funkye.clever.auth.Principal.bootstrap());
            var calls = new AtomicInteger();
            var legacy = new AtomicInteger();
            var source = SnapshotMcpRouter.bindPromptView(request -> {
                calls.incrementAndGet();
                return second;
            });
            icu.funkye.clever.routing.GatewayHandler cached = request -> {
                try {
                    source.current(request);
                    return icu.funkye.clever.routing.GatewayResponse.empty(204);
                } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                    return icu.funkye.clever.routing.GatewayResponse.empty(503);
                }
            };
            var jwt = new icu.funkye.clever.auth.LocalJwtService(Optional.of("01234567890123456789012345678901"));
            var router = new SnapshotMcpRouter(
                    cached,
                    request -> {
                        legacy.incrementAndGet();
                        return icu.funkye.clever.routing.GatewayResponse.empty(205);
                    },
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    true,
                    ignored -> false,
                    ignored -> false,
                    request -> first,
                    ignored -> true,
                    ignored -> true);
            var request = new icu.funkye.clever.routing.GatewayRequest(
                    "POST", "/mcp", "", Map.of("Mcp-Method", List.of("prompts/get")), new byte[0], null);
            assertThat(router.handle(request).status()).isEqualTo(503);
            assertThat(calls).hasValue(1);
            assertThat(legacy).hasValue(0);

            var httpRouter = new icu.funkye.clever.routing.Router();
            httpRouter.post("/mcp", router);
            try (var netty = new NettyHttp1TestServer(httpRouter)) {
                // Exercise the actual Netty-to-virtual-thread dispatch boundary. The pinned
                // selection must remain bound on the synchronous handler's execution thread.
                var response = netty.post("/mcp", null, "{}", Map.of("Mcp-Method", List.of("prompts/get")));
                assertThat(response.statusCode()).isEqualTo(503);
                var resource = netty.post("/mcp", null, "{}", Map.of("Mcp-Method", List.of("resources/read")));
                assertThat(resource.statusCode()).isEqualTo(503);
            }
            assertThat(calls).hasValue(3);
            assertThat(legacy).hasValue(0);

            var failure = new SnapshotMcpRouter(
                    cached,
                    ignored -> {
                        legacy.incrementAndGet();
                        return icu.funkye.clever.routing.GatewayResponse.empty(205);
                    },
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    true,
                    ignored -> false,
                    ignored -> false,
                    ignored -> {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    },
                    ignored -> true,
                    ignored -> true);
            assertThat(failure.handle(request).status()).isEqualTo(503);
            var resourceRequest = new icu.funkye.clever.routing.GatewayRequest(
                    "POST", "/mcp", "", Map.of("Mcp-Method", List.of("resources/read")), new byte[0], null);
            assertThat(failure.handle(resourceRequest).status()).isEqualTo(503);
            assertThat(calls).hasValue(3); // A recovered source must not be read after selection failed.
            assertThat(legacy).hasValue(0);

            // An eligible nested handler must not hide the failed selection of an enclosing request.
            var nested = new SnapshotMcpRouter(
                    req -> {
                        try {
                            assertThat(source.current(req, second)).isSameAs(second);
                            return icu.funkye.clever.routing.GatewayResponse.empty(204);
                        } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException unavailable) {
                            return icu.funkye.clever.routing.GatewayResponse.empty(503);
                        }
                    },
                    cached,
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    true,
                    ignored -> false,
                    ignored -> false,
                    ignored -> second,
                    ignored -> true,
                    ignored -> true);
            var outer = new SnapshotMcpRouter(
                    nested,
                    cached,
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    true,
                    ignored -> false,
                    ignored -> false,
                    ignored -> {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    },
                    ignored -> true,
                    ignored -> true);
            assertThat(outer.handle(request).status()).isEqualTo(503);
            assertThat(calls).hasValue(3);

            var notificationRouter = new SnapshotMcpRouter(
                    cached,
                    ignored -> {
                        legacy.incrementAndGet();
                        return icu.funkye.clever.routing.GatewayResponse.empty(205);
                    },
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    false,
                    ignored -> false,
                    ignored -> false,
                    ignored -> first,
                    ignored -> false,
                    ignored -> false,
                    ignored -> true);
            var realRouter = new icu.funkye.clever.routing.Router();
            realRouter.post("/mcp", notificationRouter);
            try (var netty = new NettyHttp1TestServer(realRouter)) {
                assertThat(postNotification(netty, "/mcp", null, null).statusCode())
                        .isEqualTo(503);
                assertThat(postNotification(netty, "/mcp", null, "notifications/progress")
                                .statusCode())
                        .isEqualTo(503);
            }
            assertThat(calls).hasValue(5);
            assertThat(legacy).hasValue(0);
            var activePluginRouter = new SnapshotMcpRouter(
                    cached,
                    ignored -> {
                        legacy.incrementAndGet();
                        return icu.funkye.clever.routing.GatewayResponse.empty(205);
                    },
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    false,
                    ignored -> false,
                    ignored -> false,
                    ignored -> first,
                    ignored -> false,
                    ignored -> false,
                    ignored -> false);
            var activeRouter = new icu.funkye.clever.routing.Router();
            activeRouter.post("/mcp", activePluginRouter);
            try (var netty = new NettyHttp1TestServer(activeRouter)) {
                assertThat(postNotification(netty, "/mcp", null, null).statusCode())
                        .isEqualTo(205);
            }
            assertThat(legacy).hasValue(1);
            assertThat(calls).hasValue(5);
            var directRequest = new icu.funkye.clever.routing.GatewayRequest(
                    "POST",
                    "/mcp",
                    "",
                    Map.of(
                            "Accept",
                            List.of("application/json, text/event-stream"),
                            "Content-Type",
                            List.of("application/json"),
                            "X-Context-Forge-Gateway-Id",
                            List.of("gateway")),
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    null);
            assertThat(notificationRouter.handle(directRequest).status()).isEqualTo(205);
            assertThat(legacy).hasValue(2);
            assertThat(calls).hasValue(5);
            var notificationFailure = new SnapshotMcpRouter(
                    cached,
                    ignored -> {
                        legacy.incrementAndGet();
                        return icu.funkye.clever.routing.GatewayResponse.empty(205);
                    },
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    false,
                    ignored -> false,
                    ignored -> false,
                    ignored -> {
                        throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
                    },
                    ignored -> false,
                    ignored -> false,
                    ignored -> true);
            var failureRouter = new icu.funkye.clever.routing.Router();
            failureRouter.post("/mcp", notificationFailure);
            try (var netty = new NettyHttp1TestServer(failureRouter)) {
                assertThat(postNotification(netty, "/mcp", null, null).statusCode())
                        .isEqualTo(503);
            }
            assertThat(calls).hasValue(5);
            assertThat(legacy).hasValue(2);

            var classifications = new AtomicInteger();
            var cachedClassified = new SnapshotMcpRouter(
                    ignored -> icu.funkye.clever.routing.GatewayResponse.empty(204),
                    ignored -> icu.funkye.clever.routing.GatewayResponse.empty(205),
                    jwt,
                    false,
                    Optional.empty(),
                    () -> true,
                    () -> true,
                    false,
                    ignored -> false,
                    ignored -> false,
                    ignored -> first,
                    ignored -> false,
                    ignored -> false,
                    ignored -> true);
            var classificationRouter = new icu.funkye.clever.routing.Router();
            classificationRouter.configureMcpHttpSnapshot(
                    (incoming, rejected) -> new icu.funkye.clever.routing.Router.McpHttpSelection(
                            null, ApplicationRoutes.classifyHttpCandidate(incoming, ignored -> {
                                classifications.incrementAndGet();
                                return icu.funkye.clever.routing.Router.McpMessageKind.EXTENSION;
                            })));
            classificationRouter.post("/mcp", cachedClassified);
            try (var netty = new NettyHttp1TestServer(classificationRouter)) {
                // The fake classification deliberately disagrees with the body, so a second
                // validator pass inside the router would select legacy instead of cached.
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(204);
            }
            assertThat(classifications).hasValue(1);
        }
    }

    @Test
    void jdbcLlmSnapshotRemainsRequiredWhenMcpSnapshotsAreDisabled() throws Exception {
        String url = "jdbc:h2:mem:llm-snapshot-required-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var disabled =
                icu.funkye.clever.snapshot.ProductionSnapshotSettings.from(Map.of("CLEVER_SNAPSHOT_ENABLED", "false"));
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config(url));
            var snapshot = ApplicationRoutes.openLlmSnapshot(core.stores(), lifecycle, disabled);
            assertThat(snapshot).isNotNull();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (true) {
                try {
                    assertThat(snapshot.get()).isNotNull();
                    break;
                } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException waiting) {
                    if (System.nanoTime() >= deadline) throw waiting;
                    Thread.sleep(25);
                }
            }
        }
        var missingAuthority = icu.funkye.clever.persistence.StoreRegistry.builder()
                .add(
                        icu.funkye.clever.llm.LlmUsageStore.class,
                        new icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore(new org.h2.jdbcx.JdbcDataSource()))
                .build();
        try (var lifecycle = new ApplicationLifecycle()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> ApplicationRoutes.openLlmSnapshot(missingAuthority, lifecycle, disabled))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void directA2aInvocationsUseTheSnapshotDuringDatabaseOutageAndObserveRevocation() throws Exception {
        String rawUrl = "jdbc:h2:mem:direct-a2a-routes-" + UUID.randomUUID()
                + ";MODE=MySQL;IGNORECASE=TRUE;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var driver = new ProbeDriver(rawUrl);
        var upstreamCalls = new AtomicInteger();
        var upstreamCredential = new AtomicReference<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/a2a", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
                upstreamCredential.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var request = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                response.putObject("result").put("ok", true);
                byte[] body = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        DriverManager.registerDriver(driver);
        upstream.start();
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config("jdbc:clever-probe:" + rawUrl));
            var dataSource = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            dataSource.setMetricsTrackerFactory((pool, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot")) {
                        driver.borrows.incrementAndGet();
                    }
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities().createUser("direct-a2a-caller", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            var record = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "direct A2A",
                    Set.of("a2a.invoke"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(record);
            String bearer = identity.jwt().issueApiToken(record);
            var humanRecord = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    user.id(),
                    "human A2A",
                    Set.of("a2a.invoke"),
                    Set.of(),
                    false,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(humanRecord);
            String humanBearer = identity.jwt().issueApiToken(humanRecord);
            String endpoint = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/a2a";
            var agent = core.a2aAgents().create(directSnapshotAgent("a2a-id", "planner", endpoint, "old", true, now));
            core.a2aAgents().create(directSnapshotAgent("reserved-id", "disabled", endpoint, "unused", false, now));
            for (String alias : List.of("reserved-id", "RESERVED-ID")) {
                core.a2aAgents()
                        .create(directSnapshotAgent(
                                UUID.randomUUID().toString(), alias, endpoint, "unused", true, now));
            }
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var preHttpCalls = new AtomicInteger();
            var httpPlugin = new CleverPlugin() {
                @Override
                public String name() {
                    return "a2a-availability-http-probe";
                }

                @Override
                public PluginMode mode() {
                    return PluginMode.DISABLED;
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                }

                @Override
                public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                    preHttpCalls.incrementAndGet();
                    return PluginDecision.allow(context.headers().put("authorization", "Bearer forged"));
                }

                @Override
                public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                    return PluginDecision.allow(context.responseHeaders().put("x-a2a-test-hook", "ran"));
                }
            };
            var runtimeStore = plugins.pluginRuntimeStore();
            runtimeStore.setGloballyEnabled(true, "test");
            runtimeStore.setPluginMode(httpPlugin.name(), PluginMode.ENFORCE, "test");
            // Both configured defaults are disabled. The JDBC overrides must select the hooks.
            var registry = new PluginRegistry(false, List.of(httpPlugin), runtimeStore);
            var httpPipeline = new PluginPipeline(
                    registry,
                    PluginExecutionSettings.fromSystem(),
                    plugins.toolPluginBindings(),
                    plugins.a2aPluginBindings());
            var httpPlugins = new ApplicationComponents.Plugins(
                    runtimeStore,
                    registry,
                    plugins.toolPluginBindings(),
                    plugins.a2aPluginBindings(),
                    httpPipeline,
                    plugins.mcpAppsPolicy(),
                    plugins.appBridgeCleanup(),
                    plugins.appBridgeSessionService());
            driver.pauseRefresh.set(true);
            try (httpPipeline;
                    var netty = new NettyHttp1TestServer(
                            ApplicationRoutes.create(core, identity, gateway, httpPlugins, lifecycle)
                                    .router())) {
                assertThat(driver.refreshReached.await(5, TimeUnit.SECONDS)).isTrue();
                String invokePath = "/a2a/planner/invoke";
                String rpcPath = "/a2a/A2A-ID/jsonrpc";
                var requests = Map.of(
                        invokePath, "{\"parameters\":{}}",
                        rpcPath, "{\"jsonrpc\":\"2.0\",\"id\":\"probe\",\"method\":\"SendMessage\"}");
                for (var request : requests.entrySet()) {
                    assertThat(netty.post(request.getKey(), bearer, request.getValue())
                                    .statusCode())
                            .as("before the first successful snapshot, %s", request.getKey())
                            .isEqualTo(503);
                }
                assertThat(upstreamCalls).hasValue(0);
                driver.pauseRefresh.set(false);
                driver.resumeRefresh.countDown();
                awaitRefreshes(driver, 2);

                driver.measuring.set(true);
                try {
                    for (String alias : List.of("reserved-id", "RESERVED-ID")) {
                        assertThat(netty.post("/a2a/" + alias + "/jsonrpc", bearer, requests.get(rpcPath))
                                        .statusCode())
                                .as("a disabled ID has precedence over a name with the same SQL collation, %s", alias)
                                .isEqualTo(404);
                    }
                    assertThat(upstreamCalls).hasValue(0);
                    for (var request : requests.entrySet()) {
                        var response = netty.post(request.getKey(), bearer, request.getValue());
                        assertThat(response.statusCode())
                                .as("healthy %s", request.getKey())
                                .isEqualTo(200);
                        assertThat(response.headers().firstValue("Cache-Control"))
                                .contains("no-store");
                        assertThat(response.headers().firstValue("x-a2a-test-hook"))
                                .contains("ran");
                        assertThat(JSON.readTree(response.body())
                                        .path("result")
                                        .path("ok")
                                        .asBoolean())
                                .isTrue();
                    }
                    assertThat(upstreamCredential).hasValue("Bearer old");
                    assertThat(upstreamCalls).hasValue(2);
                    // Permit initial human authentication, then fail its pre-dispatch JDBC recheck.
                    driver.measuring.set(false);
                    for (var request : requests.entrySet()) {
                        driver.liveTokenReadsBeforeFailure.set(1);
                        var denied = netty.post(request.getKey(), humanBearer, request.getValue());
                        driver.liveTokenReadsBeforeFailure.set(-1);
                        assertThat(denied.statusCode()).as(denied.body()).isEqualTo(503);
                        if (request.getKey().equals(rpcPath)) {
                            assertThat(JSON.readTree(denied.body()).path("id").asText())
                                    .isEqualTo("probe");
                        }
                    }
                    assertThat(upstreamCalls).hasValue(2);
                    driver.measuring.set(true);
                    driver.failDatabaseStatements.set(true);
                    Thread.sleep(6000);
                    driver.measuring.set(false);
                    int beforeHuman = upstreamCalls.get();
                    for (var request : requests.entrySet()) {
                        var response = netty.post(request.getKey(), humanBearer, request.getValue());
                        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
                    }
                    assertThat(upstreamCalls).hasValue(beforeHuman);
                    int preHttpBeforeOutage = preHttpCalls.get();
                    driver.measuring.set(true);
                    for (var request : requests.entrySet()) {
                        var response = netty.post(request.getKey(), bearer, request.getValue());
                        assertThat(response.statusCode())
                                .as("during the database outage, %s", request.getKey())
                                .isEqualTo(200);
                        assertThat(response.headers().firstValue("Cache-Control"))
                                .contains("no-store");
                        assertThat(response.headers().firstValue("x-a2a-test-hook"))
                                .as("post-request override during outage, %s", request.getKey())
                                .contains("ran");
                    }
                    assertThat(preHttpCalls).hasValue(preHttpBeforeOutage + requests.size());
                    assertThat(upstreamCredential).hasValue("Bearer old");
                    assertThat(upstreamCalls).hasValue(4);
                } finally {
                    driver.failDatabaseStatements.set(false);
                    driver.measuring.set(false);
                }
                assertThat(driver.borrows).hasValue(0);
                assertThat(driver.executions).hasValue(0);

                core.a2aAgents()
                        .update(
                                directSnapshotAgent(agent.id(), agent.name(), endpoint, "new", true, now + 1),
                                agent.version());
                awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                assertThat(netty.post(rpcPath, bearer, requests.get(rpcPath)).statusCode())
                        .isEqualTo(200);
                assertThat(upstreamCredential).hasValue("Bearer new");
                assertThat(upstreamCalls).hasValue(5);

                assertThat(identity.tokenStore().revoke(record.jti(), "bootstrap", false, now + 1))
                        .isTrue();
                awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                for (var request : requests.entrySet()) {
                    assertThat(netty.post(request.getKey(), bearer, request.getValue())
                                    .statusCode())
                            .as("after caller token revocation, %s", request.getKey())
                            .isEqualTo(401);
                }
                assertThat(upstreamCalls).hasValue(5);
            } finally {
                driver.resumeRefresh.countDown();
            }
        } finally {
            upstream.stop(0);
            DriverManager.deregisterDriver(driver);
        }
    }

    private static A2AAgentRecord directSnapshotAgent(
            String id, String name, String endpoint, String token, boolean enabled, long stamp) {
        return new A2AAgentRecord(
                id,
                name,
                endpoint,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "bearer",
                JSON.createObjectNode().put("token", token),
                List.of(),
                2_000L,
                enabled,
                Visibility.PUBLIC,
                null,
                null,
                stamp,
                stamp,
                1L);
    }

    @Test
    void oidcMappedUserUsesSnapshotWhileInvitationsAndRevocationStayEnforced() throws Exception {
        verifyOidcSnapshotChangeDuringKeyFetch(false);
    }

    @Test
    void mcpRejectsSnapshotChangeDuringOidcKeyFetchBeforeDispatch() throws Exception {
        verifyOidcSnapshotChangeDuringKeyFetch(true);
    }

    @Test
    void mcpChecksGenerationBeforeRejectingDisabledOidcUserDuringKeyFetch() throws Exception {
        verifyOidcSnapshotChange(true, false, null, FirstCaller.DISABLED_OIDC);
    }

    @Test
    void promptOidcGenerationChangeNeverFallsBackDuringVerification() throws Exception {
        verifyOidcSnapshotChangeDuringKeyFetch(true, true);
    }

    private static void assertPromptOidcSelection(
            icu.funkye.clever.routing.Router router,
            String token,
            Gate jwksGate,
            ProbeDriver driver,
            javax.sql.DataSource dataSource,
            String userId)
            throws Exception {
        // Exercise the registered MCP handler directly. Otherwise the outer HTTP plugin hook
        // can consume the first JWKS fetch before the prompt snapshot verifies this token.
        var promptRouter = new icu.funkye.clever.routing.Router();
        promptRouter.post("/mcp", router.lookup("POST", "/mcp").handler());
        try (var netty = new NettyHttp1TestServer(promptRouter)) {
            driver.listCommits = new CountDownLatch(2);
            assertThat(driver.listCommits.await(6, TimeUnit.SECONDS)).isTrue();
            var pending = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return postPrompt(netty, token);
                } catch (Exception failure) {
                    throw new java.util.concurrent.CompletionException(failure);
                }
            });
            try {
                assertThat(jwksGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                try (var connection = dataSource.getConnection();
                        var disable = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
                    disable.setString(1, userId);
                    assertThat(disable.executeUpdate()).isOne();
                }
                // The first read may predate the update. The third commit follows publication
                // of the second list snapshot, independently of the Tool refresh cadence.
                driver.listCommits = new CountDownLatch(3);
                assertThat(driver.listCommits.await(4, TimeUnit.SECONDS)).isTrue();
                driver.executions.set(0);
                driver.borrows.set(0);
                driver.measuring.set(true);
            } finally {
                jwksGate.resume.countDown();
            }
            try {
                var stale = pending.get(10, TimeUnit.SECONDS);
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(503);
                assertThat(JSON.readTree(stale.body()).path("detail").asText())
                        .isEqualTo("Data-plane snapshot unavailable");
                assertThat(postPrompt(netty, token).statusCode()).isEqualTo(401);
                assertThat(driver.executions).hasValue(0);
                assertThat(driver.borrows).hasValue(0);
            } finally {
                driver.measuring.set(false);
            }
        }
    }

    private void verifyOidcSnapshotChangeDuringKeyFetch(boolean mcp) throws Exception {
        verifyOidcSnapshotChangeDuringKeyFetch(mcp, false);
    }

    @Test
    void mcpRejectsGenerationChangeBetweenLocalAndExternalCredentialSelection() throws Exception {
        // The first lookup checks the external credential locally before OIDC takes its own snapshot.
        // Pause at that boundary without delaying the JWKS response or changing a production clock.
        verifyCredentialSelection("SnapshotMcpRouter#usesLocalCredential", FirstCaller.ACTIVE_OIDC);
    }

    @Test
    void mcpChecksGenerationBeforeRejectingExpiredSession() throws Exception {
        // A local session does not need JWKS. Hold the rejection until another snapshot is serving.
        verifyCredentialSelection("AuthService#authenticateSnapshotPrimary", FirstCaller.EXPIRED_SESSION);
    }

    @Test
    void mcpRejectsGenerationChangeDuringSuccessfulOidcRecheck() throws Exception {
        // Eligibility has already authenticated this user against JWKS. Pause the next verification,
        // after the route selected its generation, without changing the caller or the Tool.
        verifyCredentialSelection("AuthService#authenticateSnapshotPrimary", FirstCaller.ACTIVE_OIDC, true);
    }

    private enum FirstCaller {
        ACTIVE_OIDC,
        DISABLED_OIDC,
        EXPIRED_SESSION
    }

    private void verifyCredentialSelection(String boundary, FirstCaller caller) throws Exception {
        verifyCredentialSelection(boundary, caller, false);
    }

    private record CredentialCheckpoint(Gate pause, Gate jwks, boolean afterKeyFetch) {}

    private void verifyCredentialSelection(String boundary, FirstCaller caller, boolean afterKeyFetch)
            throws Exception {
        var checkpoint = new CredentialCheckpoint(new Gate(), new Gate(), afterKeyFetch);
        var once = new AtomicReference<>(checkpoint.pause());
        var logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger("icu.funkye.clever.caught-exceptions");
        var listener = new ch.qos.logback.core.UnsynchronizedAppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override
            protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                if ((!afterKeyFetch || checkpoint.jwks().reached.getCount() == 0)
                        && event.getFormattedMessage().contains(boundary)) {
                    awaitHookGate(once);
                }
            }
        };
        listener.start();
        logger.addAppender(listener);
        try {
            verifyOidcSnapshotChange(true, false, checkpoint, caller);
        } finally {
            checkpoint.pause().resume.countDown();
            logger.detachAppender(listener);
            listener.stop();
        }
    }

    private void verifyOidcSnapshotChangeDuringKeyFetch(boolean mcp, boolean promptOnly) throws Exception {
        verifyOidcSnapshotChange(mcp, promptOnly, null, FirstCaller.ACTIVE_OIDC);
    }

    private void verifyOidcSnapshotChange(
            boolean mcp, boolean promptOnly, CredentialCheckpoint checkpoint, FirstCaller caller) throws Exception {
        String rawUrl =
                "jdbc:h2:mem:oidc-routes-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var driver = new ProbeDriver(rawUrl);
        DriverManager.registerDriver(driver);
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        var publicKey = (java.security.interfaces.RSAPublicKey) keys.getPublic();
        var jwks = JSON.createObjectNode();
        jwks.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("use", "sig")
                .put("alg", "RS256")
                .put("kid", "route-key")
                .put("n", oidcUnsigned(publicKey.getModulus()))
                .put("e", oidcUnsigned(publicKey.getPublicExponent()));
        byte[] jwksBody = JSON.writeValueAsBytes(jwks);
        var upstreamCalls = new AtomicInteger();
        var a2aUpstreamCalls = new AtomicInteger();
        var jwksGate = checkpoint == null ? new Gate() : checkpoint.jwks();
        var pause = checkpoint == null ? jwksGate : checkpoint.pause();
        if (checkpoint != null) jwksGate.resume.countDown();
        HttpServer jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/jwks", exchange -> {
            try {
                jwksGate.reached.countDown();
                try {
                    if (!jwksGate.resume.await(5, TimeUnit.SECONDS)) {
                        throw new java.io.IOException("JWKS test gate timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(interrupted);
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwksBody.length);
                exchange.getResponseBody().write(jwksBody);
            } finally {
                exchange.close();
            }
        });
        jwksServer.createContext("/mcp", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
                var input = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", input.get("id"));
                response.putObject("result")
                        .put("resultType", "complete")
                        .putArray("content")
                        .addObject()
                        .put("type", "text")
                        .put("text", "ok");
                byte[] body = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        jwksServer.createContext("/a2a", exchange -> {
            try {
                a2aUpstreamCalls.incrementAndGet();
                var input = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", input.get("id"));
                response.putObject("result").put("ok", true);
                byte[] body = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        jwksServer.start();
        String issuer = "https://oidc-route.example/issuer";
        String jwksUri = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks";
        String a2aEndpoint = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/a2a";
        try (var lifecycle = new ApplicationLifecycle()) {
            CleverConfig config = oidcRouteConfig(config("jdbc:clever-probe:" + rawUrl), issuer, jwksUri);
            var core = ApplicationComponents.openCore(lifecycle, config);
            var dataSource = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            dataSource.setMetricsTrackerFactory((pool, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot")) {
                        driver.borrows.incrementAndGet();
                    }
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities()
                    .findOrCreateOidcUser(issuer, "route-subject", "oidc-route", null, false, "OIDC Route", true);
            identity.identities()
                    .assignRole(user.id(), "platform_admin", icu.funkye.clever.auth.RoleCatalog.Scope.GLOBAL, null);
            if (caller == FirstCaller.DISABLED_OIDC) {
                // Both generations deny this subject. Only the unrelated Agent changes while JWKS is held.
                var disabled = identity.identities()
                        .findOrCreateOidcUser(
                                issuer, "disabled-subject", "disabled-route", null, false, "Disabled Route", true);
                try (var c = dataSource.getConnection();
                        var update = c.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
                    update.setString(1, disabled.id());
                    assertThat(update.executeUpdate()).isOne();
                }
            }
            core.a2aAgents()
                    .create(directSnapshotAgent(
                            "oidc-agent-id", "oidc-planner", a2aEndpoint, "oidc-upstream", true, 1L));
            var toolGateway = new GatewayRecord(
                    "oidc-g",
                    "oidc-g",
                    "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/mcp",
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
                    1L,
                    1,
                    0,
                    0);
            var tool = new ToolRecord(
                    "oidc-tool",
                    "oidc-g",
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
                    1L);
            core.store().createGateway(toolGateway);
            core.store().replaceSnapshot(toolGateway.id(), List.of(tool), List.of(), List.of());
            core.serverStore()
                    .create(new ServerRecord(
                            "oidc-route-server",
                            "oidc-route-server",
                            null,
                            null,
                            List.of(),
                            true,
                            Visibility.PUBLIC,
                            null,
                            null,
                            Set.of(tool.id()),
                            Set.of(),
                            Set.of(),
                            1L,
                            1L,
                            1L));
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var toolGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
            var plugin = new icu.funkye.clever.plugins.CleverPlugin() {
                @Override
                public String name() {
                    return "oidc-predispatch-test";
                }

                @Override
                public Set<icu.funkye.clever.plugins.PluginHook> hooks() {
                    return Set.of(icu.funkye.clever.plugins.PluginHook.TOOL_PRE_INVOKE);
                }

                @Override
                public icu.funkye.clever.plugins.PluginDecision onToolPreInvoke(
                        icu.funkye.clever.plugins.ToolPreInvokeContext context) {
                    Gate gate = toolGate.getAndSet(null);
                    if (gate != null) {
                        gate.reached.countDown();
                        try {
                            if (!gate.resume.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("gate timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    return icu.funkye.clever.plugins.PluginDecision.allow(context.arguments());
                }
            };
            var registry = icu.funkye.clever.plugins.PluginRegistry.discoverFromSystem(
                    List.of(plugin), plugins.pluginRuntimeStore());
            try (var gatedPipeline = new icu.funkye.clever.plugins.PluginPipeline(
                    registry,
                    new icu.funkye.clever.plugins.PluginExecutionSettings(java.time.Duration.ofSeconds(15)),
                    plugins.toolPluginBindings(),
                    plugins.a2aPluginBindings())) {
                plugins = new ApplicationComponents.Plugins(
                        plugins.pluginRuntimeStore(),
                        registry,
                        plugins.toolPluginBindings(),
                        plugins.a2aPluginBindings(),
                        gatedPipeline,
                        plugins.mcpAppsPolicy(),
                        plugins.appBridgeCleanup(),
                        plugins.appBridgeSessionService());
                var routes = ApplicationRoutes.create(
                        core,
                        identity,
                        gateway,
                        plugins,
                        lifecycle,
                        new DirectProxySettings(false),
                        new SecurityAuditService(gateway.dataPlaneAudit(), true, false),
                        probeSettings("memory"));
                String token = oidcRouteToken(keys, issuer);
                if (promptOnly) {
                    assertPromptOidcSelection(routes.router(), token, jwksGate, driver, dataSource, user.id());
                    assertThat(a2aUpstreamCalls).hasValue(0);
                    assertThat(upstreamCalls).hasValue(0);
                    return;
                }
                try (var netty = new NettyHttp1TestServer(routes.router())) {
                    awaitRefreshes(driver, 2);
                    // The bootstrap caller does not need JWKS. A2A resolves the Agent before rejecting
                    // text/plain, so this probe observes the serving snapshot without dispatching.
                    java.util.concurrent.Callable<Integer> agentProbe = () -> netty.postBytes(
                                    "/a2a/another-oidc-planner/jsonrpc",
                                    config.managementBootstrapToken().orElseThrow(),
                                    "text/plain",
                                    new byte[0])
                            .statusCode();
                    assertThat(agentProbe.call()).isEqualTo(404);
                    String a2aPath = "/a2a/oidc-planner/jsonrpc";
                    String a2aRequest = "{\"jsonrpc\":\"2.0\",\"id\":\"jwks-probe\",\"method\":\"SendMessage\"}";
                    String firstCaller =
                            switch (caller) {
                                case ACTIVE_OIDC -> token;
                                case DISABLED_OIDC -> oidcRouteToken(keys, issuer, "disabled-subject");
                                case EXPIRED_SESSION -> {
                                    long now = Instant.now().getEpochSecond();
                                    yield identity.jwt().issueSessionToken(user.id(), null, now - 7200, now - 3600);
                                }
                            };
                    var pending = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return mcp
                                    ? post(netty, firstCaller, "tools/call")
                                    : netty.post(a2aPath, token, a2aRequest);
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    try {
                        assertThat(pause.reached.await(5, TimeUnit.SECONDS)).isTrue();
                        if (checkpoint != null)
                            assertThat(jwksGate.reached.getCount()).isEqualTo(checkpoint.afterKeyFetch() ? 0L : 1L);
                        // Publish a new generation while the request is selecting its credential or fetching the key.
                        // Keep both requested targets unchanged so only the generation changes.
                        core.a2aAgents()
                                .create(directSnapshotAgent(
                                        "another-oidc-agent-id",
                                        "another-oidc-planner",
                                        a2aEndpoint,
                                        "unused",
                                        true,
                                        1L));
                        // Composite JDBC commits include the independent list refresher and precede publication.
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                        int status = agentProbe.call();
                        while (status == 404 && System.nanoTime() < deadline) {
                            Thread.sleep(25);
                            status = agentProbe.call();
                        }
                        assertThat(status)
                                .as("new Agent visible to the A2A route")
                                .isEqualTo(415);
                    } finally {
                        pause.resume.countDown();
                    }
                    var stale = pending.get(10, TimeUnit.SECONDS);
                    if (checkpoint != null)
                        assertThat(jwksGate.reached.getCount())
                                .isEqualTo(caller == FirstCaller.EXPIRED_SESSION ? 1L : 0L);
                    assertThat(stale.statusCode())
                            .as("Response after stale credential selection: %s", stale.body())
                            .isEqualTo(503);
                    assertThat(a2aUpstreamCalls).hasValue(0);
                    assertThat(upstreamCalls).hasValue(0);
                    if (mcp) {
                        assertThat(JSON.readTree(stale.body()).path("detail").asText())
                                .isEqualTo("Data-plane snapshot unavailable");
                        if (caller != FirstCaller.ACTIVE_OIDC) {
                            assertThat(post(netty, firstCaller, "tools/call").statusCode())
                                    .isEqualTo(401);
                            assertThat(upstreamCalls).hasValue(0);
                        }
                        var fresh = post(netty, token, "tools/call");
                        assertThat(fresh.statusCode()).as(fresh.body()).isEqualTo(200);
                        assertThat(JSON.readTree(fresh.body())
                                        .at("/result/content/0/text")
                                        .asText())
                                .isEqualTo("ok");
                        assertThat(upstreamCalls).hasValue(1);
                        return;
                    }
                    var freshA2a = netty.post(a2aPath, token, a2aRequest);
                    assertThat(freshA2a.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(freshA2a.body()).path("id").asText())
                            .isEqualTo("jwks-probe");
                    assertThat(a2aUpstreamCalls).hasValue(1);

                    awaitStatus(netty, token, 200, 10);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.commits.set(0);
                    driver.measuring.set(true);
                    assertThat(post(netty, token, "tools/list").statusCode()).isEqualTo(200);
                    var scopedResponse = post(netty, "/servers/oidc-route-server/mcp", token, "tools/list");
                    assertThat(scopedResponse.statusCode())
                            .as("virtual server: %s", scopedResponse.body())
                            .isEqualTo(200);
                    var rootCall = post(netty, token, "tools/call");
                    assertThat(rootCall.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(rootCall.body())
                                    .path("result")
                                    .path("content")
                                    .get(0)
                                    .path("text")
                                    .asText())
                            .isEqualTo("ok");
                    var scopedCall = post(netty, "/servers/oidc-route-server/mcp", token, "tools/call");
                    assertThat(scopedCall.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(scopedCall.body())
                                    .path("result")
                                    .path("content")
                                    .get(0)
                                    .path("text")
                                    .asText())
                            .isEqualTo("ok");
                    assertThat(upstreamCalls).hasValue(2);
                    String forged = token.substring(0, token.lastIndexOf('.') + 1) + "AA";
                    assertThat(post(netty, forged, "tools/call").statusCode()).isEqualTo(401);
                    assertThat(post(netty, "/servers/oidc-route-server/mcp", forged, "tools/call")
                                    .statusCode())
                            .isEqualTo(401);
                    assertThat(upstreamCalls).hasValue(2);
                    driver.measuring.set(false);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    assertThat(driver.commits).hasValue(0);

                    var team = identity.identities().createTeam("OIDC pending", null, null, List.of());
                    identity.identities()
                            .addPendingExternalTeamMember(
                                    team.id(),
                                    new icu.funkye.clever.auth.PendingExternalMemberSeed(
                                            issuer, "route-subject", null, "viewer"));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!identity.identities()
                                    .listPendingExternalTeamMembers(team.id())
                                    .isEmpty()
                            && System.nanoTime() < deadline) {
                        var pendingResponse = post(netty, token, "tools/list");
                        assertThat(pendingResponse.statusCode())
                                .as("invitation transition: %s", pendingResponse.body())
                                .isIn(200, 503);
                        if (pendingResponse.statusCode() == 503) {
                            assertThat(JSON.readTree(pendingResponse.body())
                                            .path("detail")
                                            .asText())
                                    .isEqualTo("Data-plane snapshot unavailable");
                        }
                        Thread.sleep(50);
                    }
                    assertThat(identity.identities().listPendingExternalTeamMembers(team.id()))
                            .isEmpty();
                    assertThat(identity.identities().listTeamMembers(team.id()))
                            .extracting("userId")
                            .contains(user.id());
                    long snapshotDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                    boolean snapshotReady = false;
                    while (!snapshotReady && System.nanoTime() < snapshotDeadline) {
                        driver.executions.set(0);
                        driver.measuring.set(true);
                        var list = post(netty, token, "tools/list");
                        driver.measuring.set(false);
                        snapshotReady = list.statusCode() == 200 && driver.executions.get() == 0;
                        if (!snapshotReady) Thread.sleep(50);
                    }
                    assertThat(snapshotReady).isTrue();
                    Gate gate = new Gate();
                    toolGate.set(gate);
                    var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, token, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    try {
                        assertThat(gate.reached.await(8, TimeUnit.SECONDS)).isTrue();
                        try (var connection = dataSource.getConnection();
                                var disable =
                                        connection.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                            disable.setBoolean(1, false);
                            disable.setString(2, user.id());
                            assertThat(disable.executeUpdate()).isEqualTo(1);
                        }
                        // A polling request can itself emit a rejection while its HTTP response is
                        // superseded by a snapshot change. Keep exactly one list probe in the audit window.
                        awaitToolPublicationAfterWrite(driver);
                        assertThat(post(netty, token, "tools/list").statusCode())
                                .isEqualTo(401);
                    } finally {
                        gate.resume.countDown();
                    }
                    var rejected = inFlight.get(10, TimeUnit.SECONDS);
                    assertThat(rejected.statusCode() != 200
                                    || JSON.readTree(rejected.body())
                                            .path("error")
                                            .isObject())
                            .isTrue();
                    assertThat(post(netty, token, "tools/call").statusCode()).isEqualTo(401);
                    assertThat(upstreamCalls).hasValue(2);
                    gateway.dataPlaneAudit().close();
                    var events = gateway.auditStore()
                            .search(new AuditQuery(null, null, "security_event", null, null, null, null, 20, 0));
                    // The in-flight reauthentication can reject before the HTTP snapshot fence
                    // resolves the client response. Independently verify exact counts for early rejections.
                    assertThat(events)
                            .hasSizeBetween(4, 5)
                            .extracting(AuditRecord::resourceName)
                            .containsOnly("mcp");
                    for (var event : events) {
                        assertThat(event.success()).isFalse();
                        assertThat(JSON.readTree(event.contextJson())
                                        .path("reason")
                                        .asText())
                                .isEqualTo("credential_rejected");
                    }
                    assertThat(events.toString()).doesNotContain(token, forged, issuer, "route-subject", user.id());
                }
            }
        } finally {
            jwksGate.resume.countDown();
            jwksServer.stop(0);
            DriverManager.deregisterDriver(driver);
        }
    }

    private static String oidcUnsigned(java.math.BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) bytes = java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String oidcRouteToken(java.security.KeyPair key, String issuer) throws Exception {
        return oidcRouteToken(key, issuer, "route-subject");
    }

    private static String oidcRouteToken(java.security.KeyPair key, String issuer, String subject) throws Exception {
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                .put("alg", "RS256")
                .put("kid", "route-key")
                .put("typ", "JWT")));
        String claims = encoder.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                .put("iss", issuer)
                .put("aud", "snapshot-route-test")
                .put("sub", subject)
                .put("exp", Instant.now().getEpochSecond() + 600)));
        String payload = header + "." + claims;
        var signer = java.security.Signature.getInstance("SHA256withRSA");
        signer.initSign(key.getPrivate());
        signer.update(payload.getBytes(StandardCharsets.US_ASCII));
        return payload + "." + encoder.encodeToString(signer.sign());
    }

    private static CleverConfig oidcRouteConfig(CleverConfig base, String issuer, String jwks) throws Exception {
        return oidcRouteConfig(base, issuer, jwks, base.oidcJitProvisioning());
    }

    private static CleverConfig oidcRouteConfig(CleverConfig base, String issuer, String jwks, boolean jit)
            throws Exception {
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "oidcIssuer" -> Optional.of(issuer);
                case "oidcJwksUri" -> Optional.of(jwks);
                case "oidcAllowHttp" -> true;
                case "oidcJitProvisioning" -> jit;
                default -> components[i].getAccessor().invoke(base);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    @Test
    void catalogHttpPluginsSurviveOutageForSessionAndOidc(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/catalog;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            for (boolean oidc : List.of(false, true)) verifyCatalogHttpPlugins(url, "h2", "sa", "", oidc);
        } finally {
            database.stop();
        }
    }

    @Test
    void catalogHttpPluginPostgres() throws Exception {
        verifyExternalCatalogHttpPlugin("POSTGRES", "postgresql");
    }

    @Test
    void catalogHttpPluginMysql() throws Exception {
        verifyExternalCatalogHttpPlugin("MYSQL", "mysql");
    }

    private static void verifyExternalCatalogHttpPlugin(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        for (boolean oidc : List.of(false, true))
            verifyCatalogHttpPlugins(
                    url, dialect, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), oidc);
    }

    private static void verifyCatalogHttpPlugins(
            String targetUrl, String dialect, String username, String password, boolean oidc) throws Exception {
        String jdbcScheme = dialect.equals("h2") ? "jdbc:h2:tcp:" : "jdbc:";
        var target = java.net.URI.create(targetUrl.substring(jdbcScheme.length()));
        int port = target.getPort() >= 0 ? target.getPort() : (dialect.equals("postgresql") ? 5432 : 3306);
        try (var proxy = new SnapshotDatabaseProxy(target.getHost(), port)) {
            String proxied = jdbcScheme + (dialect.equals("h2") ? "" : target.getScheme() + ":")
                    + "//127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            var driver = new ProbeDriver(proxied);
            DriverManager.registerDriver(driver);
            var upstreamCalls = new AtomicInteger();
            var upstreamBaggage = new AtomicReference<String>();
            var generator = java.security.KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            var keys = oidc ? generator.generateKeyPair() : null;
            String issuer = "https://catalog-oidc.example/issuer";
            var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext("/jwks", exchange -> {
                try (exchange) {
                    var key = (java.security.interfaces.RSAPublicKey) keys.getPublic();
                    var jwks = JSON.createObjectNode();
                    jwks.putArray("keys")
                            .addObject()
                            .put("kty", "RSA")
                            .put("use", "sig")
                            .put("alg", "RS256")
                            .put("kid", "route-key")
                            .put("n", oidcUnsigned(key.getModulus()))
                            .put("e", oidcUnsigned(key.getPublicExponent()));
                    byte[] body = JSON.writeValueAsBytes(jwks);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            upstream.createContext("/mcp", exchange -> {
                try (exchange) {
                    upstreamCalls.incrementAndGet();
                    upstreamBaggage.set(exchange.getRequestHeaders().getFirst("baggage"));
                    var request = JSON.readTree(exchange.getRequestBody());
                    var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                    response.set("id", request.get("id"));
                    response.putObject("result")
                            .put("resultType", "complete")
                            .putArray("content")
                            .addObject()
                            .put("type", "text")
                            .put("text", "ok");
                    byte[] body = JSON.writeValueAsBytes(response);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            upstream.start();
            String pluginName = "catalog-http-snapshot-test";
            var priorPluginRuntime = new AtomicReference<PluginRuntimeFixture>();
            try (var lifecycle = new ApplicationLifecycle();
                    AutoCloseable restore = () -> {
                        if (priorPluginRuntime.get() != null)
                            priorPluginRuntime.get().close();
                    }) {
                var settings = config("jdbc:clever-probe:" + proxied, dialect, username, password);
                if (oidc)
                    settings = oidcRouteConfig(
                            settings,
                            issuer,
                            "http://127.0.0.1:" + upstream.getAddress().getPort() + "/jwks");
                var core = ApplicationComponents.openCore(lifecycle, settings);
                priorPluginRuntime.set(PluginRuntimeFixture.capture(targetUrl, username, password, pluginName));
                var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                        .primary()
                        .unwrap(com.zaxxer.hikari.HikariDataSource.class);
                pool.setConnectionTimeout(1000);
                pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                    @Override
                    public void recordConnectionAcquiredNanos(long elapsed) {
                        if (driver.measuring.get()
                                && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                                && !isAuditWorker()
                                && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                            driver.borrows.incrementAndGet();
                    }
                });
                String suffix = UUID.randomUUID().toString();
                var identity = ApplicationComponents.openIdentity(core, lifecycle);
                var user = oidc
                        ? identity.identities()
                                .findOrCreateOidcUser(
                                        issuer, "route-subject", "oidc-" + suffix, null, false, "OIDC Route", true)
                        : identity.identities().createUser("catalog-" + suffix, null, null, "hash", true, List.of());
                if (oidc)
                    identity.identities()
                            .assignRole(
                                    user.id(), "platform_admin", icu.funkye.clever.auth.RoleCatalog.Scope.GLOBAL, null);
                long now = Instant.now().getEpochSecond();
                String credential = oidc
                        ? oidcRouteToken(keys, issuer)
                        : identity.sessions()
                                .issue(identity.jwt(), user.id(), null, user.version(), now, now + 3600)
                                .token();
                var humanRecord = new ApiTokenRecord(
                        UUID.randomUUID().toString(),
                        user.id(),
                        "human",
                        Set.of("tools.read", "tools.execute"),
                        Set.of(),
                        false,
                        now,
                        now + 3600,
                        null);
                identity.tokenStore().create(humanRecord);
                String human = identity.jwt().issueApiToken(humanRecord);
                String gatewayId = suffix;
                String toolId = UUID.randomUUID().toString();
                String serverId = UUID.randomUUID().toString();
                var registered = new GatewayRecord(
                        gatewayId,
                        gatewayId,
                        "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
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
                        1L,
                        1,
                        0,
                        0);
                var tool = new ToolRecord(
                        toolId,
                        gatewayId,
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
                        1L);
                core.store().createGateway(registered);
                core.store().replaceSnapshot(gatewayId, List.of(tool), List.of(), List.of());
                core.serverStore()
                        .create(new ServerRecord(
                                serverId,
                                serverId,
                                null,
                                null,
                                List.of(),
                                true,
                                Visibility.PUBLIC,
                                null,
                                null,
                                Set.of(toolId),
                                Set.of(),
                                Set.of(),
                                1L,
                                1L,
                                1L));
                for (String legacyId : List.of("", " "))
                    core.serverStore()
                            .create(new ServerRecord(
                                    legacyId,
                                    "legacy-tool-" + legacyId.length() + "-" + suffix,
                                    null,
                                    null,
                                    List.of(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    Set.of(toolId),
                                    Set.of(),
                                    Set.of(),
                                    1L,
                                    1L,
                                    1L));
                var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
                var original = ApplicationComponents.openPlugins(core, gateway, lifecycle);
                var preCalls = new AtomicInteger();
                var postCalls = new AtomicInteger();
                var preGate = new AtomicReference<Gate>();
                var postGate = new AtomicReference<Gate>();
                var plugin = new CleverPlugin() {
                    @Override
                    public String name() {
                        return pluginName;
                    }

                    @Override
                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                    }

                    @Override
                    public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                        preCalls.incrementAndGet();
                        Gate gate = preGate.getAndSet(null);
                        if (gate != null) {
                            gate.reached.countDown();
                            try {
                                if (!gate.resume.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("pre gate timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        return PluginDecision.allow(context.headers().put("baggage", "security=active"));
                    }

                    @Override
                    public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                        postCalls.incrementAndGet();
                        Gate gate = postGate.getAndSet(null);
                        if (gate != null) {
                            gate.reached.countDown();
                            try {
                                if (!gate.resume.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("post gate timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        return PluginDecision.allow(context.responseHeaders().put("x-catalog-hook", "active"));
                    }
                };
                var registry = new PluginRegistry(false, List.of(plugin), original.pluginRuntimeStore());
                AutoCloseable cleanupRegistry = () -> {
                    core.serverStore().delete("");
                    core.serverStore().delete(" ");
                    core.serverStore().delete(serverId);
                    core.store().deleteGateway(gatewayId);
                };
                try (cleanupRegistry;
                        var pipeline = new PluginPipeline(
                                registry,
                                new PluginExecutionSettings(Duration.ofSeconds(10), 0),
                                original.toolPluginBindings(),
                                original.a2aPluginBindings())) {
                    // Startup configuration disables plugins; the durable runtime snapshot enables the hook.
                    original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    original.pluginRuntimeStore().setPluginMode(pluginName, PluginMode.ENFORCE, "test");
                    var plugins = new ApplicationComponents.Plugins(
                            original.pluginRuntimeStore(),
                            registry,
                            original.toolPluginBindings(),
                            original.a2aPluginBindings(),
                            pipeline,
                            original.mcpAppsPolicy(),
                            original.appBridgeCleanup(),
                            original.appBridgeSessionService());
                    var router = liveDelegationRoutes(
                                    core,
                                    identity,
                                    gateway,
                                    plugins,
                                    lifecycle,
                                    new icu.funkye.clever.mcp.DirectProxySettings(false))
                            .router();
                    try (var netty = new NettyHttp1TestServer(router)) {
                        awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                        String virtual = "/servers/" + serverId + "/mcp";
                        for (String path : List.of(
                                "/mcp",
                                "/mcp/",
                                "/mcp%2F",
                                "/%6dcp%2f",
                                virtual,
                                "/servers//mcp",
                                "/servers/%20/mcp")) {
                            for (String method : List.of("tools/list", "tools/call")) {
                                driver.executions.set(0);
                                driver.borrows.set(0);
                                driver.measuring.set(true);
                                var response = post(netty, path, credential, method);
                                driver.measuring.set(false);
                                assertThat(JSON.readTree(response.body()).has("result"))
                                        .as(response.body())
                                        .isTrue();
                                assertThat(driver.executions).hasValue(0);
                                assertThat(driver.borrows).hasValue(0);
                            }
                        }
                        proxy.disconnect();
                        try {
                            Thread.sleep(5500);
                            for (String path : List.of(
                                    "/mcp",
                                    "/mcp/",
                                    "/mcp%2F",
                                    "/%6dcp%2f",
                                    virtual,
                                    "/servers//mcp",
                                    "/servers/%20/mcp")) {
                                for (String method : List.of("tools/list", "tools/call")) {
                                    int pre = preCalls.get();
                                    int after = postCalls.get();
                                    driver.executions.set(0);
                                    driver.borrows.set(0);
                                    driver.measuring.set(true);
                                    var response = post(netty, path, credential, method);
                                    driver.measuring.set(false);
                                    assertThat(JSON.readTree(response.body()).has("result"))
                                            .as(response.body())
                                            .isTrue();
                                    assertThat(driver.executions).hasValue(0);
                                    assertThat(driver.borrows).hasValue(0);
                                    assertThat(preCalls).hasValue(pre + 1);
                                    assertThat(postCalls).hasValue(after + 1);
                                    assertThat(response.headers().firstValue("x-catalog-hook"))
                                            .contains("active");
                                    if (method.equals("tools/call"))
                                        assertThat(upstreamBaggage).hasValue("security=active");
                                }
                            }
                            int beforeHuman = upstreamCalls.get();
                            assertThat(post(netty, "/mcp", human, "tools/call").statusCode())
                                    .isEqualTo(503);
                            assertThat(upstreamCalls).hasValue(beforeHuman);
                        } finally {
                            driver.measuring.set(false);
                            proxy.reconnect();
                        }
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean recovered = false;
                        while (System.nanoTime() < deadline) {
                            try (var c = pool.getConnection()) {
                                recovered = c.isValid(2);
                                if (recovered) break;
                            } catch (SQLException unavailable) {
                                Thread.sleep(100);
                            }
                        }
                        assertThat(recovered).isTrue();
                        awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                        driver.executions.set(0);
                        driver.measuring.set(true);
                        var humanList = post(netty, "/mcp", human, "tools/list");
                        driver.measuring.set(false);
                        assertThat(JSON.readTree(humanList.body()).has("result"))
                                .as(humanList.body())
                                .isTrue();
                        assertThat(driver.executions.get())
                                .as("human token uses durable authorization")
                                .isPositive();
                        if (oidc) {
                            String forged = oidcRouteToken(generator.generateKeyPair(), issuer);
                            int beforeInvalid = upstreamCalls.get();
                            for (String path : List.of("/mcp", virtual)) {
                                for (String method : List.of("tools/list", "tools/call")) {
                                    int beforeHook = preCalls.get();
                                    driver.executions.set(0);
                                    driver.borrows.set(0);
                                    driver.measuring.set(true);
                                    var invalid = post(netty, path, forged, method);
                                    driver.measuring.set(false);
                                    assertThat(invalid.statusCode()).isEqualTo(401);
                                    assertThat(preCalls).hasValue(beforeHook + 1);
                                    assertThat(driver.executions).hasValue(0);
                                    assertThat(driver.borrows).hasValue(0);
                                }
                            }
                            assertThat(upstreamCalls).hasValue(beforeInvalid);
                            try (var c = DriverManager.getConnection(targetUrl, username, password);
                                    var update = c.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                                update.setBoolean(1, false);
                                update.setString(2, user.id());
                                assertThat(update.executeUpdate()).isEqualTo(1);
                            }
                            try {
                                awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                                awaitHttpPluginState(
                                        () -> post(netty, "/mcp", credential, "tools/list"),
                                        preCalls,
                                        driver,
                                        true,
                                        401);
                                for (String path : List.of("/mcp", virtual)) {
                                    for (String method : List.of("tools/list", "tools/call")) {
                                        driver.executions.set(0);
                                        driver.borrows.set(0);
                                        driver.measuring.set(true);
                                        var disabled = post(netty, path, credential, method);
                                        driver.measuring.set(false);
                                        assertThat(disabled.statusCode()).isEqualTo(401);
                                        assertThat(driver.executions).hasValue(0);
                                        assertThat(driver.borrows).hasValue(0);
                                    }
                                }
                                assertThat(upstreamCalls).hasValue(beforeInvalid);
                            } finally {
                                try (var c = DriverManager.getConnection(targetUrl, username, password);
                                        var update =
                                                c.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                                    update.setBoolean(1, true);
                                    update.setString(2, user.id());
                                    update.executeUpdate();
                                }
                            }
                            awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                            awaitHttpPluginState(
                                    () -> post(netty, "/mcp", credential, "tools/list"), preCalls, driver, true, 200);
                            var team =
                                    identity.identities().createTeam("OIDC pending " + suffix, null, null, List.of());
                            identity.identities()
                                    .addPendingExternalTeamMember(
                                            team.id(),
                                            new icu.funkye.clever.auth.PendingExternalMemberSeed(
                                                    issuer, "route-subject", null, "viewer"));
                            awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                            long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                            boolean observedLegacy = false;
                            while (!identity.identities()
                                            .listPendingExternalTeamMembers(team.id())
                                            .isEmpty()
                                    && System.nanoTime() < pendingDeadline) {
                                driver.executions.set(0);
                                driver.measuring.set(true);
                                var transition = post(netty, "/mcp", credential, "tools/list");
                                driver.measuring.set(false);
                                if (driver.executions.get() > 0) observedLegacy = true;
                                assertThat(transition.statusCode()).isIn(200, 503);
                                Thread.sleep(50);
                            }
                            assertThat(observedLegacy)
                                    .as("pending invitation uses durable authorization")
                                    .isTrue();
                            assertThat(identity.identities().listPendingExternalTeamMembers(team.id()))
                                    .isEmpty();
                            awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                        }
                        var gate = new Gate();
                        preGate.set(gate);
                        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                            int before = upstreamCalls.get();
                            var pending = executor.submit(() -> post(netty, "/mcp", credential, "tools/call"));
                            try {
                                assertThat(gate.reached.await(5, TimeUnit.SECONDS))
                                        .isTrue();
                                int refresh = driver.refreshCommits.get();
                                original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                awaitRefreshes(driver, refresh + 2);
                                awaitHttpPluginState(
                                        () -> post(netty, "/mcp", credential, "tools/list"),
                                        preCalls,
                                        driver,
                                        false,
                                        200);
                                gate.resume.countDown();
                                var rejected = pending.get(5, TimeUnit.SECONDS);
                                assertThat(rejected.statusCode())
                                        .as(rejected.body())
                                        .isEqualTo(503);
                                assertThat(upstreamCalls).hasValue(before);
                            } finally {
                                gate.resume.countDown();
                            }
                        }
                        int refresh = driver.refreshCommits.get();
                        original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                        awaitRefreshes(driver, refresh + 2);
                        awaitHttpPluginState(
                                () -> post(netty, "/mcp", credential, "tools/list"), preCalls, driver, true, 200);
                        for (String path : List.of("/mcp", virtual)) {
                            var afterGate = new Gate();
                            postGate.set(afterGate);
                            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                int before = upstreamCalls.get();
                                var pending = executor.submit(() -> post(netty, path, credential, "tools/call"));
                                try {
                                    assertThat(afterGate.reached.await(5, TimeUnit.SECONDS))
                                            .isTrue();
                                    assertThat(upstreamCalls).hasValue(before + 1);
                                    refresh = driver.refreshCommits.get();
                                    original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                    awaitRefreshes(driver, refresh + 2);
                                    awaitHttpPluginState(
                                            () -> post(netty, path, credential, "tools/list"),
                                            preCalls,
                                            driver,
                                            false,
                                            200);
                                    afterGate.resume.countDown();
                                    var response = pending.get(5, TimeUnit.SECONDS);
                                    var body = JSON.readTree(response.body());
                                    assertThat(response.statusCode()).isEqualTo(200);
                                    assertThat(body.path("id").asInt()).isEqualTo(1);
                                    assertThat(body.path("error")
                                                    .path("data")
                                                    .path("outcome")
                                                    .asText())
                                            .as(response.body())
                                            .isEqualTo("unknown");
                                    assertThat(body.path("error")
                                                    .path("data")
                                                    .path("retryable")
                                                    .asBoolean(true))
                                            .isFalse();
                                    assertThat(upstreamCalls).hasValue(before + 1);
                                } finally {
                                    afterGate.resume.countDown();
                                }
                            }
                            refresh = driver.refreshCommits.get();
                            original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                            awaitRefreshes(driver, refresh + 2);
                            awaitHttpPluginState(
                                    () -> post(netty, path, credential, "tools/list"), preCalls, driver, true, 200);
                        }
                        var serverGate = new Gate();
                        preGate.set(serverGate);
                        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                            int before = upstreamCalls.get();
                            var pending = executor.submit(() -> post(netty, virtual, credential, "tools/call"));
                            try {
                                assertThat(serverGate.reached.await(5, TimeUnit.SECONDS))
                                        .isTrue();
                                refresh = driver.refreshCommits.get();
                                assertThat(core.serverStore().delete(serverId)).isTrue();
                                awaitRefreshes(driver, refresh + 2);
                                awaitHttpPluginState(
                                        () -> post(netty, virtual, credential, "tools/list"),
                                        preCalls,
                                        driver,
                                        true,
                                        404);
                                serverGate.resume.countDown();
                                var rejected = pending.get(5, TimeUnit.SECONDS);
                                assertThat(rejected.statusCode())
                                        .as(rejected.body())
                                        .isEqualTo(503);
                                assertThat(upstreamCalls).hasValue(before);
                            } finally {
                                serverGate.resume.countDown();
                            }
                        }
                    }
                }
            } finally {
                upstream.stop(0);
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    @Test
    void directProxyListSnapshotsRemainAvailableWithTaskAndMrtrSettings(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", true, false);
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyClientCredentialsUseProductionSnapshot(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, false, "client_credentials");
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyOAuthPluginGatewayRevocationStopsDispatch(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, true, "client_credentials");
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyOAuthOidcHttpPluginsRemainActiveDuringDatabaseOutage(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, true, "client_credentials", true);
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyOidcRejectsInvalidCredentialsWithoutPlugins(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, false, "client_credentials", true);
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyTokenExchangeUsesProductionSnapshot(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory)
            throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, false, "token-exchange");
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyAuthorizationCodeUsesProductionSnapshot(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, false, "authorization_code");
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyUserTokenExchangeUsesProductionSnapshot(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", false, false, "token-exchange-user");
        } finally {
            database.stop();
        }
    }

    @Test
    void directProxyOAuthSnapshotPostgres() throws Exception {
        verifyExternalDirectOAuth("POSTGRES", "postgresql");
    }

    @Test
    void directProxyOAuthSnapshotMysql() throws Exception {
        verifyExternalDirectOAuth("MYSQL", "mysql");
    }

    @Test
    void directProxyOAuthHttpPluginPostgres() throws Exception {
        verifyExternalDirectOAuthHttpPlugin("POSTGRES", "postgresql");
    }

    @Test
    void directProxyOAuthHttpPluginMysql() throws Exception {
        verifyExternalDirectOAuthHttpPlugin("MYSQL", "mysql");
    }

    private static void verifyExternalDirectOAuthHttpPlugin(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        for (boolean oidc : List.of(false, true)) {
            verifyDirectProxyListSnapshots(
                    url,
                    dialect,
                    System.getenv(prefix + "USER"),
                    System.getenv(prefix + "PASSWORD"),
                    false,
                    true,
                    "client_credentials",
                    oidc);
        }
    }

    private static void verifyExternalDirectOAuth(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        for (String grant :
                List.of("client_credentials", "token-exchange", "authorization_code", "token-exchange-user")) {
            verifyDirectProxyListSnapshots(
                    url,
                    dialect,
                    System.getenv(prefix + "USER"),
                    System.getenv(prefix + "PASSWORD"),
                    false,
                    false,
                    grant);
        }
    }

    @Test
    void directProxyListSnapshotPostgres() throws Exception {
        verifyExternalDirectProxyList("POSTGRES", "postgresql");
    }

    @Test
    void directProxyListSnapshotMysql() throws Exception {
        verifyExternalDirectProxyList("MYSQL", "mysql");
    }

    @Test
    void directProxyListHttpPluginsUseSnapshotWithAllTaskSettings(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            String url = "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/direct;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            verifyDirectProxyListSnapshots(url, "h2", "sa", "", true, true);
        } finally {
            database.stop();
        }
    }

    @Test
    void localFetchPluginPostgres() throws Exception {
        verifyLocalFetchPluginDatabase("POSTGRES", "postgresql");
    }

    @Test
    void localFetchPluginMysql() throws Exception {
        verifyLocalFetchPluginDatabase("MYSQL", "mysql");
    }

    private static void verifyLocalFetchPluginDatabase(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String targetUrl = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(targetUrl != null && !targetUrl.isBlank());
        String username = System.getenv(prefix + "USER");
        String password = System.getenv(prefix + "PASSWORD");
        verifyLocalFetchPluginDatabase(targetUrl, dialect, username, password, false);
    }

    @Test
    void oidcLocalFetchPluginPostgres() throws Exception {
        verifyOidcLocalFetchDatabase("POSTGRES", "postgresql");
    }

    @Test
    void oidcLocalFetchPluginMysql() throws Exception {
        verifyOidcLocalFetchDatabase("MYSQL", "mysql");
    }

    @Test
    void oidcLocalFetchPluginH2(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var database = org.h2.tools.Server.createTcpServer(
                        "-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        try {
            verifyLocalFetchPluginDatabase(
                    "jdbc:h2:tcp://127.0.0.1:" + database.getPort() + "/oidc;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                    "h2",
                    "sa",
                    "",
                    true);
        } finally {
            database.stop();
        }
    }

    private static void verifyOidcLocalFetchDatabase(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        verifyLocalFetchPluginDatabase(
                url, dialect, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), true);
    }

    private static void verifyLocalFetchPluginDatabase(
            String targetUrl, String dialect, String username, String password, boolean oidc) throws Exception {
        var target =
                java.net.URI.create(targetUrl.substring(dialect.equals("h2") ? "jdbc:h2:".length() : "jdbc:".length()));
        int port = target.getPort() >= 0 ? target.getPort() : (dialect.equals("postgresql") ? 5432 : 3306);
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys = generator.generateKeyPair();
        var publicKey = (java.security.interfaces.RSAPublicKey) keys.getPublic();
        var jwks = JSON.createObjectNode();
        jwks.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("use", "sig")
                .put("alg", "RS256")
                .put("kid", "route-key")
                .put("n", oidcUnsigned(publicKey.getModulus()))
                .put("e", oidcUnsigned(publicKey.getPublicExponent()));
        var jwksBody = JSON.writeValueAsBytes(jwks);
        var jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var jwksGate = new AtomicReference<Gate>();
        jwksServer.createContext("/jwks", exchange -> {
            try (exchange) {
                awaitHookGate(jwksGate);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwksBody.length);
                exchange.getResponseBody().write(jwksBody);
            }
        });
        jwksServer.start();
        String issuer = "https://oidc-local-" + UUID.randomUUID() + ".example/issuer";
        String jwksUri = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks";
        try (var proxy = new SnapshotDatabaseProxy(target.getHost(), port)) {
            String proxied = "jdbc:" + (dialect.equals("h2") ? "h2:tcp" : target.getScheme())
                    + "://127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            var driver = new ProbeDriver(proxied);
            DriverManager.registerDriver(driver);
            try (var lifecycle = new ApplicationLifecycle()) {
                var baseConfig = config("jdbc:clever-probe:" + proxied, dialect, username, password);
                var core = ApplicationComponents.openCore(
                        lifecycle, oidc ? oidcRouteConfig(baseConfig, issuer, jwksUri, true) : baseConfig);
                var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                        .primary()
                        .unwrap(com.zaxxer.hikari.HikariDataSource.class);
                pool.setConnectionTimeout(1000);
                pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                    @Override
                    public void recordConnectionAcquiredNanos(long elapsed) {
                        if (driver.measuring.get()
                                && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                                && !isAuditWorker()
                                && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                            driver.borrows.incrementAndGet();
                    }
                });
                var identity = ApplicationComponents.openIdentity(core, lifecycle);
                long now = Instant.now().getEpochSecond();
                String suffix = UUID.randomUUID().toString();
                var token = new ApiTokenRecord(
                        UUID.randomUUID().toString(),
                        "bootstrap",
                        "local-fetch-" + suffix,
                        Set.of("prompts.read", "resources.read"),
                        Set.of(),
                        true,
                        now,
                        now + 3600,
                        null);
                identity.tokenStore().create(token);
                var oidcUser = oidc
                        ? identity.identities()
                                .findOrCreateOidcUser(
                                        issuer,
                                        "route-subject",
                                        "oidc-local-" + suffix,
                                        null,
                                        false,
                                        "OIDC Local",
                                        true)
                        : null;
                if (oidc)
                    identity.identities()
                            .assignRole(
                                    oidcUser.id(),
                                    "platform_admin",
                                    icu.funkye.clever.auth.RoleCatalog.Scope.GLOBAL,
                                    null);
                String bearer =
                        oidc ? oidcRouteToken(keys, issuer) : identity.jwt().issueApiToken(token);
                ApiTokenRecord human = oidc
                        ? new ApiTokenRecord(
                                UUID.randomUUID().toString(),
                                oidcUser.id(),
                                "human-local-" + suffix,
                                Set.of("resources.read", "prompts.read"),
                                Set.of(),
                                false,
                                now,
                                now + 3600,
                                null)
                        : null;
                if (human != null) identity.tokenStore().create(human);
                String humanBearer = human == null ? null : identity.jwt().issueApiToken(human);
                String resourceId = UUID.randomUUID().toString();
                String promptId = UUID.randomUUID().toString();
                String otherResourceId = UUID.randomUUID().toString();
                String mixedGatewayId = UUID.randomUUID().toString();
                String mixedGatewayMarker = "mixed-fixture-" + UUID.randomUUID();
                String mixedHeaderMarker = "x-mixed-fixture-" + UUID.randomUUID();
                var mixedCleanup = new OwnedGatewayFixture(pool, mixedGatewayId, mixedGatewayMarker, mixedHeaderMarker);
                String uri = "test://" + suffix;
                String otherUri = "test://other-" + suffix;
                core.localCatalog()
                        .createResource(new icu.funkye.clever.localcatalog.LocalResourceRecord(
                                resourceId,
                                uri,
                                "resource",
                                null,
                                "text/plain",
                                "resource-value",
                                JSON.createArrayNode(),
                                true,
                                Visibility.PUBLIC,
                                null,
                                null,
                                now,
                                now,
                                1));
                if (oidc)
                    core.localCatalog()
                            .createResource(new icu.funkye.clever.localcatalog.LocalResourceRecord(
                                    otherResourceId,
                                    otherUri,
                                    "other",
                                    null,
                                    "text/plain",
                                    "out-of-scope-value",
                                    JSON.createArrayNode(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    now,
                                    now,
                                    1));
                var args = JSON.createArrayNode();
                args.addObject().put("name", "who").put("required", true);
                core.localCatalog()
                        .createPrompt(new icu.funkye.clever.localcatalog.LocalPromptRecord(
                                promptId,
                                "hello",
                                "hello",
                                null,
                                "Hello {{who}}",
                                args,
                                JSON.createArrayNode(),
                                true,
                                Visibility.PUBLIC,
                                null,
                                null,
                                now,
                                now,
                                1));
                String serverId = UUID.randomUUID().toString();
                if (oidc)
                    core.serverStore()
                            .create(new ServerRecord(
                                    serverId,
                                    "oidc-server-" + suffix,
                                    null,
                                    null,
                                    List.of(),
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    Set.of(),
                                    Set.of(resourceId),
                                    Set.of(promptId),
                                    now,
                                    now,
                                    1));
                if (oidc) {
                    // Older JDBC rows can contain IDs the public management API never creates.
                    for (String legacyId : List.of("", " "))
                        core.serverStore()
                                .create(new ServerRecord(
                                        legacyId,
                                        "legacy-blank-" + legacyId.length() + "-" + suffix,
                                        null,
                                        null,
                                        List.of(),
                                        true,
                                        Visibility.PUBLIC,
                                        null,
                                        null,
                                        Set.of(),
                                        Set.of(resourceId),
                                        Set.of(promptId),
                                        now,
                                        now,
                                        1));
                }
                var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
                var original = ApplicationComponents.openPlugins(core, gateway, lifecycle);
                var hookCalls = new AtomicInteger();
                var fetchCalls = new AtomicInteger();
                var redirectResource = new AtomicBoolean();
                var denyPrompt = new AtomicBoolean();
                var invalidPrompt = new AtomicBoolean();
                var fetchGate = new AtomicReference<Gate>();
                var httpGate = new AtomicReference<Gate>();
                var mcpGate = new AtomicReference<Gate>();
                var plugin = new CleverPlugin() {
                    @Override
                    public String name() {
                        return "local-fetch-db-test";
                    }

                    @Override
                    public Set<PluginHook> hooks() {
                        return Set.of(
                                PluginHook.HTTP_PRE_REQUEST,
                                PluginHook.HTTP_POST_REQUEST,
                                PluginHook.MCP_PRE_REQUEST,
                                PluginHook.RESOURCE_PRE_FETCH,
                                PluginHook.RESOURCE_POST_FETCH,
                                PluginHook.PROMPT_PRE_FETCH,
                                PluginHook.PROMPT_POST_FETCH);
                    }

                    @Override
                    public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                        hookCalls.incrementAndGet();
                        awaitHookGate(httpGate);
                        return PluginDecision.allow(context.headers());
                    }

                    @Override
                    public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                        hookCalls.incrementAndGet();
                        return PluginDecision.allow(context.responseHeaders());
                    }

                    @Override
                    public PluginDecision onResourcePostFetch(
                            icu.funkye.clever.plugins.ResourcePostFetchContext context) {
                        hookCalls.incrementAndGet();
                        return PluginDecision.allow(context.content());
                    }

                    @Override
                    public PluginDecision onPromptPostFetch(icu.funkye.clever.plugins.PromptPostFetchContext context) {
                        hookCalls.incrementAndGet();
                        return PluginDecision.allow(context.result());
                    }

                    @Override
                    public PluginDecision onMcpPreRequest(icu.funkye.clever.plugins.McpPreRequestContext context) {
                        hookCalls.incrementAndGet();
                        awaitHookGate(mcpGate);
                        return PluginDecision.allow(null);
                    }

                    @Override
                    public PluginDecision onResourcePreFetch(
                            icu.funkye.clever.plugins.ResourcePreFetchContext context) {
                        hookCalls.incrementAndGet();
                        fetchCalls.incrementAndGet();
                        Gate gate = fetchGate.getAndSet(null);
                        if (gate != null) {
                            gate.reached.countDown();
                            try {
                                if (!gate.resume.await(10, TimeUnit.SECONDS))
                                    throw new IllegalStateException("gate timeout");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                        var payload = context.payload();
                        if (redirectResource.get()) payload.put("uri", otherUri);
                        return PluginDecision.allow(payload);
                    }

                    @Override
                    public PluginDecision onPromptPreFetch(icu.funkye.clever.plugins.PromptPreFetchContext context) {
                        hookCalls.incrementAndGet();
                        fetchCalls.incrementAndGet();
                        if (denyPrompt.get()) return PluginDecision.deny("prompt blocked");
                        if (invalidPrompt.get()) return PluginDecision.allow(JSON.createObjectNode());
                        if (!oidc) return PluginDecision.allow(context.arguments());
                        var arguments = (tools.jackson.databind.node.ObjectNode)
                                context.arguments().deepCopy();
                        arguments.put("who", "OIDC");
                        return PluginDecision.allow(arguments);
                    }
                };
                try (var saved = PluginRuntimeFixture.capture(targetUrl, username, password, plugin.name())) {
                    original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    original.pluginRuntimeStore().setPluginMode(plugin.name(), PluginMode.ENFORCE, "test");
                    var registry = new PluginRegistry(true, List.of(plugin), original.pluginRuntimeStore());
                    try (var pipeline = new PluginPipeline(
                                    registry,
                                    new PluginExecutionSettings(java.time.Duration.ofSeconds(10)),
                                    original.toolPluginBindings(),
                                    original.a2aPluginBindings());
                            var netty = new NettyHttp1TestServer(liveDelegationRoutes(
                                            core,
                                            identity,
                                            gateway,
                                            new ApplicationComponents.Plugins(
                                                    original.pluginRuntimeStore(),
                                                    registry,
                                                    original.toolPluginBindings(),
                                                    original.a2aPluginBindings(),
                                                    pipeline,
                                                    original.mcpAppsPolicy(),
                                                    original.appBridgeCleanup(),
                                                    original.appBridgeSessionService()),
                                            lifecycle,
                                            DirectProxySettings.fromSystem())
                                    .router())) {
                        awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                        if (oidc) {
                            Gate gate = new Gate();
                            jwksGate.set(gate);
                            var duringVerification = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                                try {
                                    return postResource(netty, "/mcp", bearer, uri);
                                } catch (Exception error) {
                                    throw new java.util.concurrent.CompletionException(error);
                                }
                            });
                            try {
                                assertThat(gate.reached.await(8, TimeUnit.SECONDS))
                                        .isTrue();
                                try (var connection = pool.getConnection();
                                        var disable = connection.prepareStatement(
                                                "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                    disable.setBoolean(1, false);
                                    disable.setString(2, oidcUser.id());
                                    assertThat(disable.executeUpdate()).isOne();
                                }
                                awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            } finally {
                                gate.resume.countDown();
                            }
                            var response = duringVerification.get(10, TimeUnit.SECONDS);
                            assertThat(response.statusCode()).isEqualTo(503);
                            assertThat(response.body()).doesNotContain("resource-value");
                            try (var connection = pool.getConnection();
                                    var enable = connection.prepareStatement(
                                            "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                enable.setBoolean(1, true);
                                enable.setString(2, oidcUser.id());
                                assertThat(enable.executeUpdate()).isOne();
                            }
                            awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            redirectResource.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", bearer, uri)
                                                .body())
                                        .contains("out-of-scope-value");
                                var scoped = postResource(netty, "/servers/" + serverId + "/mcp", bearer, uri);
                                assertThat(scoped.body()).doesNotContain("out-of-scope-value");
                                assertThat(JSON.readTree(scoped.body()).has("error"))
                                        .isTrue();
                            } finally {
                                redirectResource.set(false);
                            }
                        }
                        for (boolean outage : List.of(false, true)) {
                            if (outage) {
                                proxy.disconnect();
                                Thread.sleep(5500);
                            }
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            int before = hookCalls.get();
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", bearer, uri)
                                                .body())
                                        .contains("resource-value");
                                assertThat(postPrompt(netty, bearer).body())
                                        .contains(oidc ? "Hello OIDC" : "Hello Ada");
                                if (oidc) {
                                    String path = "/servers/" + serverId + "/mcp";
                                    assertThat(postResource(netty, path, bearer, uri)
                                                    .body())
                                            .contains("resource-value");
                                    assertThat(postPrompt(netty, path, bearer).body())
                                            .contains("Hello OIDC");
                                    for (String legacyPath : List.of("/servers//mcp", "/servers/%20/mcp")) {
                                        assertThat(postResource(netty, legacyPath, bearer, uri)
                                                        .body())
                                                .as(legacyPath)
                                                .contains("resource-value");
                                        assertThat(postPrompt(netty, legacyPath, bearer)
                                                        .body())
                                                .as(legacyPath)
                                                .contains("Hello OIDC");
                                    }
                                }
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(hookCalls.get() - before).isEqualTo(oidc ? 40 : 10);
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                            if (oidc && outage) {
                                var humanResponse = postResource(netty, "/mcp", humanBearer, uri);
                                assertThat(humanResponse.statusCode()).isEqualTo(503);
                                assertThat(humanResponse.body()).doesNotContain("resource-value");
                                String invalid = bearer.substring(0, bearer.lastIndexOf('.') + 1) + "AA";
                                driver.executions.set(0);
                                driver.borrows.set(0);
                                int beforeInvalid = fetchCalls.get();
                                driver.measuring.set(true);
                                try {
                                    assertThat(postResource(netty, "/mcp", invalid, uri)
                                                    .statusCode())
                                            .isEqualTo(401);
                                } finally {
                                    driver.measuring.set(false);
                                }
                                assertThat(driver.executions).hasValue(0);
                                assertThat(driver.borrows).hasValue(0);
                                assertThat(fetchCalls).hasValue(beforeInvalid);
                            }
                        }
                        proxy.reconnect();
                        long recoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean connected = false;
                        while (System.nanoTime() < recoveryDeadline) {
                            try (var connection = pool.getConnection()) {
                                if (connection.isValid(2)) {
                                    connected = true;
                                    break;
                                }
                            } catch (SQLException unavailable) {
                                Thread.sleep(100);
                            }
                        }
                        assertThat(connected).as("database connection restored").isTrue();
                        // Changed content proves that this specific Resource/Prompt snapshot refreshed after recovery.
                        try (var connection = pool.getConnection();
                                var resourceUpdate = connection.prepareStatement(
                                        "UPDATE clever_local_resource SET content=?,version=version+1 WHERE id=?");
                                var promptUpdate = connection.prepareStatement(
                                        "UPDATE clever_local_prompt SET template=?,version=version+1 WHERE id=?")) {
                            resourceUpdate.setString(1, "resource-recovered");
                            resourceUpdate.setString(2, resourceId);
                            assertThat(resourceUpdate.executeUpdate()).isOne();
                            promptUpdate.setString(1, "Recovered {{who}}");
                            promptUpdate.setString(2, promptId);
                            assertThat(promptUpdate.executeUpdate()).isOne();
                        }
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        boolean observedRecovery = false;
                        long snapshotRecoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        try {
                            while (System.nanoTime() < snapshotRecoveryDeadline) {
                                var resource = postResource(netty, "/mcp", bearer, uri);
                                var prompt = postPrompt(netty, bearer);
                                if (resource.body().contains("resource-recovered")
                                        && prompt.body().contains(oidc ? "Recovered OIDC" : "Recovered Ada")) {
                                    observedRecovery = true;
                                    break;
                                }
                                Thread.sleep(100);
                            }
                        } finally {
                            driver.measuring.set(false);
                        }
                        assertThat(observedRecovery)
                                .as("resource and prompt refreshed after reconnect")
                                .isTrue();
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);

                        // An unrelated federated row must not force an otherwise local fetch
                        // onto JDBC while no target-transforming plugins are enabled.
                        core.store()
                                .createGateway(new GatewayRecord(
                                        mixedGatewayId,
                                        mixedGatewayMarker,
                                        "https://example.invalid/mcp",
                                        "streamable-http",
                                        "open",
                                        null,
                                        true,
                                        Visibility.PUBLIC,
                                        null,
                                        null,
                                        Map.of(),
                                        List.of(),
                                        now,
                                        now,
                                        now,
                                        1,
                                        0,
                                        0));
                        core.store()
                                .replaceSnapshot(
                                        mixedGatewayId,
                                        List.of(),
                                        List.of(new icu.funkye.clever.registry.ResourceRecord(
                                                UUID.randomUUID().toString(),
                                                mixedGatewayId,
                                                "test://remote-" + suffix,
                                                "remote",
                                                null,
                                                "text/plain",
                                                null,
                                                true,
                                                Visibility.PUBLIC,
                                                null,
                                                null,
                                                now,
                                                now,
                                                1)),
                                        List.of(new icu.funkye.clever.registry.PromptRecord(
                                                UUID.randomUUID().toString(),
                                                mixedGatewayId,
                                                "remote-" + suffix,
                                                null,
                                                JSON.createArrayNode(),
                                                null,
                                                true,
                                                Visibility.PUBLIC,
                                                null,
                                                null,
                                                now,
                                                now,
                                                1)));
                        // A real nonempty governance snapshot must not force unrelated local
                        // fetches onto JDBC, including during an outage and after recovery.
                        var mixedGovernance =
                                core.stores().require(icu.funkye.clever.governance.GatewayGovernanceStore.class);
                        mixedGovernance.saveHeaderPolicy(
                                new icu.funkye.clever.governance.GatewayGovernanceStore.HeaderPolicy(
                                        mixedGatewayId, Set.of(mixedHeaderMarker), Set.of(), 0, 0),
                                0L);
                        awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                        long governanceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (true) {
                            try {
                                if (!gateway.upstream()
                                        .governanceService()
                                        .localView(mixedGatewayId)
                                        .headers()
                                        .isEmpty()) break;
                            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException ignored) {
                                // The independently refreshed local view may still be publishing.
                            }
                            if (System.nanoTime() >= governanceDeadline)
                                throw new AssertionError("mixed governance did not refresh");
                            Thread.sleep(20);
                        }
                        // Prompt hooks can rewrite arguments but cannot change the target name.
                        // In a mixed catalog they must still execute from the captured runtime.
                        long enabledPromptDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean enabledPromptReady = false;
                        while (System.nanoTime() < enabledPromptDeadline) {
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            int beforeFetch = fetchCalls.get();
                            driver.measuring.set(true);
                            try {
                                var prompt = postPrompt(netty, bearer);
                                enabledPromptReady = prompt.body().contains(oidc ? "Recovered OIDC" : "Recovered Ada")
                                        && fetchCalls.get() > beforeFetch
                                        && driver.executions.get() == 0
                                        && driver.borrows.get() == 0;
                            } finally {
                                driver.measuring.set(false);
                            }
                            if (enabledPromptReady) break;
                            Thread.sleep(100);
                        }
                        assertThat(enabledPromptReady)
                                .as("mixed prompt executes enabled plugins from snapshot")
                                .isTrue();
                        denyPrompt.set(true);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        try {
                            var denied = postPrompt(netty, bearer);
                            assertThat(JSON.readTree(denied.body())
                                            .path("error")
                                            .path("code")
                                            .asInt())
                                    .isEqualTo(-32003);
                            assertThat(denied.body()).doesNotContain("Recovered Ada", "Recovered OIDC");
                        } finally {
                            driver.measuring.set(false);
                            denyPrompt.set(false);
                        }
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                        invalidPrompt.set(true);
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        try {
                            var invalid = postPrompt(netty, bearer);
                            assertThat(JSON.readTree(invalid.body())
                                            .path("error")
                                            .path("code")
                                            .asInt())
                                    .isEqualTo(-32603);
                            assertThat(invalid.body()).doesNotContain("Recovered Ada", "Recovered OIDC");
                        } finally {
                            driver.measuring.set(false);
                            invalidPrompt.set(false);
                        }
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                        proxy.disconnect();
                        try {
                            Thread.sleep(5500);
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            int beforeFetch = fetchCalls.get();
                            driver.measuring.set(true);
                            try {
                                assertThat(postPrompt(netty, bearer).body())
                                        .contains(oidc ? "Recovered OIDC" : "Recovered Ada");
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(fetchCalls.get()).isGreaterThan(beforeFetch);
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                        } finally {
                            proxy.reconnect();
                        }
                        long enabledReconnectDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        while (true) {
                            try (var connection = pool.getConnection()) {
                                if (connection.isValid(2)) break;
                            } catch (SQLException unavailable) {
                                // Wait for the test proxy and pool to reconnect before writing runtime policy.
                            }
                            if (System.nanoTime() >= enabledReconnectDeadline)
                                throw new AssertionError("database did not reconnect");
                            Thread.sleep(100);
                        }
                        original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                        long mixedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean mixedReady = false;
                        while (System.nanoTime() < mixedDeadline) {
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            try {
                                var mixedResource = postResource(netty, "/mcp", bearer, uri);
                                var mixedPrompt = postPrompt(netty, bearer);
                                mixedReady = mixedResource.body().contains("resource-recovered")
                                        && mixedPrompt.body().contains("Recovered Ada")
                                        && driver.executions.get() == 0
                                        && driver.borrows.get() == 0;
                            } finally {
                                driver.measuring.set(false);
                            }
                            if (mixedReady) break;
                            Thread.sleep(100);
                        }
                        assertThat(mixedReady)
                                .as("mixed catalog uses local snapshot")
                                .isTrue();
                        proxy.disconnect();
                        try {
                            Thread.sleep(5500);
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", bearer, uri)
                                                .body())
                                        .contains("resource-recovered");
                                assertThat(postPrompt(netty, bearer).body()).contains("Recovered Ada");
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                        } finally {
                            proxy.reconnect();
                        }
                        long mixedRecoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean mixedConnected = false;
                        while (System.nanoTime() < mixedRecoveryDeadline) {
                            try (var connection = pool.getConnection()) {
                                if (connection.isValid(2)) {
                                    mixedConnected = true;
                                    break;
                                }
                            } catch (SQLException unavailable) {
                                Thread.sleep(100);
                            }
                        }
                        assertThat(mixedConnected)
                                .as("mixed catalog database restored")
                                .isTrue();
                        try (var connection = pool.getConnection();
                                var disableResource = connection.prepareStatement(
                                        "UPDATE clever_local_resource SET enabled=FALSE,version=version+1 WHERE id=?");
                                var disablePrompt = connection.prepareStatement(
                                        "UPDATE clever_local_prompt SET enabled=FALSE,version=version+1 WHERE id=?")) {
                            disableResource.setString(1, resourceId);
                            assertThat(disableResource.executeUpdate()).isOne();
                            disablePrompt.setString(1, promptId);
                            assertThat(disablePrompt.executeUpdate()).isOne();
                        }
                        long mixedRevokeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean mixedRevoked = false;
                        while (System.nanoTime() < mixedRevokeDeadline) {
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            try {
                                var resource = postResource(netty, "/mcp", bearer, uri);
                                var prompt = postPrompt(netty, bearer);
                                mixedRevoked = JSON.readTree(resource.body())
                                                        .path("error")
                                                        .path("code")
                                                        .asInt()
                                                == -32602
                                        && JSON.readTree(prompt.body())
                                                        .path("error")
                                                        .path("code")
                                                        .asInt()
                                                == -32602
                                        && driver.executions.get() == 0
                                        && driver.borrows.get() == 0;
                                if (mixedRevoked) {
                                    assertThat(resource.body()).doesNotContain("resource-recovered");
                                    assertThat(prompt.body()).doesNotContain("Recovered Ada");
                                }
                            } finally {
                                driver.measuring.set(false);
                            }
                            if (mixedRevoked) break;
                            Thread.sleep(100);
                        }
                        assertThat(mixedRevoked)
                                .as("mixed catalog revocation observed without JDBC")
                                .isTrue();
                        try (var connection = pool.getConnection();
                                var enableResource = connection.prepareStatement(
                                        "UPDATE clever_local_resource SET enabled=TRUE,version=version+1 WHERE id=?");
                                var enablePrompt = connection.prepareStatement(
                                        "UPDATE clever_local_prompt SET enabled=TRUE,version=version+1 WHERE id=?")) {
                            enableResource.setString(1, resourceId);
                            assertThat(enableResource.executeUpdate()).isOne();
                            enablePrompt.setString(1, promptId);
                            assertThat(enablePrompt.executeUpdate()).isOne();
                        }
                        mixedCleanup.close();
                        assertThat(mixedGovernance.headerPolicy(mixedGatewayId)).isEmpty();
                        assertThat(core.store().getGateway(mixedGatewayId)).isEmpty();
                        original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                        awaitRefreshes(driver, driver.refreshCommits.get() + 4);

                        if (oidc) {
                            for (String body : List.of(
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{}}}",
                                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}",
                                    "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}]")) {
                                int beforeFetch = fetchCalls.get();
                                var response = netty.post(
                                        "/mcp",
                                        bearer,
                                        body,
                                        Map.of(
                                                "Accept",
                                                List.of("application/json, text/event-stream"),
                                                "Mcp-Protocol-Version",
                                                List.of("2026-07-28"),
                                                "Mcp-Method",
                                                List.of("prompts/get"),
                                                "Mcp-Name",
                                                List.of("hello")));
                                assertThat(response.statusCode())
                                        .isEqualTo(body.contains("notifications/progress") ? 202 : 400);
                                assertThat(fetchCalls).hasValue(beforeFetch);
                                assertThat(response.body()).doesNotContain("resource-recovered", "Recovered OIDC");
                            }
                            String newSubject = "first-login";
                            String firstLogin = oidcRouteToken(keys, issuer, newSubject);
                            driver.executions.set(0);
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", firstLogin, uri)
                                                .statusCode())
                                        .isEqualTo(200);
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(driver.executions.get())
                                    .as("first login uses the durable provisioning route")
                                    .isPositive();
                            try (var connection = pool.getConnection();
                                    var query = connection.prepareStatement(
                                            "SELECT user_id FROM clever_external_identity WHERE issuer=? AND subject=?")) {
                                query.setString(1, issuer);
                                query.setString(2, newSubject);
                                try (var rows = query.executeQuery()) {
                                    assertThat(rows.next()).isTrue();
                                }
                            }
                            String forged = bearer.substring(0, bearer.lastIndexOf('.') + 1) + "AA";
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            int beforeInvalidFetch = fetchCalls.get();
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", forged, uri)
                                                .statusCode())
                                        .isEqualTo(401);
                                assertThat(postPrompt(netty, "/servers/" + serverId + "/mcp", forged)
                                                .statusCode())
                                        .isEqualTo(401);
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                            assertThat(fetchCalls).hasValue(beforeInvalidFetch);
                            var raceTeam =
                                    identity.identities().createTeam("oidc-race-" + suffix, null, null, List.of());
                            identity.identities()
                                    .addPendingExternalTeamMember(
                                            raceTeam.id(),
                                            new icu.funkye.clever.auth.PendingExternalMemberSeed(
                                                    issuer, "route-subject", null, "viewer"));
                            awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            var transitionGate = new Gate();
                            httpGate.set(transitionGate);
                            var transitionNotification = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                                try {
                                    return postNotification(netty, "/mcp", bearer, "prompts/get");
                                } catch (Exception error) {
                                    throw new java.util.concurrent.CompletionException(error);
                                }
                            });
                            int beforeTransitionFetch = fetchCalls.get();
                            try {
                                assertThat(transitionGate.reached.await(8, TimeUnit.SECONDS))
                                        .isTrue();
                                identity.identities()
                                        .findOrCreateOidcUser(issuer, "route-subject", null, null, false, null, true);
                                assertThat(identity.identities().listPendingExternalTeamMembers(raceTeam.id()))
                                        .isEmpty();
                                awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                                driver.executions.set(0);
                                driver.measuring.set(true);
                                transitionGate.resume.countDown();
                                assertThat(transitionNotification
                                                .get(10, TimeUnit.SECONDS)
                                                .statusCode())
                                        .isEqualTo(202);
                            } finally {
                                driver.measuring.set(false);
                                transitionGate.resume.countDown();
                            }
                            assertThat(driver.executions.get())
                                    .as("notification remains on the initially selected legacy path")
                                    .isPositive();
                            assertThat(fetchCalls).hasValue(beforeTransitionFetch);
                            var team = identity.identities().createTeam("oidc-team-" + suffix, null, null, List.of());
                            identity.identities()
                                    .addPendingExternalTeamMember(
                                            team.id(),
                                            new icu.funkye.clever.auth.PendingExternalMemberSeed(
                                                    issuer, "route-subject", null, "viewer"));
                            awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            driver.executions.set(0);
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", bearer, uri)
                                                .body())
                                        .contains("resource-recovered");
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(driver.executions.get())
                                    .as("verified pending invitation uses the durable route")
                                    .isPositive();
                            assertThat(identity.identities().listPendingExternalTeamMembers(team.id()))
                                    .isEmpty();
                            assertThat(identity.identities().listTeamMembers(team.id()))
                                    .extracting("userId")
                                    .contains(oidcUser.id());
                            awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            for (var selectedGate : List.of(httpGate, mcpGate)) {
                                var hookGate = new Gate();
                                selectedGate.set(hookGate);
                                var duringHook = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                                    try {
                                        return postResource(netty, "/mcp", bearer, uri);
                                    } catch (Exception error) {
                                        throw new java.util.concurrent.CompletionException(error);
                                    }
                                });
                                try {
                                    assertThat(hookGate.reached.await(8, TimeUnit.SECONDS))
                                            .isTrue();
                                    original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                    awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                                } finally {
                                    hookGate.resume.countDown();
                                }
                                assertThat(duringHook.get(10, TimeUnit.SECONDS).body())
                                        .doesNotContain("resource-recovered");
                                original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            }
                            Gate gate = new Gate();
                            fetchGate.set(gate);
                            var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                                try {
                                    return postResource(netty, "/mcp", bearer, uri);
                                } catch (Exception error) {
                                    throw new java.util.concurrent.CompletionException(error);
                                }
                            });
                            try {
                                assertThat(gate.reached.await(8, TimeUnit.SECONDS))
                                        .isTrue();
                                try (var connection = pool.getConnection();
                                        var disable = connection.prepareStatement(
                                                "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                    disable.setBoolean(1, false);
                                    disable.setString(2, oidcUser.id());
                                    assertThat(disable.executeUpdate()).isOne();
                                }
                                awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            } finally {
                                gate.resume.countDown();
                            }
                            assertThat(inFlight.get(10, TimeUnit.SECONDS).body())
                                    .doesNotContain("resource-recovered");
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            int beforeDisabledFetch = fetchCalls.get();
                            driver.measuring.set(true);
                            try {
                                assertThat(postResource(netty, "/mcp", bearer, uri)
                                                .statusCode())
                                        .isEqualTo(401);
                                assertThat(postPrompt(netty, "/servers/" + serverId + "/mcp", bearer)
                                                .statusCode())
                                        .isEqualTo(401);
                            } finally {
                                driver.measuring.set(false);
                            }
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                            assertThat(fetchCalls).hasValue(beforeDisabledFetch);
                            // No installed plugins bypasses the HTTP selector, so the business router
                            // must preserve this rejection without switching to the durable path too.
                            var emptyRegistry = new PluginRegistry(true, List.of(), original.pluginRuntimeStore());
                            try (var emptyLifecycle = new ApplicationLifecycle();
                                    var emptyPipeline = new PluginPipeline(
                                            emptyRegistry,
                                            new PluginExecutionSettings(java.time.Duration.ofSeconds(10)),
                                            original.toolPluginBindings(),
                                            original.a2aPluginBindings());
                                    var emptyNetty = new NettyHttp1TestServer(liveDelegationRoutes(
                                                    core,
                                                    identity,
                                                    gateway,
                                                    new ApplicationComponents.Plugins(
                                                            original.pluginRuntimeStore(),
                                                            emptyRegistry,
                                                            original.toolPluginBindings(),
                                                            original.a2aPluginBindings(),
                                                            emptyPipeline,
                                                            original.mcpAppsPolicy(),
                                                            original.appBridgeCleanup(),
                                                            original.appBridgeSessionService()),
                                                    emptyLifecycle,
                                                    DirectProxySettings.fromSystem())
                                            .router())) {
                                awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                                driver.executions.set(0);
                                driver.borrows.set(0);
                                driver.measuring.set(true);
                                try {
                                    assertThat(postResource(emptyNetty, "/mcp", bearer, uri)
                                                    .statusCode())
                                            .isEqualTo(401);
                                    assertThat(postPrompt(emptyNetty, "/servers/" + serverId + "/mcp", forged)
                                                    .statusCode())
                                            .isEqualTo(401);
                                } finally {
                                    driver.measuring.set(false);
                                }
                                assertThat(driver.executions).hasValue(0);
                                assertThat(driver.borrows).hasValue(0);
                            }
                            try (var connection = pool.getConnection();
                                    var enable = connection.prepareStatement(
                                            "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                enable.setBoolean(1, true);
                                enable.setString(2, oidcUser.id());
                                assertThat(enable.executeUpdate()).isOne();
                            }
                            awaitRefreshes(driver, driver.refreshCommits.get() + 4);
                            assertThat(postResource(netty, "/mcp", bearer, uri).body())
                                    .contains("resource-recovered");
                        }
                        if (oidc) {
                            assertThat(core.serverStore().delete("")).isTrue();
                            assertThat(core.serverStore().delete(" ")).isTrue();
                            assertThat(core.serverStore().delete(serverId)).isTrue();
                        }
                        assertThat(core.localCatalog().deleteResource(resourceId))
                                .isTrue();
                        assertThat(core.localCatalog().deletePrompt(promptId)).isTrue();
                        long revokeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean observedRevocation = false;
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        try {
                            while (System.nanoTime() < revokeDeadline) {
                                var resource = postResource(netty, "/mcp", bearer, uri);
                                var prompt = postPrompt(netty, bearer);
                                if (JSON.readTree(resource.body())
                                                        .path("error")
                                                        .path("code")
                                                        .asInt()
                                                == -32602
                                        && JSON.readTree(prompt.body())
                                                        .path("error")
                                                        .path("code")
                                                        .asInt()
                                                == -32602) {
                                    assertThat(resource.body()).doesNotContain("resource-recovered", "resource-value");
                                    assertThat(prompt.body()).doesNotContain("Recovered Ada", "Hello Ada");
                                    observedRevocation = true;
                                    break;
                                }
                                Thread.sleep(100);
                            }
                        } finally {
                            driver.measuring.set(false);
                        }
                        assertThat(observedRevocation)
                                .as("deleted resource and prompt no longer exposed")
                                .isTrue();
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    } finally {
                        proxy.reconnect();
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                        boolean recovered = false;
                        while (System.nanoTime() < deadline) {
                            try (var connection = pool.getConnection()) {
                                if (connection.isValid(2)) {
                                    recovered = true;
                                    break;
                                }
                            } catch (SQLException unavailable) {
                                Thread.sleep(100);
                            }
                        }
                        assertThat(recovered)
                                .as("database recovered before cleanup")
                                .isTrue();
                        try {
                            mixedCleanup.close();
                        } finally {
                            try {
                                if (oidc) {
                                    core.serverStore().delete("");
                                    core.serverStore().delete(" ");
                                    core.serverStore().delete(serverId);
                                    core.localCatalog().deleteResource(otherResourceId);
                                }
                                core.localCatalog().deleteResource(resourceId);
                            } finally {
                                try {
                                    core.localCatalog().deletePrompt(promptId);
                                } finally {
                                    try (var connection = pool.getConnection();
                                            var statement = connection.prepareStatement(
                                                    "DELETE FROM clever_api_token WHERE jti=?")) {
                                        statement.setString(1, token.jti());
                                        statement.executeUpdate();
                                        if (human != null) {
                                            statement.setString(1, human.jti());
                                            statement.executeUpdate();
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                DriverManager.deregisterDriver(driver);
            }
        } finally {
            jwksServer.stop(0);
        }
    }

    private static void awaitHookGate(AtomicReference<Gate> reference) {
        Gate gate = reference.getAndSet(null);
        if (gate == null) return;
        gate.reached.countDown();
        try {
            if (!gate.resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("gate timeout");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test
    void directProxyListHttpPluginPostgres() throws Exception {
        verifyExternalDirectProxyList("POSTGRES", "postgresql", true);
    }

    @Test
    void directProxyListHttpPluginMysql() throws Exception {
        verifyExternalDirectProxyList("MYSQL", "mysql", true);
    }

    @Test
    void directHttpPluginFixtureRestoresAbsentAndExistingOverridesAfterFailure() throws Exception {
        for (boolean existing : List.of(false, true)) {
            String url = "jdbc:h2:mem:plugin-restore-" + UUID.randomUUID();
            String pluginName = "direct-http-snapshot-test";
            try (var anchor = DriverManager.getConnection(url, "sa", "");
                    var ddl = anchor.createStatement()) {
                ddl.execute(
                        "CREATE TABLE clever_plugin_runtime_global (runtime_key VARCHAR(32) PRIMARY KEY, globally_enabled BOOLEAN NOT NULL, updated_at BIGINT NOT NULL, updated_by VARCHAR(255) NOT NULL)");
                ddl.execute(
                        "CREATE TABLE clever_plugin_runtime_mode (plugin_name VARCHAR(255) PRIMARY KEY, mode VARCHAR(32) NOT NULL, updated_at BIGINT NOT NULL, updated_by VARCHAR(255) NOT NULL)");
                if (existing) {
                    ddl.execute("INSERT INTO clever_plugin_runtime_global VALUES('global',FALSE,123,'prior-global')");
                    ddl.execute(
                            "INSERT INTO clever_plugin_runtime_mode VALUES('direct-http-snapshot-test','DISABLED',456,'prior-mode')");
                }
                var before = PluginRuntimeFixture.capture(url, "sa", "", pluginName);
                assertThatThrownBy(() -> {
                            try (var ignored = PluginRuntimeFixture.capture(url, "sa", "", pluginName);
                                    var change = anchor.createStatement()) {
                                change.execute("DELETE FROM clever_plugin_runtime_global");
                                change.execute("DELETE FROM clever_plugin_runtime_mode");
                                change.execute(
                                        "INSERT INTO clever_plugin_runtime_global VALUES('global',TRUE,789,'test')");
                                change.execute(
                                        "INSERT INTO clever_plugin_runtime_mode VALUES('direct-http-snapshot-test','ENFORCE',987,'test')");
                                throw new IllegalStateException("simulate assertion failure");
                            }
                        })
                        .isInstanceOf(IllegalStateException.class);
                var after = PluginRuntimeFixture.capture(url, "sa", "", pluginName);
                assertThat(after.global).isEqualTo(before.global);
                assertThat(after.mode).isEqualTo(before.mode);
            }
        }
    }

    @Test
    void directGatewayFixtureRemovesOnlyItsOwnEncryptedGatewayAfterFailure() throws Exception {
        String url = "jdbc:h2:mem:gateway-fixture-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        verifyDirectGatewayCleanupAfterFailure(url, "h2", "sa", "");
    }

    @Test
    void directGatewayFixtureCleanupPostgres() throws Exception {
        verifyExternalDirectGatewayCleanup("POSTGRES", "postgresql");
    }

    @Test
    void directGatewayFixtureCleanupMysql() throws Exception {
        verifyExternalDirectGatewayCleanup("MYSQL", "mysql");
    }

    private static void verifyExternalDirectGatewayCleanup(String database, String dialect) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        verifyDirectGatewayCleanupAfterFailure(
                url, dialect, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void verifyDirectGatewayCleanupAfterFailure(String url, String dialect, String user, String password)
            throws Exception {
        try (var lifecycle = new ApplicationLifecycle()) {
            var core = ApplicationComponents.openCore(lifecycle, config(url, dialect, user, password));
            String ownedId = UUID.randomUUID().toString();
            String otherId = UUID.randomUUID().toString();
            String ownedMarker = "fixture-" + UUID.randomUUID();
            String otherMarker = "fixture-" + UUID.randomUUID();
            String ownedHeaderMarker = "x-fixture-" + UUID.randomUUID();
            String otherHeaderMarker = "x-fixture-" + UUID.randomUUID();
            var governance = core.stores().require(icu.funkye.clever.governance.GatewayGovernanceStore.class);
            var datasource = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary();
            try (var ownedCleanup = new OwnedGatewayFixture(datasource, ownedId, ownedMarker, ownedHeaderMarker);
                    var otherCleanup = new OwnedGatewayFixture(datasource, otherId, otherMarker, otherHeaderMarker)) {
                for (String id : List.of(ownedId, otherId)) {
                    core.store()
                            .createGateway(new GatewayRecord(
                                    id,
                                    id.equals(ownedId) ? ownedMarker : otherMarker,
                                    "http://127.0.0.1/mcp",
                                    "streamable-http",
                                    id.equals(ownedId) ? "oauth" : "open",
                                    id.equals(ownedId)
                                            ? JSON.createObjectNode().put("client_secret", "test-secret")
                                            : null,
                                    true,
                                    Visibility.PUBLIC,
                                    null,
                                    null,
                                    Map.of(),
                                    List.of(),
                                    1L,
                                    1L,
                                    1L,
                                    0,
                                    0,
                                    0));
                }
                for (String id : List.of(ownedId, otherId)) {
                    governance.saveHeaderPolicy(
                            new icu.funkye.clever.governance.GatewayGovernanceStore.HeaderPolicy(
                                    id,
                                    Set.of(id.equals(ownedId) ? ownedHeaderMarker : otherHeaderMarker),
                                    Set.of(),
                                    0,
                                    0),
                            0L);
                }
                try (var connection = DriverManager.getConnection(url, user, password);
                        var query =
                                connection.prepareStatement("SELECT oauth_config_enc FROM clever_gateway WHERE id=?")) {
                    query.setString(1, ownedId);
                    try (var row = query.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getString(1)).isNotBlank().doesNotContain("test-secret");
                    }
                }
                assertThatThrownBy(() -> {
                            try (var ignored =
                                    new OwnedGatewayFixture(datasource, ownedId, ownedMarker, ownedHeaderMarker)) {
                                throw new IllegalStateException("simulate assertion failure");
                            }
                        })
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("simulate assertion failure");
                assertThat(core.store().getGateway(ownedId)).isEmpty();
                assertThat(governance.headerPolicy(ownedId)).isEmpty();
                assertThat(core.store().getGateway(otherId)).isPresent();
                assertThat(governance.headerPolicy(otherId).orElseThrow().passthroughHeaders())
                        .containsExactly(otherHeaderMarker);

                String partialId = UUID.randomUUID().toString();
                String partialMarker = "fixture-" + UUID.randomUUID();
                var partial = new GatewayRecord(
                        partialId,
                        partialMarker,
                        "http://127.0.0.1/mcp",
                        "streamable-http",
                        "oauth",
                        JSON.createObjectNode().put("client_secret", "partial-secret"),
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        Map.of(),
                        List.of(),
                        1L,
                        1L,
                        1L,
                        0,
                        0,
                        0);
                var connections = new AtomicInteger();
                var failingDatasource = (javax.sql.DataSource) Proxy.newProxyInstance(
                        javax.sql.DataSource.class.getClassLoader(),
                        new Class<?>[] {javax.sql.DataSource.class},
                        (self, method, args) -> {
                            if (method.getName().equals("getConnection") && connections.incrementAndGet() == 2)
                                throw new SQLException("simulated gateway readback failure");
                            try {
                                return method.invoke(datasource, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
                var failingStore = new icu.funkye.clever.persistence.jdbc.JdbcRegistryStore(
                        failingDatasource,
                        icu.funkye.clever.security.SecretCipher.fromBase64(
                                Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32]))));
                try (var ignored = new OwnedGatewayFixture(datasource, partialId, partialMarker)) {
                    assertThatThrownBy(() -> failingStore.createGateway(partial))
                            .isInstanceOf(SQLException.class)
                            .hasMessage("simulated gateway readback failure");
                    assertThat(core.store().getGateway(partialId)).isPresent();
                }
                assertThat(core.store().getGateway(partialId)).isEmpty();

                String collisionMarker = "fixture-" + UUID.randomUUID();
                try (var ignored = new OwnedGatewayFixture(
                        datasource, otherId, collisionMarker, "x-fixture-" + UUID.randomUUID())) {
                    var collision = new GatewayRecord(
                            otherId,
                            collisionMarker,
                            "http://127.0.0.1/mcp",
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
                            1L,
                            0,
                            0,
                            0);
                    assertThatThrownBy(() -> core.store().createGateway(collision))
                            .isInstanceOf(SQLException.class);
                }
                assertThat(core.store().getGateway(otherId)).isPresent();
                assertThat(governance.headerPolicy(otherId).orElseThrow().passthroughHeaders())
                        .containsExactly(otherHeaderMarker);
                assertThatThrownBy(() -> governance.saveHeaderPolicy(
                                new icu.funkye.clever.governance.GatewayGovernanceStore.HeaderPolicy(
                                        otherId, Set.of("x-fixture-collision"), Set.of(), 0, 0),
                                0L))
                        .isInstanceOf(java.util.ConcurrentModificationException.class);
                assertThat(governance.headerPolicy(otherId).orElseThrow().passthroughHeaders())
                        .containsExactly(otherHeaderMarker);

                // Recreate the same id/version while cleanup is waiting on the old row's lock.
                // The old fixture must observe the new marker and leave the replacement alone.
                String replacementMarker = "fixture-" + UUID.randomUUID();
                String replacementHeaderMarker = "x-fixture-" + UUID.randomUUID();
                try (var replacementCleanup = new OwnedGatewayFixture(
                                datasource, otherId, replacementMarker, replacementHeaderMarker);
                        var connection = datasource.getConnection();
                        var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    connection.setAutoCommit(false);
                    try {
                        try (var lock =
                                connection.prepareStatement("SELECT id FROM clever_gateway WHERE id=? FOR UPDATE")) {
                            lock.setString(1, otherId);
                            try (var row = lock.executeQuery()) {
                                assertThat(row.next()).isTrue();
                            }
                        }
                        var queryStarted = new CountDownLatch(1);
                        var observedDatasource = (javax.sql.DataSource) Proxy.newProxyInstance(
                                javax.sql.DataSource.class.getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (self, method, args) -> {
                                    try {
                                        Object value = method.invoke(datasource, args);
                                        if (!(value instanceof Connection delegate)
                                                || !method.getName().equals("getConnection")) return value;
                                        return Proxy.newProxyInstance(
                                                Connection.class.getClassLoader(),
                                                new Class<?>[] {Connection.class},
                                                (unused, connectionMethod, connectionArgs) -> {
                                                    try {
                                                        Object result =
                                                                connectionMethod.invoke(delegate, connectionArgs);
                                                        if (!(result instanceof PreparedStatement statement)
                                                                || !connectionMethod
                                                                        .getName()
                                                                        .equals("prepareStatement")
                                                                || !String.valueOf(connectionArgs[0])
                                                                        .contains("FOR UPDATE")) return result;
                                                        return Proxy.newProxyInstance(
                                                                PreparedStatement.class.getClassLoader(),
                                                                new Class<?>[] {PreparedStatement.class},
                                                                (ignored, statementMethod, statementArgs) -> {
                                                                    if (statementMethod
                                                                            .getName()
                                                                            .equals("executeQuery"))
                                                                        queryStarted.countDown();
                                                                    try {
                                                                        return statementMethod.invoke(
                                                                                statement, statementArgs);
                                                                    } catch (InvocationTargetException failure) {
                                                                        throw failure.getCause();
                                                                    }
                                                                });
                                                    } catch (InvocationTargetException failure) {
                                                        throw failure.getCause();
                                                    }
                                                });
                                    } catch (InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
                        var pending = executor.submit(() -> {
                            new OwnedGatewayFixture(observedDatasource, otherId, otherMarker, otherHeaderMarker)
                                    .close();
                            return null;
                        });
                        assertThat(queryStarted.await(5, TimeUnit.SECONDS)).isTrue();
                        assertThatThrownBy(() -> pending.get(100, TimeUnit.MILLISECONDS))
                                .isInstanceOf(java.util.concurrent.TimeoutException.class);
                        try (var delete = connection.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                            delete.setString(1, otherId);
                            assertThat(delete.executeUpdate()).isEqualTo(1);
                        }
                        try (var insert = connection.prepareStatement(
                                "INSERT INTO clever_gateway (id,name,url,transport,auth_type,gateway_mode,enabled,visibility,remove_headers_json,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                            insert.setString(1, otherId);
                            insert.setString(2, replacementMarker);
                            insert.setString(3, "http://127.0.0.1/mcp");
                            insert.setString(4, "streamable-http");
                            insert.setString(5, "open");
                            insert.setString(6, "catalog");
                            insert.setBoolean(7, true);
                            insert.setString(8, "public");
                            insert.setString(9, "[]");
                            insert.setLong(10, 1L);
                            insert.setLong(11, 1L);
                            insert.setLong(12, 1L);
                            assertThat(insert.executeUpdate()).isEqualTo(1);
                        }
                        try (var update = connection.prepareStatement(
                                "UPDATE clever_gateway_header_policy SET passthrough_headers=? WHERE gateway_id=?")) {
                            update.setString(1, replacementHeaderMarker);
                            update.setString(2, otherId);
                            assertThat(update.executeUpdate()).isEqualTo(1);
                        }
                        connection.commit();
                        pending.get(5, TimeUnit.SECONDS);
                        assertThat(governance
                                        .headerPolicy(otherId)
                                        .orElseThrow()
                                        .passthroughHeaders())
                                .containsExactly(replacementHeaderMarker);
                        assertThat(core.store()
                                        .getGateway(otherId)
                                        .orElseThrow()
                                        .name())
                                .isEqualTo(replacementMarker);
                    } finally {
                        connection.rollback();
                    }
                }
            }
        }
    }

    private static void verifyExternalDirectProxyList(String database, String dialect) throws Exception {
        verifyExternalDirectProxyList(database, dialect, false);
    }

    private static void verifyExternalDirectProxyList(String database, String dialect, boolean httpPlugin)
            throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + database + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        verifyDirectProxyListSnapshots(
                url, dialect, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), false, httpPlugin);
    }

    private static void verifyDirectProxyListSnapshots(
            String targetUrl, String dialect, String username, String password, boolean allSettings, boolean httpPlugin)
            throws Exception {
        verifyDirectProxyListSnapshots(targetUrl, dialect, username, password, allSettings, httpPlugin, null);
    }

    private static void verifyDirectProxyListSnapshots(
            String targetUrl,
            String dialect,
            String username,
            String password,
            boolean allSettings,
            boolean httpPlugin,
            String oauthGrant)
            throws Exception {
        verifyDirectProxyListSnapshots(
                targetUrl, dialect, username, password, allSettings, httpPlugin, oauthGrant, false);
    }

    private static void verifyDirectProxyListSnapshots(
            String targetUrl,
            String dialect,
            String username,
            String password,
            boolean allSettings,
            boolean httpPlugin,
            String oauthGrant,
            boolean oidc)
            throws Exception {
        boolean oauth = oauthGrant != null;
        boolean userCredential = "authorization_code".equals(oauthGrant) || "token-exchange-user".equals(oauthGrant);
        String jdbcScheme = dialect.equals("h2") ? "jdbc:h2:tcp:" : "jdbc:";
        java.net.URI target = java.net.URI.create(targetUrl.substring(jdbcScheme.length()));
        int port = target.getPort() >= 0 ? target.getPort() : (dialect.equals("postgresql") ? 5432 : 3306);
        try (var proxy = new SnapshotDatabaseProxy(target.getHost(), port)) {
            String proxied = jdbcScheme + (dialect.equals("h2") ? "" : target.getScheme() + ":")
                    + "//127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            var driver = new ProbeDriver(proxied);
            DriverManager.registerDriver(driver);
            try {
                for (int flags : allSettings ? List.of(0, 1, 2, 3) : oauth ? List.of(0) : List.of(3)) {
                    boolean taskEnabled = (flags & 1) != 0;
                    boolean mrtrEnabled = (flags & 2) != 0;
                    var calls = new AtomicInteger();
                    var observedSecurityHeader = new AtomicReference<String>();
                    var keyGenerator = java.security.KeyPairGenerator.getInstance("RSA");
                    keyGenerator.initialize(2048);
                    var oidcKeys = oidc ? keyGenerator.generateKeyPair() : null;
                    var jwksGate = new AtomicReference<Gate>();
                    String issuer = "https://oidc-route.example/issuer";
                    var tokenRequests = new AtomicInteger();
                    var challengeRequests = new AtomicInteger();
                    var rejectNext = new AtomicBoolean();
                    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                    upstream.createContext("/resource-metadata", exchange -> {
                        try (exchange) {
                            challengeRequests.incrementAndGet();
                            exchange.sendResponseHeaders(500, -1);
                        }
                    });
                    if (oidc)
                        upstream.createContext("/jwks", exchange -> {
                            try (exchange) {
                                Gate gate = jwksGate.getAndSet(null);
                                if (gate != null) {
                                    gate.reached.countDown();
                                    try {
                                        if (!gate.resume.await(10, TimeUnit.SECONDS))
                                            throw new IllegalStateException("JWKS gate timeout");
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException(interrupted);
                                    }
                                }
                                var key = (java.security.interfaces.RSAPublicKey) oidcKeys.getPublic();
                                var document = JSON.createObjectNode();
                                document.putArray("keys")
                                        .addObject()
                                        .put("kty", "RSA")
                                        .put("use", "sig")
                                        .put("alg", "RS256")
                                        .put("kid", "route-key")
                                        .put("n", oidcUnsigned(key.getModulus()))
                                        .put("e", oidcUnsigned(key.getPublicExponent()));
                                byte[] body = JSON.writeValueAsBytes(document);
                                exchange.getResponseHeaders().set("Content-Type", "application/json");
                                exchange.sendResponseHeaders(200, body.length);
                                exchange.getResponseBody().write(body);
                            }
                        });
                    upstream.createContext("/token", exchange -> {
                        try (exchange) {
                            tokenRequests.incrementAndGet();
                            exchange.getRequestBody().readAllBytes();
                            byte[] body =
                                    "{\"access_token\":\"snapshot-token\",\"refresh_token\":\"next-refresh\",\"expires_in\":3600}"
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        }
                    });
                    upstream.createContext("/mcp", exchange -> {
                        try (exchange) {
                            if (oauth)
                                assertThat(exchange.getRequestHeaders().getFirst("Authorization"))
                                        .isEqualTo("Bearer snapshot-token");
                            calls.incrementAndGet();
                            observedSecurityHeader.set(
                                    exchange.getRequestHeaders().getFirst("baggage"));
                            var req = JSON.readTree(exchange.getRequestBody());
                            if (rejectNext.compareAndSet(true, false)) {
                                exchange.getResponseHeaders()
                                        .set(
                                                "WWW-Authenticate",
                                                "Bearer resource_metadata=\"http://127.0.0.1:"
                                                        + upstream.getAddress().getPort() + "/resource-metadata\"");
                                exchange.sendResponseHeaders(401, -1);
                                return;
                            }
                            var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                            response.set("id", req.get("id"));
                            var result = response.putObject("result").put("resultType", "complete");
                            if ("tools/list".equals(req.path("method").asText())) {
                                result.put("ttlMs", 0).put("cacheScope", "private");
                                result.putArray("tools")
                                        .addObject()
                                        .put("name", "echo")
                                        .putObject("inputSchema")
                                        .put("type", "object");
                            } else {
                                result.putArray("content")
                                        .addObject()
                                        .put("type", "text")
                                        .put("text", "ok");
                            }
                            byte[] body = JSON.writeValueAsBytes(response);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        }
                    });
                    upstream.start();
                    var priorPluginRuntime = new AtomicReference<PluginRuntimeFixture>();
                    var ownedGateway = new AtomicReference<OwnedGatewayFixture>();
                    try (var lifecycle = new ApplicationLifecycle();
                            AutoCloseable restorePluginRuntime = () -> {
                                var previous = priorPluginRuntime.get();
                                if (previous != null) previous.close();
                            };
                            AutoCloseable cleanupGateway = () -> {
                                var owned = ownedGateway.get();
                                if (owned != null) owned.close();
                            }) {
                        var baseConfig = config("jdbc:clever-probe:" + proxied, dialect, username, password);
                        if (oauth) baseConfig = withResourceMetadata(baseConfig);
                        if (oidc)
                            baseConfig = oidcRouteConfig(
                                    baseConfig,
                                    issuer,
                                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/jwks");
                        var core = ApplicationComponents.openCore(lifecycle, baseConfig);
                        var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(
                                        core.stores())
                                .primary()
                                .unwrap(com.zaxxer.hikari.HikariDataSource.class);
                        // Shorten the legacy plugin/authentication path during an actual outage;
                        // the production pool uses a 10-second acquisition timeout.
                        if (httpPlugin) pool.setConnectionTimeout(1000);
                        pool.setMetricsTrackerFactory((name, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                            @Override
                            public void recordConnectionAcquiredNanos(long elapsed) {
                                if (driver.measuring.get()
                                        && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                                        && !isAuditWorker()
                                        && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                                    driver.borrows.incrementAndGet();
                            }
                        });
                        String suffix = UUID.randomUUID().toString();
                        var identity = ApplicationComponents.openIdentity(core, lifecycle);
                        var user = oidc
                                ? identity.identities()
                                        .findOrCreateOidcUser(
                                                issuer,
                                                "route-subject",
                                                "oidc-" + suffix,
                                                null,
                                                false,
                                                "OIDC Route",
                                                true)
                                : identity.identities()
                                        .createUser("direct-" + suffix, null, null, "hash", true, List.of());
                        if (oidc)
                            identity.identities()
                                    .assignRole(
                                            user.id(),
                                            "platform_admin",
                                            icu.funkye.clever.auth.RoleCatalog.Scope.GLOBAL,
                                            null);
                        long now = Instant.now().getEpochSecond();
                        var token = new ApiTokenRecord(
                                UUID.randomUUID().toString(),
                                user.id(),
                                "direct-list-" + suffix,
                                Set.of("tools.read", "tools.execute"),
                                Set.of(),
                                false,
                                now,
                                now + 3600,
                                null);
                        identity.tokenStore().create(token);
                        var outageToken = new ApiTokenRecord(
                                UUID.randomUUID().toString(),
                                user.id(),
                                "direct-outage-" + suffix,
                                Set.of("tools.read", "tools.execute"),
                                Set.of(),
                                false,
                                now,
                                now + 3600,
                                null);
                        identity.tokenStore().create(outageToken);
                        String outageBearer = identity.jwt().issueApiToken(outageToken);
                        String humanBearer = identity.jwt().issueApiToken(token);
                        var session = identity.sessions()
                                .issue(identity.jwt(), user.id(), null, user.version(), now, now + 3600);
                        String bearer = oidc ? oidcRouteToken(oidcKeys, issuer) : session.token();
                        String id = suffix;
                        String gatewayMarker = "fixture-" + UUID.randomUUID();
                        var directGateway = new GatewayRecord(
                                id,
                                gatewayMarker,
                                "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
                                "streamable-http",
                                oauth ? "oauth" : "open",
                                oauth
                                        ? JSON.createObjectNode()
                                                .put(
                                                        "grant_type",
                                                        "token-exchange-user".equals(oauthGrant)
                                                                ? "token-exchange"
                                                                : oauthGrant)
                                                .put(
                                                        "subject_token_source",
                                                        "token-exchange-user".equals(oauthGrant)
                                                                ? "user_oauth_token"
                                                                : "inbound_user_jwt")
                                                .put("target_audience", "https://audience.example")
                                                .put(
                                                        "token_url",
                                                        "http://127.0.0.1:"
                                                                + upstream.getAddress()
                                                                        .getPort() + "/token")
                                                .put("client_id", "test")
                                                .put("client_secret", "secret")
                                                .put(
                                                        "authorization_url",
                                                        "http://127.0.0.1:"
                                                                + upstream.getAddress()
                                                                        .getPort() + "/authorize")
                                                .put(
                                                        "redirect_uri",
                                                        "http://127.0.0.1:"
                                                                + upstream.getAddress()
                                                                        .getPort() + "/callback")
                                        : null,
                                true,
                                Visibility.PUBLIC,
                                null,
                                null,
                                Map.of(),
                                List.of(),
                                1L,
                                1L,
                                1L,
                                0,
                                0,
                                0,
                                icu.funkye.clever.registry.GatewayMode.DIRECT_PROXY);
                        ownedGateway.set(new OwnedGatewayFixture(pool, id, gatewayMarker));
                        core.store().createGateway(directGateway);
                        var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
                        if (userCredential) {
                            String gatewayUrl = directGateway.url();
                            String tokenUrl = directGateway
                                    .oauthConfig()
                                    .path("token_url")
                                    .asText();
                            String binding = icu.funkye.clever.persistence.StableKeyHash.sha256(
                                    "clever-oauth-endpoint-v1:" + gatewayUrl.length() + ":" + gatewayUrl
                                            + tokenUrl.length() + ":" + tokenUrl);
                            gateway.gatewayOAuthStore()
                                    .saveToken(new icu.funkye.clever.oauth.GatewayOAuthToken(
                                            id,
                                            user.id(),
                                            null,
                                            "snapshot-token",
                                            "initial-refresh",
                                            "Bearer",
                                            now + 3600,
                                            List.of(),
                                            now,
                                            now,
                                            binding));
                        }
                        String subjectRevision = "token-exchange-user".equals(oauthGrant)
                                ? gateway.gatewayOAuthStore()
                                        .findToken(id, user.id())
                                        .orElseThrow()
                                        .storageRevision()
                                : null;
                        var originalPlugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
                        var preHttpCalls = new AtomicInteger();
                        var postHttpCalls = new AtomicInteger();
                        var httpPreGate = new AtomicReference<Gate>();
                        var httpPostGate = new AtomicReference<Gate>();
                        var plugin = new CleverPlugin() {
                            @Override
                            public String name() {
                                return "direct-http-snapshot-test";
                            }

                            @Override
                            public Set<PluginHook> hooks() {
                                return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
                            }

                            @Override
                            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                                preHttpCalls.incrementAndGet();
                                Gate gate = httpPreGate.getAndSet(null);
                                if (gate != null) {
                                    gate.reached.countDown();
                                    try {
                                        if (!gate.resume.await(10, TimeUnit.SECONDS))
                                            throw new IllegalStateException("HTTP plugin gate timeout");
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException(interrupted);
                                    }
                                }
                                return PluginDecision.allow(context.headers()
                                        .put("authorization", "Bearer forged")
                                        .put("mcp-method", "tools/call")
                                        .put("x-context-forge-gateway-id", "forged")
                                        .put("baggage", "security=active"));
                            }

                            @Override
                            public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                                postHttpCalls.incrementAndGet();
                                Gate gate = httpPostGate.getAndSet(null);
                                if (gate != null) {
                                    gate.reached.countDown();
                                    try {
                                        if (!gate.resume.await(10, TimeUnit.SECONDS))
                                            throw new IllegalStateException("HTTP post-plugin gate timeout");
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException(interrupted);
                                    }
                                }
                                return PluginDecision.allow(
                                        context.responseHeaders().put("x-direct-http-hook", "active"));
                            }
                        };
                        PluginPipeline testPipeline = null;
                        var plugins = originalPlugins;
                        if (oidc && !httpPlugin) {
                            var emptyRegistry =
                                    new PluginRegistry(false, List.of(), originalPlugins.pluginRuntimeStore());
                            testPipeline = new PluginPipeline(
                                    emptyRegistry,
                                    new PluginExecutionSettings(java.time.Duration.ofSeconds(10), 0),
                                    originalPlugins.toolPluginBindings(),
                                    originalPlugins.a2aPluginBindings());
                            plugins = new ApplicationComponents.Plugins(
                                    originalPlugins.pluginRuntimeStore(),
                                    emptyRegistry,
                                    originalPlugins.toolPluginBindings(),
                                    originalPlugins.a2aPluginBindings(),
                                    testPipeline,
                                    originalPlugins.mcpAppsPolicy(),
                                    originalPlugins.appBridgeCleanup(),
                                    originalPlugins.appBridgeSessionService());
                        }
                        if (httpPlugin) {
                            // The matrix shares a database across classes; restore both original rows even on failure.
                            priorPluginRuntime.set(
                                    PluginRuntimeFixture.capture(targetUrl, username, password, plugin.name()));
                            originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                            originalPlugins
                                    .pluginRuntimeStore()
                                    .setPluginMode(plugin.name(), PluginMode.ENFORCE, "test");
                            // The durable runtime enables this plugin even though the startup default is off.
                            var registry =
                                    new PluginRegistry(false, List.of(plugin), originalPlugins.pluginRuntimeStore());
                            testPipeline = new PluginPipeline(
                                    registry,
                                    new PluginExecutionSettings(java.time.Duration.ofSeconds(10), 0),
                                    originalPlugins.toolPluginBindings(),
                                    originalPlugins.a2aPluginBindings());
                            plugins = new ApplicationComponents.Plugins(
                                    originalPlugins.pluginRuntimeStore(),
                                    registry,
                                    originalPlugins.toolPluginBindings(),
                                    originalPlugins.a2aPluginBindings(),
                                    testPipeline,
                                    originalPlugins.mcpAppsPolicy(),
                                    originalPlugins.appBridgeCleanup(),
                                    originalPlugins.appBridgeSessionService());
                        }
                        // Both composite loaders commit before BoundedSnapshot publishes. Hold the first
                        // Tool commit in one H2 case to exercise the gap after both JDBC commits.
                        int beforeRefresh = driver.refreshCommits.get();
                        driver.toolCommits = new CountDownLatch(2);
                        Gate firstToolCommit =
                                httpPlugin && allSettings && flags == 0 && dialect.equals("h2") ? new Gate() : null;
                        driver.afterToolCommit.set(firstToolCommit);
                        var router = liveDelegationRoutes(
                                        core,
                                        identity,
                                        gateway,
                                        plugins,
                                        lifecycle,
                                        new icu.funkye.clever.mcp.DirectProxySettings(true, taskEnabled, mrtrEnabled))
                                .router();
                        var pipelineToClose = testPipeline;
                        try (pipelineToClose;
                                var netty = new NettyHttp1TestServer(router)) {
                            if (firstToolCommit != null) {
                                try {
                                    assertThat(firstToolCommit.reached.await(5, TimeUnit.SECONDS))
                                            .isTrue();
                                    awaitRefreshes(driver, beforeRefresh + 2);
                                    var cold = post(netty, "/mcp", bearer, "tools/list", id);
                                    assertThat(cold.statusCode())
                                            .as(cold.body())
                                            .isEqualTo(503);
                                    assertThat(cold.body())
                                            .isEqualTo("{\"detail\":\"Data-plane snapshot unavailable\"}");
                                    assertThat(preHttpCalls).hasValue(0);
                                    assertThat(postHttpCalls).hasValue(0);
                                    assertThat(calls).hasValue(0);
                                } finally {
                                    firstToolCommit.resume.countDown();
                                }
                            }
                            // The same fixed-delay Tool scheduler cannot start its second load until
                            // the first refresh returns. Never retry the measured list or Tool call.
                            assertThat(driver.toolCommits.await(8, TimeUnit.SECONDS))
                                    .as("second Tool snapshot commit, flags=%s", flags)
                                    .isTrue();
                            if (oidc) {
                                var gate = new Gate();
                                jwksGate.set(gate);
                                String staleForgery = oidcRouteToken(keyGenerator.generateKeyPair(), issuer);
                                String probePlugin = "jwks-" + UUID.randomUUID();
                                try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                    int before = calls.get();
                                    var pending =
                                            executor.submit(() -> post(netty, "/mcp", staleForgery, "tools/list", id));
                                    try {
                                        assertThat(gate.reached.await(5, TimeUnit.SECONDS))
                                                .isTrue();
                                        int refresh = driver.refreshCommits.get();
                                        originalPlugins
                                                .pluginRuntimeStore()
                                                .setPluginMode(probePlugin, PluginMode.ENFORCE, "test");
                                        awaitRefreshes(driver, refresh + 2);
                                        gate.resume.countDown();
                                        assertThat(pending.get(5, TimeUnit.SECONDS)
                                                        .statusCode())
                                                .isEqualTo(503);
                                        assertThat(calls).hasValue(before);
                                    } finally {
                                        gate.resume.countDown();
                                        originalPlugins.pluginRuntimeStore().clearPluginMode(probePlugin, "test");
                                    }
                                }
                                int refresh = driver.refreshCommits.get();
                                awaitRefreshes(driver, refresh + 2);
                            }
                            if (userCredential) {
                                long warmDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                while (!JSON.readTree(post(netty, "/mcp", bearer, "tools/list", id)
                                                .body())
                                        .has("result")) {
                                    if (System.nanoTime() >= warmDeadline)
                                        throw new AssertionError("OAuth cache did not warm");
                                    Thread.sleep(50);
                                }
                            }
                            driver.executions.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            var list = post(netty, "/mcp", bearer, "tools/list", id);
                            driver.measuring.set(false);
                            assertThat(JSON.readTree(list.body()).path("result").path("tools"))
                                    .as(list.body())
                                    .hasSize(1);
                            assertThat(driver.executions)
                                    .as("list must not execute SQL, flags=%s", flags)
                                    .hasValue(0);
                            assertThat(driver.borrows)
                                    .as("list must not borrow JDBC, flags=%s", flags)
                                    .hasValue(0);
                            if (httpPlugin) {
                                assertThat(preHttpCalls).hasValue(1);
                                assertThat(postHttpCalls).hasValue(1);
                                assertThat(list.headers().firstValue("x-direct-http-hook"))
                                        .contains("active");
                            }
                            driver.executions.set(0);
                            driver.measuring.set(true);
                            var call = post(netty, "/mcp", bearer, "tools/call", id);
                            driver.measuring.set(false);
                            assertThat(JSON.readTree(call.body()).has("result"))
                                    .as(call.body())
                                    .isTrue();
                            if (flags != 0)
                                assertThat(driver.executions.get())
                                        .as("call keeps JDBC path")
                                        .isPositive();
                            else assertThat(driver.executions).hasValue(0);
                            if (oauth && flags == 0)
                                assertThat(driver.borrows)
                                        .as("OAuth call must not borrow JDBC")
                                        .hasValue(0);
                            if (oidc) {
                                var forgedKeyGenerator = java.security.KeyPairGenerator.getInstance("RSA");
                                forgedKeyGenerator.initialize(2048);
                                String forged = oidcRouteToken(forgedKeyGenerator.generateKeyPair(), issuer);
                                int beforeInvalid = calls.get();
                                int preInvalid = preHttpCalls.get();
                                for (String method : List.of("tools/list", "tools/call")) {
                                    driver.executions.set(0);
                                    driver.borrows.set(0);
                                    driver.measuring.set(true);
                                    var invalid = post(netty, "/mcp", forged, method, id);
                                    driver.measuring.set(false);
                                    assertThat(invalid.statusCode()).isEqualTo(401);
                                    assertThat(invalid.headers().firstValue("content-type"))
                                            .contains("application/json; charset=utf-8");
                                    assertThat(invalid.headers().firstValue("www-authenticate"))
                                            .contains("Bearer realm=\"clever-mcp\"");
                                    assertThat(driver.executions).hasValue(0);
                                    assertThat(driver.borrows).hasValue(0);
                                }
                                assertThat(calls).hasValue(beforeInvalid);
                                if (httpPlugin) assertThat(preHttpCalls).hasValue(preInvalid + 2);
                                try (var c = DriverManager.getConnection(targetUrl, username, password);
                                        var update =
                                                c.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                                    update.setBoolean(1, false);
                                    update.setString(2, user.id());
                                    assertThat(update.executeUpdate()).isEqualTo(1);
                                }
                                try {
                                    awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                                    for (String method : List.of("tools/list", "tools/call")) {
                                        driver.executions.set(0);
                                        driver.borrows.set(0);
                                        driver.measuring.set(true);
                                        var disabled = post(netty, "/mcp", bearer, method, id);
                                        driver.measuring.set(false);
                                        assertThat(disabled.statusCode()).isEqualTo(401);
                                        assertThat(driver.executions).hasValue(0);
                                        assertThat(driver.borrows).hasValue(0);
                                    }
                                    assertThat(calls).hasValue(beforeInvalid);
                                } finally {
                                    try (var c = DriverManager.getConnection(targetUrl, username, password);
                                            var update =
                                                    c.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                                        update.setBoolean(1, true);
                                        update.setString(2, user.id());
                                        update.executeUpdate();
                                    }
                                }
                                awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                            }
                            if (oauth) {
                                int beforeRejected = calls.get();
                                int beforeTokenRequest = tokenRequests.get();
                                rejectNext.set(true);
                                var rejected = post(netty, "/mcp", bearer, "tools/list", id);
                                if ("client_credentials".equals(oauthGrant)) {
                                    assertThat(JSON.readTree(rejected.body()).has("error"))
                                            .isTrue();
                                    assertThat(calls).hasValue(beforeRejected + 1);
                                    assertThat(JSON.readTree(post(netty, "/mcp", bearer, "tools/list", id)
                                                            .body())
                                                    .has("result"))
                                            .isTrue();
                                } else if ("authorization_code".equals(oauthGrant)) {
                                    assertThat(JSON.readTree(rejected.body()).has("error"))
                                            .isTrue();
                                    assertThat(calls).hasValue(beforeRejected + 1);
                                    long refreshDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                    boolean refreshed = false;
                                    while (System.nanoTime() < refreshDeadline) {
                                        if (JSON.readTree(post(netty, "/mcp", bearer, "tools/list", id)
                                                        .body())
                                                .has("result")) {
                                            refreshed = true;
                                            break;
                                        }
                                        Thread.sleep(50);
                                    }
                                    assertThat(refreshed).isTrue();
                                } else {
                                    assertThat(JSON.readTree(rejected.body()).has("result"))
                                            .isTrue();
                                    assertThat(calls).hasValue(beforeRejected + 2);
                                }
                                assertThat(tokenRequests.get()).isEqualTo(beforeTokenRequest + 1);
                                assertThat(challengeRequests)
                                        .as("ordinary snapshot invokes do not enter the legacy challenge path")
                                        .hasValue(0);
                                if ("token-exchange-user".equals(oauthGrant)) {
                                    assertThat(gateway.gatewayOAuthStore()
                                                    .findToken(id, user.id())
                                                    .orElseThrow()
                                                    .storageRevision())
                                            .as("upstream exchange-token rejection must not delete the subject")
                                            .isEqualTo(subjectRevision);
                                }
                                if (httpPlugin) {
                                    for (String path : List.of("/mcp//", "/mcp%2F%2F")) {
                                        int before = calls.get();
                                        long pathDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                        java.net.http.HttpResponse<String> unmatched = null;
                                        while (true) {
                                            long remaining = pathDeadline - System.nanoTime();
                                            if (remaining <= 0) break;
                                            // This reserved, unmatched path cannot dispatch to MCP or an LLM
                                            // provider. Each probe is independent; production never retries a 409.
                                            unmatched = post(
                                                    netty, path, bearer, "tools/call", id, Duration.ofNanos(remaining));
                                            assertThat(calls).hasValue(before);
                                            if (unmatched.statusCode() == 404) break;
                                            if (unmatched.statusCode() == 409) {
                                                assertThat(JSON.readTree(unmatched.body()))
                                                        .isEqualTo(
                                                                JSON.readTree(
                                                                        "{\"error\":{\"code\":\"policy_changed\",\"outcome\":\"unknown\",\"retryable\":false}}"));
                                                assertThat(unmatched.headers().allValues("x-should-retry"))
                                                        .containsExactly("false");
                                            } else {
                                                assertThat(unmatched.statusCode())
                                                        .as(unmatched.body())
                                                        .isEqualTo(503);
                                                assertThat(JSON.readTree(unmatched.body()))
                                                        .isEqualTo(JSON.readTree(
                                                                "{\"detail\":\"Data-plane snapshot unavailable\"}"));
                                            }
                                            Thread.sleep(50);
                                        }
                                        assertThat(unmatched)
                                                .as("path probe did not start before deadline")
                                                .isNotNull();
                                        assertThat(unmatched.statusCode())
                                                .as(unmatched.body())
                                                .isEqualTo(404);
                                    }
                                    long failedAuditBeforeOutage = gateway.dataPlaneAudit()
                                                    .enabled()
                                            ? metricCounter(
                                                    core.platformMetrics().prometheus(),
                                                    "clever_audit_writes_failed_total")
                                            : 0;
                                    proxy.disconnect();
                                    try {
                                        Thread.sleep(5500);
                                        int pre = preHttpCalls.get();
                                        int post = postHttpCalls.get();
                                        driver.executions.set(0);
                                        driver.borrows.set(0);
                                        driver.measuring.set(true);
                                        for (String path : List.of("/mcp", "/mcp/", "/mcp%2F", "/%6dcp%2f")) {
                                            var duringOutage = post(netty, path, bearer, "tools/call", id);
                                            var listingDuringOutage = post(netty, path, bearer, "tools/list", id);
                                            assertThat(JSON.readTree(duringOutage.body())
                                                            .has("result"))
                                                    .as(path + " " + duringOutage.body())
                                                    .isTrue();
                                            assertThat(JSON.readTree(listingDuringOutage.body())
                                                            .has("result"))
                                                    .as(path + " " + listingDuringOutage.body())
                                                    .isTrue();
                                        }
                                        driver.measuring.set(false);
                                        assertThat(driver.executions).hasValue(0);
                                        assertThat(driver.borrows).hasValue(0);
                                        assertThat(preHttpCalls).hasValue(pre + 8);
                                        assertThat(postHttpCalls).hasValue(post + 8);
                                        assertThat(observedSecurityHeader).hasValue("security=active");
                                        if (gateway.dataPlaneAudit().enabled()) {
                                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
                                            while (metricCounter(
                                                                    core.platformMetrics()
                                                                            .prometheus(),
                                                                    "clever_audit_writes_failed_total")
                                                            <= failedAuditBeforeOutage
                                                    && System.nanoTime() < deadline) Thread.sleep(25);
                                            assertThat(metricCounter(
                                                            core.platformMetrics()
                                                                    .prometheus(),
                                                            "clever_audit_writes_failed_total"))
                                                    .as(
                                                            "audit persistence failed off the request path during database outage")
                                                    .isGreaterThan(failedAuditBeforeOutage);
                                        }
                                        if (oidc) {
                                            var forgedKey = java.security.KeyPairGenerator.getInstance("RSA");
                                            forgedKey.initialize(2048);
                                            String forged = oidcRouteToken(forgedKey.generateKeyPair(), issuer);
                                            int beforeInvalid = calls.get();
                                            driver.executions.set(0);
                                            driver.borrows.set(0);
                                            driver.measuring.set(true);
                                            var invalid = post(netty, "/mcp", forged, "tools/call", id);
                                            driver.measuring.set(false);
                                            assertThat(invalid.statusCode()).isEqualTo(401);
                                            assertThat(driver.executions).hasValue(0);
                                            assertThat(driver.borrows).hasValue(0);
                                            assertThat(calls).hasValue(beforeInvalid);
                                        }
                                        int beforeHuman = calls.get();
                                        var unavailableHuman = post(netty, "/mcp", humanBearer, "tools/call", id);
                                        assertThat(unavailableHuman.statusCode())
                                                .isEqualTo(503);
                                        assertThat(calls).hasValue(beforeHuman);
                                    } finally {
                                        driver.measuring.set(false);
                                        proxy.reconnect();
                                    }
                                    long recoveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                    boolean databaseRecovered = false;
                                    while (System.nanoTime() < recoveryDeadline) {
                                        try (var c = pool.getConnection()) {
                                            databaseRecovered = c.isValid(2);
                                            if (databaseRecovered) break;
                                        } catch (SQLException unavailable) {
                                            Thread.sleep(100);
                                        }
                                    }
                                    assertThat(databaseRecovered).isTrue();
                                    long humanDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                                    boolean humanRevalidated = false;
                                    while (System.nanoTime() < humanDeadline) {
                                        driver.executions.set(0);
                                        driver.measuring.set(true);
                                        var human = post(netty, "/mcp", humanBearer, "tools/list", id);
                                        driver.measuring.set(false);
                                        if (JSON.readTree(human.body()).has("result") && driver.executions.get() > 0) {
                                            humanRevalidated = true;
                                            break;
                                        }
                                        Thread.sleep(50);
                                    }
                                    assertThat(humanRevalidated)
                                            .as("human token revalidates with JDBC")
                                            .isTrue();
                                    if (gateway.dataPlaneAudit().enabled()) {
                                        // The snapshot may still be warming right after the database returns. Only the
                                        // exact "unavailable" 503 is retried, each attempt with its own correlation.
                                        long auditDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                        String unavailable = "{\"detail\":\"Data-plane snapshot unavailable\"}";
                                        java.net.http.HttpResponse<String> recovered = null;
                                        String correlation = null;
                                        while (System.nanoTime() < auditDeadline) {
                                            correlation = "audit-recovered-" + UUID.randomUUID();
                                            long remaining = auditDeadline - System.nanoTime();
                                            if (remaining <= 0) break;
                                            var attempt = post(
                                                    netty,
                                                    "/mcp",
                                                    bearer,
                                                    "tools/list",
                                                    id,
                                                    Duration.ofNanos(remaining),
                                                    correlation);
                                            if (attempt.statusCode() == 503 && unavailable.equals(attempt.body())) {
                                                Thread.sleep(50);
                                                continue;
                                            }
                                            recovered = attempt;
                                            break;
                                        }
                                        assertThat(recovered)
                                                .as("tools/list succeeded after recovery")
                                                .isNotNull();
                                        assertThat(recovered.statusCode())
                                                .as(recovered.body())
                                                .isEqualTo(200);
                                        assertThat(JSON.readTree(recovered.body())
                                                        .has("result"))
                                                .as(recovered.body())
                                                .isTrue();
                                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                        boolean persisted = false;
                                        while (System.nanoTime() < deadline) {
                                            try (var c = pool.getConnection();
                                                    var statement = c.prepareStatement(
                                                            "SELECT COUNT(*) FROM clever_audit_trail WHERE correlation_id=?")) {
                                                statement.setString(1, correlation);
                                                try (var rows = statement.executeQuery()) {
                                                    persisted = rows.next() && rows.getLong(1) == 1;
                                                }
                                            }
                                            if (persisted) break;
                                            Thread.sleep(50);
                                        }
                                        assertThat(persisted)
                                                .as("new audit record persists after recovery")
                                                .isTrue();
                                    }
                                    if (!oidc) {
                                        var bindings = core.stores()
                                                .require(icu.funkye.clever.plugins.A2AAgentPluginBindingStore.class);
                                        var unsupported = bindings.upsert(
                                                new icu.funkye.clever.plugins.A2AAgentPluginBindingStore.Seed(
                                                        "unrelated-" + suffix,
                                                        "*",
                                                        "guard",
                                                        PluginMode.ENFORCE,
                                                        1,
                                                        "{}",
                                                        "disable",
                                                        null),
                                                "test");
                                        try {
                                            awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                                            long legacyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                            boolean usedLegacy = false;
                                            while (System.nanoTime() < legacyDeadline) {
                                                driver.executions.set(0);
                                                driver.measuring.set(true);
                                                var legacyCall = post(netty, "/mcp", bearer, "tools/call", id);
                                                driver.measuring.set(false);
                                                if (JSON.readTree(legacyCall.body())
                                                                .has("result")
                                                        && driver.executions.get() > 0) {
                                                    usedLegacy = true;
                                                    break;
                                                }
                                                Thread.sleep(50);
                                            }
                                            assertThat(usedLegacy)
                                                    .as("unsupported policy pins both stages to legacy")
                                                    .isTrue();
                                        } finally {
                                            driver.measuring.set(false);
                                            bindings.deleteById(unsupported.id());
                                        }
                                        awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                                    }
                                    if (oidc) {
                                        var team = identity.identities()
                                                .createTeam("OIDC pending " + suffix, null, null, List.of());
                                        identity.identities()
                                                .addPendingExternalTeamMember(
                                                        team.id(),
                                                        new icu.funkye.clever.auth.PendingExternalMemberSeed(
                                                                issuer, "route-subject", null, "viewer"));
                                        int pendingRefresh = driver.refreshCommits.get();
                                        awaitRefreshes(driver, pendingRefresh + 2);
                                        long pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                                        boolean observedLegacy = false;
                                        while (!identity.identities()
                                                        .listPendingExternalTeamMembers(team.id())
                                                        .isEmpty()
                                                && System.nanoTime() < pendingDeadline) {
                                            driver.executions.set(0);
                                            driver.measuring.set(true);
                                            var transition = post(netty, "/mcp", bearer, "tools/list", id);
                                            driver.measuring.set(false);
                                            if (driver.executions.get() > 0) observedLegacy = true;
                                            assertThat(transition.statusCode()).isIn(200, 503);
                                            Thread.sleep(50);
                                        }
                                        assertThat(observedLegacy)
                                                .as("pending invitation uses durable route")
                                                .isTrue();
                                        assertThat(identity.identities().listPendingExternalTeamMembers(team.id()))
                                                .isEmpty();
                                        awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                                    }
                                    var gate = new Gate();
                                    httpPreGate.set(gate);
                                    try (var executor =
                                            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                        var pending =
                                                executor.submit(() -> post(netty, "/mcp", bearer, "tools/call", id));
                                        try {
                                            assertThat(gate.reached.await(5, TimeUnit.SECONDS))
                                                    .isTrue();
                                            int refresh = driver.refreshCommits.get();
                                            originalPlugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                            awaitRefreshes(driver, refresh + 2);
                                            awaitHttpPluginState(
                                                    () -> postDirectBody(
                                                            netty,
                                                            bearer,
                                                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                            id),
                                                    preHttpCalls,
                                                    driver,
                                                    false,
                                                    202);
                                            int beforeRelease = calls.get();
                                            gate.resume.countDown();
                                            assertThat(pending.get(5, TimeUnit.SECONDS)
                                                            .statusCode())
                                                    .isEqualTo(503);
                                            assertThat(calls).hasValue(beforeRelease);
                                        } finally {
                                            gate.resume.countDown();
                                        }
                                    }
                                    int refresh = driver.refreshCommits.get();
                                    originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                    awaitRefreshes(driver, refresh + 2);
                                    awaitHttpPluginState(
                                            () -> postDirectBody(
                                                    netty,
                                                    bearer,
                                                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                    id),
                                            preHttpCalls,
                                            driver,
                                            true,
                                            202);
                                    // Every equivalent route must select the same HTTP and business generation.
                                    for (String alias : List.of("/mcp/", "/mcp%2F", "/%6dcp%2f")) {
                                        var slashPreGate = new Gate();
                                        httpPreGate.set(slashPreGate);
                                        try (var executor =
                                                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                            var pending =
                                                    executor.submit(() -> post(netty, alias, bearer, "tools/call", id));
                                            try {
                                                assertThat(slashPreGate.reached.await(5, TimeUnit.SECONDS))
                                                        .isTrue();
                                                originalPlugins
                                                        .pluginRuntimeStore()
                                                        .setGloballyEnabled(false, "test");
                                                awaitHttpPluginState(
                                                        () -> postDirectBody(
                                                                netty,
                                                                bearer,
                                                                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                                id),
                                                        preHttpCalls,
                                                        driver,
                                                        false,
                                                        202);
                                                int beforeRelease = calls.get();
                                                slashPreGate.resume.countDown();
                                                var response = pending.get(5, TimeUnit.SECONDS);
                                                assertThat(response.statusCode())
                                                        .as(response.body())
                                                        .isEqualTo(503);
                                                assertThat(calls).hasValue(beforeRelease);
                                            } finally {
                                                slashPreGate.resume.countDown();
                                            }
                                        }
                                        originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                        awaitHttpPluginState(
                                                () -> postDirectBody(
                                                        netty,
                                                        bearer,
                                                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                        id),
                                                preHttpCalls,
                                                driver,
                                                true,
                                                202);
                                        var slashPostGate = new Gate();
                                        httpPostGate.set(slashPostGate);
                                        try (var executor =
                                                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                            int before = calls.get();
                                            var pending =
                                                    executor.submit(() -> post(netty, alias, bearer, "tools/call", id));
                                            try {
                                                assertThat(slashPostGate.reached.await(5, TimeUnit.SECONDS))
                                                        .isTrue();
                                                assertThat(calls).hasValue(before + 2);
                                                originalPlugins
                                                        .pluginRuntimeStore()
                                                        .setGloballyEnabled(false, "test");
                                                awaitHttpPluginState(
                                                        () -> postDirectBody(
                                                                netty,
                                                                bearer,
                                                                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                                id),
                                                        preHttpCalls,
                                                        driver,
                                                        false,
                                                        202);
                                                int beforeRelease = calls.get();
                                                slashPostGate.resume.countDown();
                                                var response = pending.get(5, TimeUnit.SECONDS);
                                                var body = JSON.readTree(response.body());
                                                assertThat(response.statusCode())
                                                        .as(response.body())
                                                        .isEqualTo(200);
                                                assertThat(body.path("id").asInt())
                                                        .isEqualTo(1);
                                                assertThat(body.path("error")
                                                                .path("data")
                                                                .path("outcome")
                                                                .asText())
                                                        .as(response.body())
                                                        .isEqualTo("unknown");
                                                assertThat(body.path("error")
                                                                .path("data")
                                                                .path("retryable")
                                                                .asBoolean(true))
                                                        .isFalse();
                                                assertThat(calls).hasValue(beforeRelease);
                                            } finally {
                                                slashPostGate.resume.countDown();
                                            }
                                        }
                                        originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                        awaitHttpPluginState(
                                                () -> postDirectBody(
                                                        netty,
                                                        bearer,
                                                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                        id),
                                                preHttpCalls,
                                                driver,
                                                true,
                                                202);
                                    }
                                    // Invalid requests and notifications must not acquire a fabricated Tool ID
                                    // when a post-hook observes a generation change.
                                    for (String invalidBody : List.of(
                                            "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{}}}",
                                            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}")) {
                                        var invalidGate = new Gate();
                                        httpPostGate.set(invalidGate);
                                        int beforeInvalid = calls.get();
                                        try (var executor =
                                                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                            var pending = executor.submit(
                                                    () -> postDirectBody(netty, bearer, invalidBody, id));
                                            try {
                                                assertThat(invalidGate.reached.await(5, TimeUnit.SECONDS))
                                                        .isTrue();
                                                refresh = driver.refreshCommits.get();
                                                originalPlugins
                                                        .pluginRuntimeStore()
                                                        .setGloballyEnabled(false, "test");
                                                awaitRefreshes(driver, refresh + 2);
                                                awaitHttpPluginState(
                                                        () -> postDirectBody(
                                                                netty,
                                                                bearer,
                                                                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                                id),
                                                        preHttpCalls,
                                                        driver,
                                                        false,
                                                        202);
                                                invalidGate.resume.countDown();
                                                var invalid = pending.get(5, TimeUnit.SECONDS);
                                                assertThat(invalid.statusCode())
                                                        .as(invalid.body())
                                                        .isEqualTo(503);
                                                assertThat(JSON.readTree(invalid.body())
                                                                .has("id"))
                                                        .isFalse();
                                                assertThat(calls).hasValue(beforeInvalid);
                                            } finally {
                                                invalidGate.resume.countDown();
                                            }
                                        }
                                        refresh = driver.refreshCommits.get();
                                        originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                        awaitRefreshes(driver, refresh + 2);
                                        awaitHttpPluginState(
                                                () -> postDirectBody(
                                                        netty,
                                                        bearer,
                                                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}",
                                                        id),
                                                preHttpCalls,
                                                driver,
                                                true,
                                                202);
                                    }
                                    String escapedId = "quoted\" id\n\\unicode-雪";
                                    var callBody = JSON.createObjectNode()
                                            .put("jsonrpc", "2.0")
                                            .put("id", escapedId)
                                            .put("method", "tools/call");
                                    var callParams =
                                            callBody.putObject("params").put("name", "echo");
                                    callParams.putObject("arguments");
                                    callParams
                                            .putObject("_meta")
                                            .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                                            .putObject("io.modelcontextprotocol/clientCapabilities");
                                    var postGate = new Gate();
                                    httpPostGate.set(postGate);
                                    int beforePostDispatch = calls.get();
                                    try (var executor =
                                            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                        var pending = executor.submit(
                                                () -> postDirectBody(netty, bearer, callBody.toString(), id));
                                        try {
                                            assertThat(postGate.reached.await(5, TimeUnit.SECONDS))
                                                    .isTrue();
                                            assertThat(calls)
                                                    .as("Tool discovery and call were dispatched")
                                                    .hasValue(beforePostDispatch + 2);
                                            refresh = driver.refreshCommits.get();
                                            assertThat(core.store().deleteGateway(id))
                                                    .isTrue();
                                            awaitRefreshes(driver, refresh + 2);
                                            // Refresh commits span multiple snapshot domains. Observe this
                                            // Gateway's removal through the actual Direct snapshot route
                                            // before releasing the already-dispatched request.
                                            long observedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                                            boolean observedRemoval = false;
                                            while (System.nanoTime() < observedDeadline) {
                                                int beforeProbe = calls.get();
                                                driver.executions.set(0);
                                                driver.borrows.set(0);
                                                driver.measuring.set(true);
                                                try {
                                                    var probe = post(netty, "/mcp", bearer, "tools/list", id);
                                                    observedRemoval = JSON.readTree(probe.body())
                                                                            .path("error")
                                                                            .path("code")
                                                                            .asInt()
                                                                    == -32601
                                                            && calls.get() == beforeProbe
                                                            && driver.executions.get() == 0
                                                            && driver.borrows.get() == 0;
                                                } finally {
                                                    driver.measuring.set(false);
                                                }
                                                if (observedRemoval) break;
                                                Thread.sleep(25);
                                            }
                                            assertThat(observedRemoval)
                                                    .as("Direct snapshot observed Gateway removal")
                                                    .isTrue();
                                            int beforeRelease = calls.get();
                                            postGate.resume.countDown();
                                            var response = pending.get(5, TimeUnit.SECONDS);
                                            var body = JSON.readTree(response.body());
                                            assertThat(response.statusCode()).isEqualTo(200);
                                            assertThat(body.path("id").asText()).isEqualTo(escapedId);
                                            assertThat(body.path("error")
                                                            .path("code")
                                                            .asInt())
                                                    .isEqualTo(-32003);
                                            assertThat(body.path("error")
                                                            .path("data")
                                                            .path("retryable")
                                                            .asBoolean(true))
                                                    .isFalse();
                                            assertThat(body.path("error")
                                                            .path("data")
                                                            .path("outcome")
                                                            .asText())
                                                    .isEqualTo("unknown");
                                            assertThat(response.headers().firstValue("x-should-retry"))
                                                    .contains("false");
                                            assertThat(response.headers().firstValue("content-type"))
                                                    .contains("application/json; charset=utf-8");
                                            assertThat(calls).hasValue(beforeRelease);
                                        } finally {
                                            postGate.resume.countDown();
                                        }
                                    }
                                    continue;
                                }
                                proxy.disconnect();
                                try {
                                    Thread.sleep(5500);
                                    driver.executions.set(0);
                                    driver.borrows.set(0);
                                    driver.measuring.set(true);
                                    var duringOutage = post(netty, "/mcp", bearer, "tools/call", id);
                                    driver.measuring.set(false);
                                    assertThat(JSON.readTree(duringOutage.body())
                                                    .has("result"))
                                            .as(duringOutage.body())
                                            .isTrue();
                                    assertThat(driver.executions).hasValue(0);
                                    assertThat(driver.borrows).hasValue(0);
                                } finally {
                                    driver.measuring.set(false);
                                    proxy.reconnect();
                                }
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                boolean recovered = false;
                                while (System.nanoTime() < deadline) {
                                    try (var c = pool.getConnection()) {
                                        recovered = c.isValid(2);
                                        if (recovered) break;
                                    } catch (SQLException unavailable) {
                                        Thread.sleep(100);
                                    }
                                }
                                assertThat(recovered).isTrue();
                                assertThat(core.store().deleteGateway(id)).isTrue();
                                boolean revoked = false;
                                while (System.nanoTime() < deadline) {
                                    int before = calls.get();
                                    var response = post(netty, "/mcp", bearer, "tools/list", id);
                                    if (JSON.readTree(response.body())
                                                    .path("error")
                                                    .path("code")
                                                    .asInt()
                                            == -32601) {
                                        assertThat(calls).hasValue(before);
                                        revoked = true;
                                        break;
                                    }
                                    Thread.sleep(100);
                                }
                                assertThat(revoked)
                                        .as("Gateway deletion observed after recovery")
                                        .isTrue();
                                continue;
                            }
                            int beforeSpoof = calls.get();
                            var spoof = netty.post(
                                    "/mcp",
                                    bearer,
                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}",
                                    Map.of(
                                            "Accept",
                                            List.of("application/json, text/event-stream"),
                                            "Mcp-Protocol-Version",
                                            List.of("2026-07-28"),
                                            "Mcp-Method",
                                            List.of("tools/list"),
                                            "Mcp-Name",
                                            List.of("echo"),
                                            "X-Context-Forge-Gateway-Id",
                                            List.of(id)));
                            assertThat(spoof.statusCode()).isEqualTo(400);
                            assertThat(spoof.body()).contains("Mcp-Method header must match JSON-RPC method");
                            assertThat(calls).hasValue(beforeSpoof);
                            if (httpPlugin && flags == 0) {
                                int beforePre = preHttpCalls.get();
                                int beforePost = postHttpCalls.get();
                                int beforeHuman = calls.get();
                                driver.executions.set(0);
                                driver.measuring.set(true);
                                var human = post(netty, "/mcp", humanBearer, "tools/list", id);
                                driver.measuring.set(false);
                                assertThat(JSON.readTree(human.body())
                                                .path("result")
                                                .path("tools"))
                                        .as(human.body())
                                        .hasSize(1);
                                assertThat(driver.executions.get())
                                        .as("human API token still revalidates its owner and grants")
                                        .isPositive();
                                assertThat(preHttpCalls).hasValue(beforePre + 1);
                                assertThat(postHttpCalls).hasValue(beforePost + 1);
                                assertThat(calls).hasValue(beforeHuman + 1);
                            }
                            if (httpPlugin && flags == 3) {
                                int beforeMissing = calls.get();
                                var missing = post(netty, "/mcp", bearer, "tools/list", "missing-gateway");
                                assertThat(JSON.readTree(missing.body())
                                                .path("error")
                                                .path("code")
                                                .asInt())
                                        .as(missing.body())
                                        .isEqualTo(-32601);
                                assertThat(calls).hasValue(beforeMissing);

                                int beforeScoped = calls.get();
                                var scoped = post(netty, "/servers/missing/mcp", bearer, "tools/list", id);
                                assertThat(scoped.statusCode()).isBetween(400, 499);
                                assertThat(calls).hasValue(beforeScoped);

                                var listingBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\","
                                        + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}";
                                var directHeaders = Map.of(
                                        "Accept", List.of("application/json, text/event-stream"),
                                        "Mcp-Protocol-Version", List.of("2026-07-28"),
                                        "X-Context-Forge-Gateway-Id", List.of(id));
                                int beforeNoMethod = calls.get();
                                var noMethod = netty.post("/mcp", bearer, listingBody, directHeaders);
                                assertThat(noMethod.statusCode())
                                        .as(noMethod.body())
                                        .isEqualTo(400);
                                assertThat(noMethod.body()).contains("Mcp-Method header must match JSON-RPC method");
                                assertThat(calls).hasValue(beforeNoMethod);

                                var duplicateHeaders = new java.util.LinkedHashMap<>(directHeaders);
                                duplicateHeaders.put("Mcp-Method", List.of("tools/list", "tools/list"));
                                int beforeDuplicate = calls.get();
                                var duplicate = netty.post("/mcp", bearer, listingBody, duplicateHeaders);
                                assertThat(duplicate.statusCode()).isBetween(400, 499);
                                assertThat(calls).hasValue(beforeDuplicate);

                                var untrustedHeaders = new java.util.LinkedHashMap<>(directHeaders);
                                untrustedHeaders.put("Mcp-Method", List.of("tools/list"));
                                int beforeUntrusted = calls.get();
                                var untrusted =
                                        netty.post("/mcp", "invalid-external-token", listingBody, untrustedHeaders);
                                assertThat(untrusted.statusCode()).isEqualTo(401);
                                assertThat(calls).hasValue(beforeUntrusted);

                                var gate = new Gate();
                                httpPreGate.set(gate);
                                try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                    var stale = threads.submit(() -> post(netty, "/mcp", bearer, "tools/list", id));
                                    assertThat(gate.reached.await(5, TimeUnit.SECONDS))
                                            .isTrue();
                                    originalPlugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                                    boolean observedDisabled = false;
                                    while (System.nanoTime() < deadline) {
                                        int before = preHttpCalls.get();
                                        var probe = post(netty, "/mcp", bearer, "tools/list", id);
                                        if (probe.statusCode() == 200 && preHttpCalls.get() == before) {
                                            observedDisabled = true;
                                            break;
                                        }
                                        Thread.sleep(50);
                                    }
                                    assertThat(observedDisabled)
                                            .as("disabled HTTP policy became current")
                                            .isTrue();
                                    int beforeStaleDispatch = calls.get();
                                    gate.resume.countDown();
                                    assertThat(stale.get(5, TimeUnit.SECONDS).statusCode())
                                            .isEqualTo(503);
                                    assertThat(calls).hasValue(beforeStaleDispatch);
                                } finally {
                                    gate.resume.countDown();
                                }
                                originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                                boolean observedEnabled = false;
                                while (System.nanoTime() < deadline) {
                                    int before = preHttpCalls.get();
                                    var probe = post(netty, "/mcp", bearer, "tools/list", id);
                                    if (probe.statusCode() == 200 && preHttpCalls.get() > before) {
                                        observedEnabled = true;
                                        break;
                                    }
                                    Thread.sleep(50);
                                }
                                assertThat(observedEnabled)
                                        .as("enabled HTTP policy became current")
                                        .isTrue();

                                var postGate = new Gate();
                                httpPostGate.set(postGate);
                                int beforePostRequest = calls.get();
                                try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                    var stale = threads.submit(() -> post(netty, "/mcp", bearer, "tools/list", id));
                                    assertThat(postGate.reached.await(5, TimeUnit.SECONDS))
                                            .isTrue();
                                    assertThat(calls).hasValue(beforePostRequest + 1);
                                    originalPlugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                                    boolean observedDisabledAfterDispatch = false;
                                    while (System.nanoTime() < deadline) {
                                        int before = preHttpCalls.get();
                                        var probe = post(netty, "/mcp", bearer, "tools/list", id);
                                        if (probe.statusCode() == 200 && preHttpCalls.get() == before) {
                                            observedDisabledAfterDispatch = true;
                                            break;
                                        }
                                        Thread.sleep(50);
                                    }
                                    assertThat(observedDisabledAfterDispatch)
                                            .as("disabled HTTP policy became current after upstream response")
                                            .isTrue();
                                    int beforeRelease = calls.get();
                                    postGate.resume.countDown();
                                    var response = stale.get(5, TimeUnit.SECONDS);
                                    assertThat(response.statusCode()).isEqualTo(503);
                                    assertThat(response.headers().firstValue("x-direct-http-hook"))
                                            .isEmpty();
                                    assertThat(calls).hasValue(beforeRelease);
                                } finally {
                                    postGate.resume.countDown();
                                }
                                originalPlugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                                observedEnabled = false;
                                while (System.nanoTime() < deadline) {
                                    int before = preHttpCalls.get();
                                    var probe = post(netty, "/mcp", bearer, "tools/list", id);
                                    if (probe.statusCode() == 200 && preHttpCalls.get() > before) {
                                        observedEnabled = true;
                                        break;
                                    }
                                    Thread.sleep(50);
                                }
                                assertThat(observedEnabled)
                                        .as("HTTP policy restored after post-hook test")
                                        .isTrue();
                            }
                            if (flags != 0) {
                                driver.executions.set(0);
                                driver.measuring.set(true);
                                var humanList = post(netty, "/mcp", humanBearer, "tools/list", id);
                                driver.measuring.set(false);
                                assertThat(JSON.readTree(humanList.body())
                                                .path("result")
                                                .path("tools"))
                                        .as(humanList.body())
                                        .hasSize(1);
                                assertThat(driver.executions.get())
                                        .as("human API token uses durable authorization")
                                        .isPositive();
                                if (flags == 3) {
                                    driver.pauseRefresh.set(true);
                                    assertThat(driver.refreshReached.await(5, TimeUnit.SECONDS))
                                            .isTrue();
                                }
                                try {
                                    if (flags == 3) {
                                        try (var c = pool.getConnection();
                                                var update = c.prepareStatement(
                                                        "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                            update.setBoolean(1, false);
                                            update.setString(2, user.id());
                                            assertThat(update.executeUpdate()).isOne();
                                        }
                                        int beforeDisabled = calls.get();
                                        assertThat(post(netty, "/mcp", humanBearer, "tools/list", id)
                                                        .statusCode())
                                                .isEqualTo(401);
                                        assertThat(calls).hasValue(beforeDisabled);
                                        try (var c = pool.getConnection();
                                                var update = c.prepareStatement(
                                                        "UPDATE clever_user SET enabled=? WHERE id=?")) {
                                            update.setBoolean(1, true);
                                            update.setString(2, user.id());
                                            assertThat(update.executeUpdate()).isOne();
                                        }
                                    }
                                    assertThat(identity.tokenStore().revoke(token.jti(), user.id(), false, now + 1))
                                            .isTrue();
                                    int beforeHumanRevoked = calls.get();
                                    assertThat(post(netty, "/mcp", humanBearer, "tools/list", id)
                                                    .statusCode())
                                            .isEqualTo(401);
                                    assertThat(calls).hasValue(beforeHumanRevoked);
                                } finally {
                                    if (flags == 3) {
                                        driver.pauseRefresh.set(false);
                                        driver.resumeRefresh.countDown();
                                    }
                                }
                            }
                            if (flags == 3) {
                                assertThat(JSON.readTree(post(netty, "/mcp", outageBearer, "tools/list", id)
                                                        .body())
                                                .path("result")
                                                .path("tools"))
                                        .hasSize(1);
                                proxy.disconnect();
                                try {
                                    Thread.sleep(5500);
                                    int beforeUnavailableHuman = calls.get();
                                    assertThat(post(netty, "/mcp", outageBearer, "tools/list", id)
                                                    .statusCode())
                                            .as("valid human API token fails closed when the database is unavailable")
                                            .isEqualTo(503);
                                    assertThat(calls).hasValue(beforeUnavailableHuman);
                                    driver.executions.set(0);
                                    driver.borrows.set(0);
                                    int preBeforeOutage = preHttpCalls.get();
                                    int postBeforeOutage = postHttpCalls.get();
                                    driver.measuring.set(true);
                                    var outage = post(netty, "/mcp", bearer, "tools/list", id);
                                    driver.measuring.set(false);
                                    assertThat(JSON.readTree(outage.body())
                                                    .path("result")
                                                    .path("tools"))
                                            .as(outage.body())
                                            .hasSize(1);
                                    assertThat(driver.executions).hasValue(0);
                                    assertThat(driver.borrows).hasValue(0);
                                    if (httpPlugin) {
                                        assertThat(preHttpCalls).hasValue(preBeforeOutage + 1);
                                        assertThat(postHttpCalls).hasValue(postBeforeOutage + 1);
                                        assertThat(outage.headers().firstValue("x-direct-http-hook"))
                                                .contains("active");
                                    }
                                } finally {
                                    driver.measuring.set(false);
                                    proxy.reconnect();
                                }
                                // A stale-but-valid snapshot can answer before the pool reconnects.
                                // Verify a real new database connection before testing durable revocation.
                                long poolDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                boolean databaseRecovered = false;
                                while (System.nanoTime() < poolDeadline) {
                                    try (var recoveredConnection = pool.getConnection()) {
                                        databaseRecovered = recoveredConnection.isValid(2);
                                        if (databaseRecovered) break;
                                    } catch (SQLException unavailable) {
                                        Thread.sleep(100);
                                    }
                                }
                                assertThat(databaseRecovered)
                                        .as("database connection after reconnect")
                                        .isTrue();
                                // A successful refresh of another snapshot is not proof that this
                                // production snapshot recovered. Require the same direct listing to
                                // succeed again before testing revocation.
                                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                java.net.http.HttpResponse<String> recovered;
                                do {
                                    recovered = post(netty, "/mcp", bearer, "tools/list", id);
                                    if (recovered.statusCode() == 200
                                            && JSON.readTree(recovered.body()).has("result")) break;
                                    assertThat(recovered.statusCode())
                                            .as(recovered.body())
                                            .isEqualTo(503);
                                    Thread.sleep(100);
                                } while (System.nanoTime() < deadline);
                                assertThat(JSON.readTree(recovered.body())
                                                .path("result")
                                                .path("tools"))
                                        .as("direct listing recovers: %s", recovered.body())
                                        .hasSize(1);
                                if (httpPlugin) {
                                    assertThat(core.store().deleteGateway(id)).isTrue();
                                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                    boolean deletionObserved = false;
                                    while (System.nanoTime() < deadline) {
                                        int beforeDeleted = calls.get();
                                        var deleted = post(netty, "/mcp", bearer, "tools/list", id);
                                        if (JSON.readTree(deleted.body())
                                                        .path("error")
                                                        .path("code")
                                                        .asInt()
                                                == -32601) {
                                            assertThat(calls).hasValue(beforeDeleted);
                                            deletionObserved = true;
                                            break;
                                        }
                                        Thread.sleep(100);
                                    }
                                    assertThat(deletionObserved)
                                            .as("deleted direct gateway becomes unavailable after refresh")
                                            .isTrue();
                                    int beforeDeletedRetry = calls.get();
                                    var deletedRetry = post(netty, "/mcp", bearer, "tools/list", id);
                                    assertThat(JSON.readTree(deletedRetry.body())
                                                    .path("error")
                                                    .path("code")
                                                    .asInt())
                                            .isEqualTo(-32601);
                                    assertThat(calls).hasValue(beforeDeletedRetry);
                                }
                                identity.sessions().revokeActive(identity.jwt().verify(session.token()));
                                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                                java.net.http.HttpResponse<String> revoked;
                                do {
                                    int beforeRevoked = calls.get();
                                    revoked = post(netty, "/mcp", bearer, "tools/list", id);
                                    if (revoked.statusCode() == 401) {
                                        assertThat(calls).hasValue(beforeRevoked);
                                        break;
                                    }
                                    assertThat(revoked.statusCode())
                                            .as(revoked.body())
                                            .isIn(200, 503);
                                    Thread.sleep(100);
                                } while (System.nanoTime() < deadline);
                                assertThat(revoked.statusCode())
                                        .as("session revocation after snapshot recovery")
                                        .isEqualTo(401);
                            }
                        }
                    } finally {
                        upstream.stop(0);
                    }
                }
            } finally {
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    @Test
    void productionRoutesUseSnapshotsAndFailClosedUntilRefreshRecovers() throws Exception {
        String rawUrl = "jdbc:h2:mem:application-routes-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var driver = new ProbeDriver(rawUrl);
        DriverManager.registerDriver(driver);
        var upstreamCalls = new AtomicInteger();
        var staticCredentialSeen = new java.util.concurrent.atomic.AtomicReference<String>();
        var staticApiKeySeen = new java.util.concurrent.atomic.AtomicReference<String>();
        var pauseUpstream = new AtomicBoolean();
        var upstreamReached = new CountDownLatch(1);
        var resumeUpstream = new CountDownLatch(1);
        var directDiscoveryGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (authorization != null) staticCredentialSeen.set(authorization);
                String apiKey = exchange.getRequestHeaders().getFirst("X-API-Key");
                if (apiKey != null) staticApiKeySeen.set(apiKey);
                var request = JSON.readTree(exchange.getRequestBody());
                var response = JSON.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                var result = response.putObject("result").put("resultType", "complete");
                if ("tools/list".equals(request.path("method").asText())) {
                    result.put("ttlMs", 0).put("cacheScope", "private");
                    result.putArray("tools")
                            .addObject()
                            .put("name", "echo")
                            .putObject("inputSchema")
                            .put("type", "object");
                    Gate gate = directDiscoveryGate.getAndSet(null);
                    if (gate != null) {
                        gate.reached.countDown();
                        try {
                            if (!gate.resume.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("direct discovery gate timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new java.io.IOException(interrupted);
                        }
                    }
                } else {
                    result.putArray("content").addObject().put("type", "text").put("text", "sensitive-probe-result");
                }
                if (pauseUpstream.compareAndSet(true, false)) {
                    upstreamReached.countDown();
                    try {
                        if (!resumeUpstream.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("upstream gate timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                    result.put("isError", true);
                }
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try (var lifecycle = new ApplicationLifecycle()) {
            CleverConfig config = config("jdbc:clever-probe:" + rawUrl);
            var core = ApplicationComponents.openCore(lifecycle, config);
            var dataSource = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                    .primary()
                    .unwrap(com.zaxxer.hikari.HikariDataSource.class);
            dataSource.setMetricsTrackerFactory((pool, stats) -> new com.zaxxer.hikari.metrics.IMetricsTracker() {
                @Override
                public void recordConnectionAcquiredNanos(long elapsed) {
                    if (driver.measuring.get()
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                            && !isAuditWorker()
                            && !Thread.currentThread().getName().equals("clever-llm-price-snapshot")) {
                        driver.borrows.incrementAndGet();
                    }
                }
            });
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var user = identity.identities().createUser("route-probe", null, null, "hash", true, List.of());
            long now = Instant.now().getEpochSecond();
            String session = identity.sessions()
                    .issue(identity.jwt(), user.id(), null, user.version(), now, now + 3600)
                    .token();
            var apiRecord = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    "bootstrap",
                    "probe",
                    Set.of("tools.read", "tools.execute", "servers.use", "resources.read", "prompts.read"),
                    Set.of(),
                    true,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(apiRecord);
            String api = identity.jwt().issueApiToken(apiRecord);
            var humanApiRecord = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    user.id(),
                    "human-probe",
                    Set.of("tools.read"),
                    Set.of(),
                    false,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(humanApiRecord);
            String humanApi = identity.jwt().issueApiToken(humanApiRecord);
            String url = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp";
            var record = new GatewayRecord(
                    "route-g",
                    "route-gateway",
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
                    "route-t",
                    "route-g",
                    "echo",
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    true,
                    Visibility.PUBLIC,
                    "policy-team",
                    null,
                    1L,
                    1L,
                    3L);
            core.store().createGateway(record);
            core.store()
                    .createGateway(new GatewayRecord(
                            "direct-g",
                            "direct-gateway",
                            url,
                            "streamable-http",
                            "open",
                            null,
                            true,
                            Visibility.PUBLIC,
                            "direct-team",
                            null,
                            Map.of(),
                            List.of(),
                            1L,
                            1L,
                            1L,
                            0,
                            0,
                            0,
                            icu.funkye.clever.registry.GatewayMode.DIRECT_PROXY));
            core.store()
                    .createGateway(new GatewayRecord(
                            "direct-static",
                            "direct-static",
                            url,
                            "streamable-http",
                            "static-bearer",
                            null,
                            true,
                            Visibility.PUBLIC,
                            "direct-team",
                            null,
                            Map.of("Authorization", "Bearer first-token"),
                            List.of(),
                            1L,
                            1L,
                            1L,
                            0,
                            0,
                            0,
                            icu.funkye.clever.registry.GatewayMode.DIRECT_PROXY));
            core.store()
                    .createGateway(new GatewayRecord(
                            "direct-key",
                            "direct-key",
                            url,
                            "streamable-http",
                            "static-api-key",
                            null,
                            true,
                            Visibility.PUBLIC,
                            "direct-team",
                            null,
                            Map.of("X-API-Key", "test-api-key"),
                            List.of(),
                            1L,
                            1L,
                            1L,
                            0,
                            0,
                            0,
                            icu.funkye.clever.registry.GatewayMode.DIRECT_PROXY));
            var resource = new icu.funkye.clever.registry.ResourceRecord(
                    "route-r",
                    record.id(),
                    "test://route",
                    "route",
                    null,
                    "text/plain",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    1L);
            var prompt = new icu.funkye.clever.registry.PromptRecord(
                    "route-p",
                    record.id(),
                    "route-prompt",
                    null,
                    JSON.createArrayNode(),
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1L,
                    1L,
                    1L);
            core.store().replaceSnapshot(record.id(), List.of(tool), List.of(resource), List.of(prompt));
            core.serverStore()
                    .create(new ServerRecord(
                            "route-s",
                            "server",
                            null,
                            null,
                            List.of(),
                            true,
                            Visibility.PUBLIC,
                            "server-team",
                            null,
                            Set.of(tool.id()),
                            Set.of(resource.id()),
                            Set.of(prompt.id()),
                            1L,
                            1L,
                            1L));
            // Guard against a broken probe making the subsequent zero-SQL assertion vacuous.
            driver.measuring.set(true);
            assertThat(core.store().getGateway(record.id())).isPresent();
            driver.measuring.set(false);
            assertThat(driver.executions.get()).isPositive();
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var preRequestGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
            var denyToolList = new AtomicBoolean();
            var postToolGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
            var retryToolGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
            var boundToolPostCalls = new AtomicInteger();
            var boundToolTeam = new java.util.concurrent.atomic.AtomicReference<String>();
            var gatePlugin = new icu.funkye.clever.plugins.CleverPlugin() {
                @Override
                public String name() {
                    return "snapshot-generation-test-gate";
                }

                @Override
                public Set<icu.funkye.clever.plugins.PluginHook> hooks() {
                    return Set.of(
                            icu.funkye.clever.plugins.PluginHook.MCP_PRE_REQUEST,
                            icu.funkye.clever.plugins.PluginHook.TOOL_POST_INVOKE);
                }

                @Override
                public icu.funkye.clever.plugins.PluginDecision onMcpPreRequest(
                        icu.funkye.clever.plugins.McpPreRequestContext context) {
                    if (denyToolList.get() && context.method().equals("tools/list"))
                        return icu.funkye.clever.plugins.PluginDecision.deny("list blocked by test policy");
                    Gate gate = preRequestGate.getAndSet(null);
                    if (gate != null) {
                        gate.reached.countDown();
                        try {
                            if (!gate.resume.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("pre-request gate timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    return icu.funkye.clever.plugins.PluginDecision.allow(null);
                }

                @Override
                public icu.funkye.clever.plugins.PluginDecision onToolPostInvoke(
                        icu.funkye.clever.plugins.ToolPostInvokeContext context) {
                    Gate gate = postToolGate.getAndSet(null);
                    if (gate != null) {
                        gate.reached.countDown();
                        try {
                            if (!gate.resume.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("post-tool gate timeout");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    return icu.funkye.clever.plugins.PluginDecision.allow(context.result());
                }

                @Override
                public icu.funkye.clever.plugins.PluginDecision onToolPostInvoke(
                        icu.funkye.clever.plugins.ToolPostInvokeContext context,
                        tools.jackson.databind.JsonNode config) {
                    boundToolTeam.set(context.activeTeamId());
                    boundToolPostCalls.incrementAndGet();
                    return onToolPostInvoke(context);
                }

                @Override
                public icu.funkye.clever.plugins.ToolRetryDirective onToolRetry(
                        icu.funkye.clever.plugins.ToolPostInvokeContext context,
                        int attempt,
                        tools.jackson.databind.JsonNode config) {
                    Gate gate = retryToolGate.getAndSet(null);
                    if (gate == null) return icu.funkye.clever.plugins.ToolRetryDirective.none();
                    gate.reached.countDown();
                    try {
                        if (!gate.resume.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("retry gate timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    return icu.funkye.clever.plugins.ToolRetryDirective.retryAfter(0);
                }
            };
            var gatedRegistry = icu.funkye.clever.plugins.PluginRegistry.discoverFromSystem(
                    List.of(gatePlugin), plugins.pluginRuntimeStore());
            try (var gatedPipeline = new icu.funkye.clever.plugins.PluginPipeline(
                    gatedRegistry,
                    new icu.funkye.clever.plugins.PluginExecutionSettings(java.time.Duration.ofSeconds(15)),
                    plugins.toolPluginBindings(),
                    plugins.a2aPluginBindings())) {
                plugins = new ApplicationComponents.Plugins(
                        plugins.pluginRuntimeStore(),
                        gatedRegistry,
                        plugins.toolPluginBindings(),
                        plugins.a2aPluginBindings(),
                        gatedPipeline,
                        plugins.mcpAppsPolicy(),
                        plugins.appBridgeCleanup(),
                        plugins.appBridgeSessionService());
                driver.pauseRefresh.set(true);
                var routes = liveDelegationRoutes(
                        core,
                        identity,
                        gateway,
                        plugins,
                        lifecycle,
                        new icu.funkye.clever.mcp.DirectProxySettings(true));
                assertThat(driver.refreshReached.await(5, TimeUnit.SECONDS)).isTrue();
                try (var netty = new NettyHttp1TestServer(routes.router())) {
                    assertThat(post(netty, session, "tools/list").statusCode()).isEqualTo(503);
                    int beforeDirectUnavailable = upstreamCalls.get();
                    assertThat(post(netty, "/mcp", session, "tools/list", "direct-g")
                                    .statusCode())
                            .as("direct listing must fail closed before the first snapshot loads")
                            .isEqualTo(503);
                    assertThat(upstreamCalls).hasValue(beforeDirectUnavailable);
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        assertThat(cancelNotification(netty, path, session, false)
                                        .statusCode())
                                .isEqualTo(503);
                    }
                    driver.resumeRefresh.countDown();
                    driver.pauseRefresh.set(false);
                    awaitStatus(netty, session, 200, 8);
                    awaitListStatus(netty, session, "resources/list", 200, 8);
                    int beforeHumanFailure = upstreamCalls.get();
                    driver.liveTokenReadsBeforeFailure.set(1);
                    var deniedHuman = post(netty, humanApi, "tools/list");
                    driver.liveTokenReadsBeforeFailure.set(-1);
                    assertThat(deniedHuman.statusCode()).as(deniedHuman.body()).isEqualTo(503);
                    assertThat(upstreamCalls).hasValue(beforeHumanFailure);
                    String forgedSession = session.substring(0, session.lastIndexOf('.') + 1) + "AA";
                    int beforeForgedDirect = upstreamCalls.get();
                    assertThat(post(netty, "/mcp", forgedSession, "tools/list", "direct-g")
                                    .statusCode())
                            .as("direct listing rejects a forged local credential")
                            .isEqualTo(401);
                    assertThat(upstreamCalls).hasValue(beforeForgedDirect);
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        driver.executions.set(0);
                        driver.commits.set(0);
                        driver.borrows.set(0);
                        int callsBefore = upstreamCalls.get();
                        driver.measuring.set(true);
                        var rejected = post(netty, path, forgedSession, "tools/list");
                        driver.measuring.set(false);
                        assertThat(rejected.statusCode()).isEqualTo(401);
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.commits).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                        assertThat(upstreamCalls).hasValue(callsBefore);
                    }
                    int callsBeforeDirectTests = upstreamCalls.get();
                    for (String credential : List.of(session, api)) {
                        for (String method : List.of("tools/list", "tools/call")) {
                            driver.executions.set(0);
                            driver.commits.set(0);
                            driver.borrows.set(0);
                            int before = upstreamCalls.get();
                            driver.measuring.set(true);
                            var response = post(netty, "/mcp", credential, method, "direct-g");
                            driver.measuring.set(false);
                            assertThat(response.statusCode())
                                    .as(response.body())
                                    .isEqualTo(200);
                            assertThat(JSON.readTree(response.body()).has("error"))
                                    .as(response.body())
                                    .isFalse();
                            assertThat(upstreamCalls).hasValue(before + (method.equals("tools/call") ? 2 : 1));
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.commits).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                        }
                    }
                    int callsBeforeStatic = upstreamCalls.get();
                    for (String method : List.of("tools/list", "tools/call")) {
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        staticCredentialSeen.set(null);
                        driver.measuring.set(true);
                        var response = post(netty, "/mcp", session, method, "direct-static");
                        driver.measuring.set(false);
                        assertThat(JSON.readTree(response.body()).has("result"))
                                .as(response.body())
                                .isTrue();
                        assertThat(staticCredentialSeen.get()).isEqualTo("Bearer first-token");
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    }
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var keyCall = post(netty, "/mcp", session, "tools/call", "direct-key");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(keyCall.body()).has("result"))
                            .as(keyCall.body())
                            .isTrue();
                    assertThat(staticApiKeySeen.get()).isEqualTo("test-api-key");
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    var staticGate = new Gate();
                    directDiscoveryGate.set(staticGate);
                    int callsBeforeRotation = upstreamCalls.get();
                    var beforeRotation = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/mcp", session, "tools/call", "direct-static");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(staticGate.reached.await(10, TimeUnit.SECONDS)).isTrue();
                    int staticRefresh = driver.refreshCommits.get();
                    var oldStatic = core.store().getGateway("direct-static").orElseThrow();
                    core.store().updateGateway(withStaticBearer(oldStatic, "Bearer rotated-token"));
                    try {
                        awaitRefreshes(driver, staticRefresh + 2);
                    } finally {
                        staticGate.resume.countDown();
                    }
                    var staleStatic = beforeRotation.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(staleStatic.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(staleStatic.body())
                            .isEqualTo(-32003);
                    assertThat(upstreamCalls)
                            .as("no stale credential Tool dispatch")
                            .hasValue(callsBeforeRotation + 1);
                    staticCredentialSeen.set(null);
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var freshStatic = post(netty, "/mcp", session, "tools/call", "direct-static");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(freshStatic.body()).has("result"))
                            .as(freshStatic.body())
                            .isTrue();
                    assertThat(staticCredentialSeen.get()).isEqualTo("Bearer rotated-token");
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    upstreamCalls.set(callsBeforeStatic);
                    if (gateway.dataPlaneAudit().enabled()) {
                        long auditDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (driver.auditExecutions.get() == 0 && System.nanoTime() < auditDeadline) Thread.sleep(10);
                        assertThat(driver.auditExecutions.get())
                                .as("audit worker executes SQL in background")
                                .isPositive();
                    }
                    // A configured policy must keep both production snapshot routes off JDBC.
                    var governanceStore =
                            core.stores().require(icu.funkye.clever.governance.GatewayGovernanceStore.class);
                    for (String id : List.of("route-g", "direct-g")) {
                        governanceStore.saveCircuitBreakerPolicy(
                                new icu.funkye.clever.governance.GatewayGovernanceStore.CircuitBreakerPolicy(
                                        id, true, 3, 1, 30, 1, 0, 0),
                                null);
                    }
                    governanceStore.saveHeaderPolicy(
                            new icu.funkye.clever.governance.GatewayGovernanceStore.HeaderPolicy(
                                    "direct-g", Set.of("x-probe"), Set.of(), 0, 0),
                            null);
                    awaitToolPublicationAfterWrite(driver);
                    long governanceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        try {
                            var view = gateway.upstream().governanceService().localView("direct-g");
                            if (view.circuits().size() == 2 && view.headers().size() == 1) break;
                        } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException ignored) {
                            // Background publication may still be in progress.
                        }
                        if (System.nanoTime() >= governanceDeadline)
                            throw new AssertionError("governance did not refresh");
                        Thread.sleep(20);
                    }
                    for (boolean direct : List.of(true, false)) {
                        int beforePolicyCalls = upstreamCalls.get();
                        driver.executions.set(0);
                        driver.commits.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var response = direct
                                ? post(netty, "/mcp", session, "tools/call", "direct-g")
                                : post(netty, "/servers/route-s/mcp", session, "tools/call");
                        driver.measuring.set(false);
                        assertThat(response.statusCode())
                                .as("%s policy call returned %s", direct ? "direct" : "virtual", response.body())
                                .isEqualTo(200);
                        var envelope = JSON.readTree(response.body());
                        assertThat(envelope.has("error")).as(response.body()).isFalse();
                        var toolResult = envelope.path("result");
                        assertThat(toolResult.path("isError").asBoolean(false)).isFalse();
                        assertThat(toolResult.at("/content/0/text").asText()).isEqualTo("sensitive-probe-result");
                        assertThat(upstreamCalls).hasValue(beforePolicyCalls + (direct ? 2 : 1));
                        assertThat(driver.executions).hasValue(0);
                        assertThat(driver.commits).hasValue(0);
                        assertThat(driver.borrows).hasValue(0);
                    }
                    var localGovernance = gateway.upstream().governanceService();
                    for (int failure = 0; failure < 3; failure++) {
                        localGovernance
                                .localAdmission(localGovernance.localView("direct-g"), "direct-g")
                                .complete(true, false, System.currentTimeMillis());
                    }
                    var status = netty.get("/v1/gateway-policies/direct-g/circuit-breaker/status", session);
                    assertThat(status.statusCode()).as(status.body()).isEqualTo(200);
                    assertThat(JSON.readTree(status.body()).path("scope").asText())
                            .isEqualTo("replica");
                    assertThat(JSON.readTree(status.body()).path("state").asText())
                            .isEqualTo("open");
                    var reset = netty.post("/v1/gateway-policies/direct-g/circuit-breaker/reset", session, "{}");
                    assertThat(reset.statusCode()).as(reset.body()).isEqualTo(200);
                    assertThat(JSON.readTree(reset.body()).path("scope").asText())
                            .isEqualTo("replica");
                    assertThat(JSON.readTree(reset.body()).path("state").asText())
                            .isEqualTo("closed");
                    governanceStore.deleteHeaderPolicy(
                            "direct-g",
                            governanceStore
                                    .headerPolicy("direct-g")
                                    .orElseThrow()
                                    .version());
                    governanceStore.deleteCircuitBreakerPolicy(
                            "route-g",
                            governanceStore
                                    .circuitBreakerPolicy("route-g")
                                    .orElseThrow()
                                    .version());
                    governanceStore.deleteCircuitBreakerPolicy(
                            "direct-g",
                            governanceStore
                                    .circuitBreakerPolicy("direct-g")
                                    .orElseThrow()
                                    .version());
                    awaitToolPublicationAfterWrite(driver);
                    governanceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (true) {
                        try {
                            var view = gateway.upstream().governanceService().localView("direct-g");
                            if (view.circuits().isEmpty() && view.headers().isEmpty()) break;
                        } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException ignored) {
                            // Background publication may still be in progress.
                        }
                        if (System.nanoTime() >= governanceDeadline)
                            throw new AssertionError("governance did not clear");
                        Thread.sleep(20);
                    }
                    Gate directGate = new Gate();
                    directDiscoveryGate.set(directGate);
                    int directCallsBefore = upstreamCalls.get();
                    driver.executions.set(0);
                    driver.commits.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var directCall = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/mcp", session, "tools/call", "direct-g");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(directGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int directRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_gateway SET enabled=FALSE WHERE id=?")) {
                        update.setString(1, "direct-g");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    try {
                        awaitRefreshes(driver, directRefresh + 2);
                    } finally {
                        directGate.resume.countDown();
                    }
                    var directRejected = directCall.get(10, TimeUnit.SECONDS);
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(directRejected.body()).has("error"))
                            .as(directRejected.body())
                            .isTrue();
                    assertThat(upstreamCalls)
                            .as("no tool invocation after revocation")
                            .hasValue(directCallsBefore + 1);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.commits).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    directRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_gateway SET enabled=TRUE WHERE id=?")) {
                        update.setString(1, "direct-g");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, directRefresh + 2);
                    upstreamCalls.set(callsBeforeDirectTests);
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        for (String credential : List.of(session, api)) {
                            driver.executions.set(0);
                            driver.commits.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            for (boolean methodHeader : List.of(true, false)) {
                                var cancelled = cancelNotification(netty, path, credential, methodHeader);
                                assertThat(cancelled.statusCode()).isEqualTo(202);
                                assertThat(driver.executions).hasValue(0);
                                assertThat(driver.commits).hasValue(0);
                                assertThat(driver.borrows).hasValue(0);
                            }
                            driver.measuring.set(false);
                        }
                    }
                    Gate cancelGate = new Gate();
                    preRequestGate.set(cancelGate);
                    var cancellation = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return cancelNotification(netty, "/servers/route-s/mcp", session);
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(cancelGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int cancelRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_server SET enabled=FALSE WHERE id=?")) {
                        update.setString(1, "route-s");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, cancelRefresh + 2);
                    awaitDisabledServer(netty, session);
                    cancelGate.resume.countDown();
                    assertThat(cancellation.get(10, TimeUnit.SECONDS).statusCode())
                            .isEqualTo(503);
                    cancelRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_server SET enabled=TRUE WHERE id=?")) {
                        update.setString(1, "route-s");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, cancelRefresh + 2);
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        for (String credential : List.of(session, api)) {
                            driver.executions.set(0);
                            driver.commits.set(0);
                            driver.borrows.set(0);
                            driver.measuring.set(true);
                            var discovery = post(netty, path, credential, "server/discover");
                            driver.measuring.set(false);
                            assertThat(discovery.statusCode())
                                    .as(discovery.body())
                                    .isEqualTo(200);
                            assertThat(JSON.readTree(discovery.body())
                                            .path("result")
                                            .path("supportedVersions")
                                            .isArray())
                                    .isTrue();
                            assertThat(driver.executions).hasValue(0);
                            assertThat(driver.commits).hasValue(0);
                            assertThat(driver.borrows).hasValue(0);
                        }
                    }
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        for (String credential : List.of(session, api)) {
                            for (String method :
                                    List.of("resources/list", "resources/templates/list", "prompts/list")) {
                                driver.executions.set(0);
                                driver.commits.set(0);
                                driver.borrows.set(0);
                                driver.measuring.set(true);
                                var response = post(netty, path, credential, method);
                                driver.measuring.set(false);
                                assertThat(response.statusCode())
                                        .as(response.body())
                                        .isEqualTo(200);
                                assertThat(JSON.readTree(response.body()).has("result"))
                                        .as(response.body())
                                        .isTrue();
                                if (method.equals("resources/templates/list")) {
                                    assertThat(JSON.readTree(response.body())
                                                    .path("result")
                                                    .path("resourceTemplates")
                                                    .isArray())
                                            .isTrue();
                                    assertThat(JSON.readTree(response.body())
                                                    .path("result")
                                                    .path("resourceTemplates")
                                                    .isEmpty())
                                            .isTrue();
                                } else {
                                    assertThat(response.body())
                                            .contains(
                                                    method.equals("resources/list") ? "test://route" : "route-prompt");
                                }
                                assertThat(driver.executions).hasValue(0);
                                assertThat(driver.commits).hasValue(0);
                                assertThat(driver.borrows).hasValue(0);
                            }
                        }
                    }
                    // A failed resource-only loader must not expire the independent Tool generation.
                    driver.failResourceRefresh.set(true);
                    awaitListStatus(netty, session, "resources/list", 503, 9);
                    assertThat(post(netty, session, "resources/templates/list").statusCode())
                            .isEqualTo(503);
                    assertThat(post(netty, session, "tools/list").statusCode()).isEqualTo(200);
                    driver.failResourceRefresh.set(false);
                    awaitListStatus(netty, session, "resources/list", 200, 8);
                    driver.failToolRefresh.set(true);
                    awaitStatus(netty, session, 503, 9);
                    assertThat(post(netty, session, "server/discover").statusCode())
                            .isEqualTo(503);
                    assertThat(post(netty, session, "resources/list").statusCode())
                            .isEqualTo(200);
                    driver.failToolRefresh.set(false);
                    awaitStatus(netty, session, 200, 8);
                    awaitGatewayPolicy(gateway, record.id());
                    // Gate inside MCP_PRE_REQUEST: the handler has already captured the exact
                    // production snapshot, while RegistryMcpGatewayService has not yet read it.
                    Gate unchangedGate = new Gate();
                    preRequestGate.set(unchangedGate);
                    int priorCalls = upstreamCalls.get();
                    var unchanged = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(unchangedGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int unchangedRefresh = driver.refreshCommits.get();
                    awaitRefreshes(driver, unchangedRefresh + 2);
                    unchangedGate.resume.countDown();
                    var unchangedResponse = unchanged.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(unchangedResponse.body()).has("result"))
                            .as(unchangedResponse.body())
                            .isTrue();
                    assertThat(upstreamCalls).hasValue(priorCalls + 1);

                    // A legacy writer can change only the persisted lookup hash without
                    // bumping the Tool version. The old request must not dispatch.
                    Gate hashGate = new Gate();
                    preRequestGate.set(hashGate);
                    priorCalls = upstreamCalls.get();
                    var staleHash = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(hashGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int hashRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_tool SET name_hash=? WHERE id=?")) {
                        update.setString(1, icu.funkye.clever.persistence.StableKeyHash.sha256("wrong-echo"));
                        update.setString(2, tool.id());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, hashRefresh + 2);
                    hashGate.resume.countDown();
                    var staleHashResponse = staleHash.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(staleHashResponse.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(staleHashResponse.body())
                            .isEqualTo(-32003);
                    assertThat(JSON.readTree(staleHashResponse.body())
                                    .path("error")
                                    .path("data")
                                    .has("dispatched"))
                            .as("pre-dispatch rejection must not claim a dispatch")
                            .isFalse();
                    assertThat(upstreamCalls)
                            .as("no dispatch after Tool hash changed")
                            .hasValue(priorCalls);
                    hashRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_tool SET name_hash=? WHERE id=?")) {
                        update.setString(1, icu.funkye.clever.persistence.StableKeyHash.sha256("echo"));
                        update.setString(2, tool.id());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, hashRefresh + 2);

                    // Changing a mutable Tool field without a version bump must still fence the old call.
                    Gate schemaGate = new Gate();
                    preRequestGate.set(schemaGate);
                    priorCalls = upstreamCalls.get();
                    var staleSchema = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(schemaGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int schemaRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_tool SET input_schema=? WHERE id=?")) {
                        update.setString(1, "{\"type\":\"object\",\"additionalProperties\":false}");
                        update.setString(2, tool.id());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, schemaRefresh + 2);
                    schemaGate.resume.countDown();
                    var staleSchemaResponse = staleSchema.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(staleSchemaResponse.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(staleSchemaResponse.body())
                            .isEqualTo(-32003);
                    assertThat(upstreamCalls)
                            .as("no dispatch after unversioned schema change")
                            .hasValue(priorCalls);
                    schemaRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_tool SET input_schema=? WHERE id=?")) {
                        update.setString(1, tool.inputSchema().toString());
                        update.setString(2, tool.id());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, schemaRefresh + 2);

                    Gate changedGate = new Gate();
                    preRequestGate.set(changedGate);
                    priorCalls = upstreamCalls.get();
                    var changed = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(changedGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int changedRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setPluginMode("RetryWithBackoffPlugin", PluginMode.ENFORCE, "test");
                    awaitRefreshes(driver, changedRefresh + 2);
                    changedGate.resume.countDown();
                    var changedResponse = changed.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(changedResponse.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(changedResponse.body())
                            .isEqualTo(-32003);
                    assertThat(upstreamCalls)
                            .as("no dispatch after generation changed")
                            .hasValue(priorCalls);
                    changedRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().clearPluginMode("RetryWithBackoffPlugin", "test");
                    awaitRefreshes(driver, changedRefresh + 2);
                    var counts = new java.util.LinkedHashMap<String, String>();
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        for (String credential : List.of(session, api)) {
                            for (String method : List.of("tools/list", "tools/call")) {
                                driver.executions.set(0);
                                driver.commits.set(0);
                                driver.traces.clear();
                                driver.measuring.set(true);
                                var response = post(netty, path, credential, method);
                                driver.measuring.set(false);
                                assertThat(response.statusCode())
                                        .as(response.body())
                                        .isEqualTo(200);
                                assertThat(JSON.readTree(response.body()).has("result"))
                                        .as(response.body())
                                        .isTrue();
                                counts.put(
                                        path + " " + (credential.equals(session) ? "session " : "API ") + method,
                                        driver.executions.get() + "/" + driver.commits.get() + " " + driver.traces);
                            }
                        }
                    }
                    assertThat(upstreamCalls).hasValue(5);
                    var bindings = core.stores().require(ToolPluginBindingStore.class);
                    var binding = bindings.upsert(
                                    List.of(new ToolPluginBindingStore.Seed(
                                            "unrelated-team", "echo", "guard", PluginMode.ENFORCE, 1, "{}", null)),
                                    List.of(),
                                    "test")
                            .getFirst();
                    var agentBindings =
                            core.stores().require(icu.funkye.clever.plugins.A2AAgentPluginBindingStore.class);
                    var agentBinding = agentBindings.upsert(
                            new icu.funkye.clever.plugins.A2AAgentPluginBindingStore.Seed(
                                    "unrelated-team", "*", "guard", PluginMode.ENFORCE, 1, "{}", "disable", null),
                            "test");
                    awaitJdbcPath(netty, session, driver, true);
                    // These methods do not resolve bindings, but their global MCP hooks still run.
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        for (String credential : List.of(session, api)) {
                            for (String method : List.of(
                                    "tools/list",
                                    "resources/list",
                                    "resources/templates/list",
                                    "prompts/list",
                                    "server/discover")) {
                                driver.executions.set(0);
                                driver.borrows.set(0);
                                driver.measuring.set(true);
                                var listed = post(netty, path, credential, method);
                                long stableDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                                while (listSnapshotChanged(listed.statusCode(), listed.body())
                                        && System.nanoTime() < stableDeadline) {
                                    // A list is safe to retry after a generation change rejects it.
                                    Thread.sleep(25);
                                    listed = post(netty, path, credential, method);
                                }
                                driver.measuring.set(false);
                                assertThat(listed.statusCode())
                                        .as(listed.body())
                                        .isEqualTo(200);
                                assertThat(JSON.readTree(listed.body()).has("result"))
                                        .as(listed.body())
                                        .isTrue();
                                assertThat(driver.executions)
                                        .as("%s %s SQL", path, method)
                                        .hasValue(0);
                                assertThat(driver.borrows)
                                        .as("%s %s JDBC borrows", path, method)
                                        .hasValue(0);
                            }
                            for (boolean methodHeader : List.of(true, false)) {
                                driver.executions.set(0);
                                driver.borrows.set(0);
                                driver.measuring.set(true);
                                var cancelled = cancelNotification(netty, path, credential, methodHeader);
                                driver.measuring.set(false);
                                assertThat(cancelled.statusCode())
                                        .as(cancelled.body())
                                        .isEqualTo(202);
                                assertThat(driver.executions)
                                        .as("%s cancellation SQL", path)
                                        .hasValue(0);
                                assertThat(driver.borrows)
                                        .as("%s cancellation JDBC borrows", path)
                                        .hasValue(0);
                            }
                        }
                    }
                    denyToolList.set(true);
                    try {
                        var denied = post(netty, session, "tools/list");
                        assertThat(listSnapshotChanged(denied.statusCode(), denied.body()))
                                .isFalse();
                        assertThat(JSON.readTree(denied.body())
                                        .path("error")
                                        .path("message")
                                        .asText())
                                .contains("list blocked by test policy");
                    } finally {
                        denyToolList.set(false);
                    }
                    Gate listPolicyGate = new Gate();
                    preRequestGate.set(listPolicyGate);
                    var listDuringPolicyChange = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/list");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(listPolicyGate.reached.await(5, TimeUnit.SECONDS))
                            .isTrue();
                    int listRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setPluginMode("RetryWithBackoffPlugin", PluginMode.ENFORCE, "test");
                    try {
                        awaitRefreshes(driver, listRefresh + 2);
                    } finally {
                        listPolicyGate.resume.countDown();
                    }
                    var changedList = listDuringPolicyChange.get(10, TimeUnit.SECONDS);
                    // The HTTP and business policies share a generation, so the outer fence
                    // rejects this read-only response after the policy changes.
                    assertThat(changedList.statusCode()).as(changedList.body()).isEqualTo(503);
                    assertThat(listSnapshotChanged(changedList.statusCode(), changedList.body()))
                            .isTrue();
                    listRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().clearPluginMode("RetryWithBackoffPlugin", "test");
                    awaitRefreshes(driver, listRefresh + 2);
                    int beforeSpoof = upstreamCalls.get();
                    var spoof = netty.post(
                            "/mcp",
                            session,
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}",
                            Map.of(
                                    "Accept",
                                    List.of("application/json, text/event-stream"),
                                    "Mcp-Protocol-Version",
                                    List.of("2026-07-28"),
                                    "Mcp-Method",
                                    List.of("tools/list"),
                                    "Mcp-Name",
                                    List.of("echo")));
                    assertThat(spoof.statusCode()).isEqualTo(400);
                    assertThat(upstreamCalls).hasValue(beforeSpoof);
                    plugins.pluginRuntimeStore().setGloballyEnabled(false, "test");
                    awaitJdbcPath(netty, session, driver, false);
                    int callsBeforeDisabledPlugin = upstreamCalls.get();
                    driver.executions.set(0);
                    driver.commits.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var disabledPluginCall = post(netty, session, "tools/call");
                    driver.measuring.set(false);
                    assertThat(disabledPluginCall.statusCode())
                            .as(disabledPluginCall.body())
                            .isEqualTo(200);
                    assertThat(JSON.readTree(disabledPluginCall.body()).has("result"))
                            .isTrue();
                    assertThat(upstreamCalls).hasValue(callsBeforeDisabledPlugin + 1);
                    assertThat(driver.executions).hasValue(0);
                    assertThat(driver.commits).hasValue(0);
                    assertThat(driver.borrows).hasValue(0);
                    upstreamCalls.set(callsBeforeDisabledPlugin);
                    Gate enablePluginGate = new Gate();
                    directDiscoveryGate.set(enablePluginGate);
                    int callsBeforePluginEnable = upstreamCalls.get();
                    var enablingPlugin = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/mcp", session, "tools/call", "direct-g");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(enablePluginGate.reached.await(5, TimeUnit.SECONDS))
                            .isTrue();
                    int pluginEnableRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setGloballyEnabled(true, "test");
                    try {
                        awaitRefreshes(driver, pluginEnableRefresh + 2);
                    } finally {
                        enablePluginGate.resume.countDown();
                    }
                    var enableRejected = enablingPlugin.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(enableRejected.body()).has("error"))
                            .as(enableRejected.body())
                            .isTrue();
                    assertThat(upstreamCalls)
                            .as("no tool call after plugin policy changes")
                            .hasValue(callsBeforePluginEnable + 1);
                    upstreamCalls.set(callsBeforePluginEnable);
                    awaitJdbcPath(netty, session, driver, true);
                    agentBindings.deleteById(agentBinding.id());
                    var cachedAgentBinding = agentBindings.upsert(
                            new icu.funkye.clever.plugins.A2AAgentPluginBindingStore.Seed(
                                    "unrelated-team", "*", "guard", PluginMode.ENFORCE, 1, "{}", "fail", null),
                            "test");
                    awaitJdbcPath(netty, session, driver, false);
                    int callsBeforeDynamicProof = upstreamCalls.get();
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var dynamicCall = post(netty, "/mcp", session, "tools/call", "direct-g");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(dynamicCall.body()).has("result"))
                            .as(dynamicCall.body())
                            .isTrue();
                    assertThat(driver.executions)
                            .as("unbound Direct Proxy team SQL")
                            .hasValue(0);
                    assertThat(driver.borrows)
                            .as("unbound Direct Proxy team borrows")
                            .hasValue(0);
                    int callsBeforeBindingRace = upstreamCalls.get();
                    var discoveryBeforeBinding = new Gate();
                    directDiscoveryGate.set(discoveryBeforeBinding);
                    var inFlightDynamic = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/mcp", session, "tools/call", "direct-g");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(discoveryBeforeBinding.reached.await(10, TimeUnit.SECONDS))
                            .isTrue();
                    int directBindingRefresh = driver.refreshCommits.get();
                    var directBinding = bindings.upsert(
                                    List.of(new ToolPluginBindingStore.Seed(
                                            "direct-team",
                                            "*",
                                            "snapshot-generation-test-gate",
                                            PluginMode.ENFORCE,
                                            1,
                                            "{}",
                                            null)),
                                    List.of(),
                                    "test")
                            .getFirst();
                    try {
                        awaitRefreshes(driver, directBindingRefresh + 2);
                    } finally {
                        discoveryBeforeBinding.resume.countDown();
                    }
                    var rejectedDynamic = inFlightDynamic.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(rejectedDynamic.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(rejectedDynamic.body())
                            .isEqualTo(-32003);
                    assertThat(upstreamCalls)
                            .as("no Tool dispatch using stale empty binding proof")
                            .hasValue(callsBeforeBindingRace + 1);
                    int priorDirectHooks = boundToolPostCalls.get();
                    driver.executions.set(0);
                    driver.borrows.set(0);
                    driver.measuring.set(true);
                    var boundDirectCall = post(netty, "/mcp", session, "tools/call", "direct-g");
                    driver.measuring.set(false);
                    assertThat(JSON.readTree(boundDirectCall.body()).has("result"))
                            .as(boundDirectCall.body())
                            .isTrue();
                    assertThat(driver.executions.get())
                            .as("bound Direct Proxy uses existing JDBC resolution")
                            .isPositive();
                    assertThat(boundToolPostCalls).hasValue(priorDirectHooks + 1);
                    assertThat(boundToolTeam.get()).isEqualTo("direct-team");
                    bindings.deleteById(directBinding.id());
                    upstreamCalls.set(callsBeforeDynamicProof);
                    var teamBindings = bindings.upsert(
                            List.of(
                                    new ToolPluginBindingStore.Seed(
                                            "policy-team",
                                            "echo",
                                            "snapshot-generation-test-gate",
                                            PluginMode.ENFORCE,
                                            1,
                                            "{}",
                                            null),
                                    new ToolPluginBindingStore.Seed(
                                            "server-team",
                                            "echo",
                                            "snapshot-generation-test-gate",
                                            PluginMode.ENFORCE,
                                            1,
                                            "{}",
                                            null)),
                            List.of(),
                            "test");
                    int teamBindingRefresh = driver.refreshCommits.get();
                    awaitRefreshes(driver, teamBindingRefresh + 2);
                    // A nonempty Tool binding no longer forces SQL when catalog targets were
                    // resolved by the database in the coherent background snapshot.
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        int priorBoundCalls = boundToolPostCalls.get();
                        driver.executions.set(0);
                        driver.borrows.set(0);
                        driver.measuring.set(true);
                        var cachedCall = post(netty, path, session, "tools/call");
                        driver.measuring.set(false);
                        assertThat(JSON.readTree(cachedCall.body()).has("result"))
                                .as(cachedCall.body())
                                .isTrue();
                        assertThat(driver.executions).as("%s SQL", path).hasValue(0);
                        assertThat(driver.borrows).as("%s JDBC borrows", path).hasValue(0);
                        assertThat(boundToolPostCalls)
                                .as("%s bound plugin", path)
                                .hasValue(priorBoundCalls + 1);
                        assertThat(boundToolTeam.get()).isEqualTo(path.equals("/mcp") ? "policy-team" : "server-team");
                    }
                    for (var teamBinding : teamBindings) bindings.deleteById(teamBinding.id());
                    bindings.deleteById(binding.id());
                    agentBindings.deleteById(cachedAgentBinding.id());
                    awaitJdbcPath(netty, session, driver, false);
                    int callsBeforePolicyChange = upstreamCalls.get();
                    pauseUpstream.set(true);
                    var inFlight = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(upstreamReached.await(5, TimeUnit.SECONDS)).isTrue();
                    int priorRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().setPluginMode("RetryWithBackoffPlugin", PluginMode.ENFORCE, "test");
                    awaitRefreshes(driver, priorRefresh + 2);
                    resumeUpstream.countDown();
                    var changedPolicy = inFlight.get(10, TimeUnit.SECONDS);
                    assertThat(JSON.readTree(changedPolicy.body())
                                    .path("error")
                                    .path("code")
                                    .asInt())
                            .as(changedPolicy.body())
                            .isEqualTo(-32003);
                    var withheld =
                            JSON.readTree(changedPolicy.body()).path("error").path("data");
                    assertThat(withheld.path("outcome").asText()).isEqualTo("unknown");
                    assertThat(withheld.path("retryable").asBoolean(true)).isFalse();
                    assertThat(changedPolicy.body()).doesNotContain("sensitive-probe-result");
                    assertThat(upstreamCalls).as("no retry after policy change").hasValue(callsBeforePolicyChange + 1);
                    priorRefresh = driver.refreshCommits.get();
                    plugins.pluginRuntimeStore().clearPluginMode("RetryWithBackoffPlugin", "test");
                    awaitRefreshes(driver, priorRefresh + 2);
                    Gate retryGate = new Gate();
                    retryToolGate.set(retryGate);
                    int callsBeforeRetry = upstreamCalls.get();
                    var revokedBeforeRetry = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/servers/route-s/mcp", session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(retryGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int retryRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_server SET enabled=FALSE WHERE id=?")) {
                        update.setString(1, "route-s");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, retryRefresh + 2);
                    awaitDisabledServer(netty, session);
                    retryGate.resume.countDown();
                    var retryResponse = revokedBeforeRetry.get(10, TimeUnit.SECONDS);
                    var retryError = JSON.readTree(retryResponse.body()).path("error");
                    assertThat(retryError.path("code").asInt()).isEqualTo(-32003);
                    assertThat(retryError.path("data").path("outcome").asText()).isEqualTo("unknown");
                    assertThat(retryError.path("data").path("retryable").asBoolean(true))
                            .isFalse();
                    assertThat(retryResponse.body()).doesNotContain("sensitive-probe-result");
                    assertThat(upstreamCalls)
                            .as("retry was rejected before another dispatch")
                            .hasValue(callsBeforeRetry + 1);
                    retryRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_server SET enabled=TRUE WHERE id=?")) {
                        update.setString(1, "route-s");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, retryRefresh + 2);
                    Gate postGate = new Gate();
                    postToolGate.set(postGate);
                    int callsBeforePost = upstreamCalls.get();
                    var revokedDuringPost = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return post(netty, "/servers/route-s/mcp", session, "tools/call");
                        } catch (Exception failure) {
                            throw new java.util.concurrent.CompletionException(failure);
                        }
                    });
                    assertThat(postGate.reached.await(5, TimeUnit.SECONDS)).isTrue();
                    int postRefresh = driver.refreshCommits.get();
                    try (var c = DriverManager.getConnection(rawUrl, "sa", "");
                            var update = c.prepareStatement("UPDATE clever_server SET enabled=FALSE WHERE id=?")) {
                        update.setString(1, "route-s");
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    awaitRefreshes(driver, postRefresh + 2);
                    awaitDisabledServer(netty, session);
                    postGate.resume.countDown();
                    var revokedResponse = revokedDuringPost.get(10, TimeUnit.SECONDS);
                    var revokedError = JSON.readTree(revokedResponse.body()).path("error");
                    assertThat(revokedError.path("code").asInt()).isEqualTo(-32003);
                    assertThat(JSON.readTree(revokedResponse.body()).path("id").asInt())
                            .isEqualTo(1);
                    assertThat(revokedError.path("data").path("outcome").asText())
                            .isEqualTo("unknown");
                    assertThat(revokedError.path("data").path("retryable").asBoolean(true))
                            .isFalse();
                    assertThat(revokedResponse.body()).doesNotContain("sensitive-probe-result");
                    assertThat(upstreamCalls)
                            .as("no retry after Server revocation")
                            .hasValue(callsBeforePost + 1);
                    driver.failDatabaseRefresh.set(true);
                    try {
                        Thread.sleep(6000);
                        assertThat(post(netty, session, "tools/list").statusCode())
                                .isEqualTo(200);
                        assertThat(post(netty, session, "resources/list").statusCode())
                                .isEqualTo(200);
                    } finally {
                        driver.failDatabaseRefresh.set(false);
                    }
                    awaitRefreshes(driver, driver.refreshCommits.get() + 2);
                    driver.failRefresh.set(true);
                    awaitStatus(netty, session, 503, 9);
                    driver.failRefresh.set(false);
                    awaitStatus(netty, session, 200, 8);
                    assertThat(counts).allSatisfy((method, observed) -> assertThat(observed)
                            .as("%s SQL/commits", method)
                            .startsWith("0/0 "));
                }
            }
        } finally {
            driver.resumeRefresh.countDown();
            resumeUpstream.countDown();
            upstream.stop(0);
            DriverManager.deregisterDriver(driver);
        }
    }

    private record OwnedGatewayFixture(javax.sql.DataSource datasource, String id, String marker, String headerMarker)
            implements AutoCloseable {
        private OwnedGatewayFixture(javax.sql.DataSource datasource, String id, String marker) {
            this(datasource, id, marker, null);
        }

        @Override
        public void close() throws Exception {
            // The lock keeps ownership verification and deletion in one transaction, even if an
            // unrelated writer removes and recreates the same id. This fixture never associates Servers.
            try (var connection = datasource.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    boolean owned;
                    try (var select =
                            connection.prepareStatement("SELECT id, name FROM clever_gateway WHERE id=? FOR UPDATE")) {
                        select.setString(1, id);
                        try (var rows = select.executeQuery()) {
                            owned = rows.next() && id.equals(rows.getString(1)) && marker.equals(rows.getString(2));
                        }
                    }
                    if (owned) {
                        if (headerMarker != null) {
                            boolean ownedHeader;
                            try (var select = connection.prepareStatement(
                                    "SELECT passthrough_headers,remove_headers FROM clever_gateway_header_policy WHERE gateway_id=? FOR UPDATE")) {
                                select.setString(1, id);
                                try (var rows = select.executeQuery()) {
                                    ownedHeader = rows.next()
                                            && headerMarker.equals(rows.getString(1))
                                            && "".equals(rows.getString(2));
                                }
                            }
                            if (ownedHeader) {
                                try (var delete = connection.prepareStatement(
                                        "DELETE FROM clever_gateway_header_policy WHERE gateway_id=?")) {
                                    delete.setString(1, id);
                                    if (delete.executeUpdate() != 1)
                                        throw new SQLException("Fixture header policy changed during cleanup: " + id);
                                }
                            }
                        }
                        try (var delete = connection.prepareStatement("DELETE FROM clever_gateway WHERE id=?")) {
                            delete.setString(1, id);
                            if (delete.executeUpdate() != 1)
                                throw new SQLException("Fixture gateway changed during cleanup: " + id);
                        }
                    }
                    connection.commit();
                } catch (Exception failure) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                }
            }
        }
    }

    private static final class PluginRuntimeFixture implements AutoCloseable {
        private record Global(boolean enabled, long updatedAt, String updatedBy) {}

        private record Mode(String name, String mode, long updatedAt, String updatedBy) {}

        private final String url;
        private final String user;
        private final String password;
        private final String pluginName;
        private final Global global;
        private final Mode mode;

        private PluginRuntimeFixture(
                String url, String user, String password, String pluginName, Global global, Mode mode) {
            this.url = url;
            this.user = user;
            this.password = password;
            this.pluginName = pluginName;
            this.global = global;
            this.mode = mode;
        }

        static PluginRuntimeFixture capture(String url, String user, String password, String pluginName)
                throws SQLException {
            try (var connection = DriverManager.getConnection(url, user, password)) {
                Global global = null;
                try (var statement = connection.prepareStatement(
                        "SELECT globally_enabled,updated_at,updated_by FROM clever_plugin_runtime_global WHERE runtime_key=?")) {
                    statement.setString(1, "global");
                    try (var rows = statement.executeQuery()) {
                        if (rows.next()) global = new Global(rows.getBoolean(1), rows.getLong(2), rows.getString(3));
                    }
                }
                Mode mode = null;
                try (var statement = connection.prepareStatement(
                        "SELECT plugin_name,mode,updated_at,updated_by FROM clever_plugin_runtime_mode WHERE plugin_name=?")) {
                    statement.setString(1, pluginName);
                    try (var rows = statement.executeQuery()) {
                        if (rows.next())
                            mode = new Mode(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4));
                    }
                }
                return new PluginRuntimeFixture(url, user, password, pluginName, global, mode);
            }
        }

        @Override
        public void close() throws SQLException {
            // Use the unproxied disposable database so cleanup still works if the test fails mid-disconnect.
            try (var connection = DriverManager.getConnection(url, user, password)) {
                connection.setAutoCommit(false);
                try {
                    try (var delete = connection.prepareStatement(
                            "DELETE FROM clever_plugin_runtime_global WHERE runtime_key=?")) {
                        delete.setString(1, "global");
                        delete.executeUpdate();
                    }
                    if (global != null) {
                        try (var insert = connection.prepareStatement(
                                "INSERT INTO clever_plugin_runtime_global(runtime_key,globally_enabled,updated_at,updated_by) VALUES(?,?,?,?)")) {
                            insert.setString(1, "global");
                            insert.setBoolean(2, global.enabled());
                            insert.setLong(3, global.updatedAt());
                            insert.setString(4, global.updatedBy());
                            insert.executeUpdate();
                        }
                    }
                    try (var delete =
                            connection.prepareStatement("DELETE FROM clever_plugin_runtime_mode WHERE plugin_name=?")) {
                        delete.setString(1, pluginName);
                        delete.executeUpdate();
                    }
                    if (mode != null) {
                        try (var insert = connection.prepareStatement(
                                "INSERT INTO clever_plugin_runtime_mode(plugin_name,mode,updated_at,updated_by) VALUES(?,?,?,?)")) {
                            insert.setString(1, mode.name());
                            insert.setString(2, mode.mode());
                            insert.setLong(3, mode.updatedAt());
                            insert.setString(4, mode.updatedBy());
                            insert.executeUpdate();
                        }
                    }
                    connection.commit();
                } catch (SQLException failure) {
                    connection.rollback();
                    throw failure;
                }
            }
            var restored = capture(url, user, password, pluginName);
            if (!java.util.Objects.equals(global, restored.global) || !java.util.Objects.equals(mode, restored.mode))
                throw new SQLException("Plugin runtime fixture did not restore its original state");
        }
    }

    private static final class Gate {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
    }

    private static void awaitDisabledServer(NettyHttp1TestServer netty, String credential) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (true) {
            var response = cancelNotification(netty, "/servers/route-s/mcp", credential);
            if (response.statusCode() == 404) return;
            assertThat(response.statusCode()).as(response.body()).isIn(202, 503);
            assertThat(System.nanoTime())
                    .as("server disable observed in the request snapshot")
                    .isLessThan(deadline);
            Thread.sleep(25);
        }
    }

    // The local circuit and header policy view has its own refresh worker. Catalog
    // commits cannot establish readiness after a new registration or a simulated outage.
    private static void awaitGatewayPolicy(ApplicationComponents.Gateway gateway, String id) throws Exception {
        var governance = gateway.upstream().governanceService();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                governance.localView(id);
                return;
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException pending) {
                if (System.nanoTime() >= deadline) throw pending;
                Thread.sleep(20);
            }
        }
    }

    private static void awaitToolPublicationAfterWrite(ProbeDriver driver) throws InterruptedException {
        // List commits and the governance view can advance while the Tool snapshot still has the old state.
        // The first Tool load may already be in flight. The second reads after the final write, but commits
        // before publication. The same fixed-delay worker cannot start its third load until that refresh returns.
        var commits = new CountDownLatch(3);
        driver.toolCommits = commits;
        assertThat(commits.await(8, TimeUnit.SECONDS))
                .as("Three Tool refresh commits after the final write")
                .isTrue();
    }

    static void awaitRefreshes(ProbeDriver driver, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (driver.refreshCommits.get() < expected && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(driver.refreshCommits.get())
                .as("completed snapshot refreshes")
                .isGreaterThanOrEqualTo(expected);
    }

    /** Observe the Tool route's published HTTP policy, not commits from another snapshot domain. */
    private static void awaitHttpPluginState(
            java.util.concurrent.Callable<java.net.http.HttpResponse<String>> probe,
            AtomicInteger preCalls,
            ProbeDriver driver,
            boolean enabled,
            int expectedStatus)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String lastResponse = "no response";
        while (System.nanoTime() < deadline) {
            int before = preCalls.get();
            driver.executions.set(0);
            driver.borrows.set(0);
            java.net.http.HttpResponse<String> response;
            driver.measuring.set(true);
            try {
                response = probe.call();
            } finally {
                driver.measuring.set(false);
            }
            lastResponse = response.statusCode() + " " + response.body() + " SQL=" + driver.executions.get()
                    + " borrows=" + driver.borrows.get();
            if (response.statusCode() == expectedStatus
                    && (preCalls.get() > before) == enabled
                    && driver.executions.get() == 0
                    && driver.borrows.get() == 0) return;
            Thread.sleep(25);
        }
        throw new AssertionError("HTTP plugin state " + enabled + " not observed; last response: " + lastResponse);
    }

    // Only used by side-effect-free discovery after the binding writes. A request may
    // cross the HTTP generation fence (503) or the inner caller fence (JSON-RPC).
    private static boolean listSnapshotChanged(int status, String body) {
        if (status == 503) return body.equals("{\"detail\":\"Data-plane snapshot unavailable\"}");
        if (status != 200) return false;
        var rpc = JSON.readTree(body);
        var error = rpc.path("error");
        return "2.0".equals(rpc.path("jsonrpc").asText())
                && rpc.path("id").isInt()
                && rpc.path("id").intValue() == 1
                && !rpc.has("result")
                && error.path("code").isInt()
                && error.path("code").intValue() == -32003
                && "Caller snapshot changed during request"
                        .equals(error.path("message").asText());
    }

    private static void awaitJdbcPath(
            NettyHttp1TestServer netty, String credential, ProbeDriver driver, boolean expectedSql) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        boolean sawExpected = false;
        do {
            driver.executions.set(0);
            driver.measuring.set(true);
            var response = post(netty, credential, "tools/call");
            driver.measuring.set(false);
            if (response.statusCode() == 200 && (driver.executions.get() > 0) == expectedSql) {
                sawExpected = true;
                break;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(sawExpected).as("expected legacy SQL path: %s", expectedSql).isTrue();
    }

    private static java.net.http.HttpResponse<String> cancelNotification(
            NettyHttp1TestServer netty, String path, String credential) throws Exception {
        return cancelNotification(netty, path, credential, true);
    }

    private static java.net.http.HttpResponse<String> cancelNotification(
            NettyHttp1TestServer netty, String path, String credential, boolean methodHeader) throws Exception {
        return netty.post(
                path,
                credential,
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}",
                methodHeader
                        ? Map.of(
                                "Accept",
                                List.of("application/json, text/event-stream"),
                                "Mcp-Method",
                                List.of("notifications/cancelled"))
                        : Map.of("Accept", List.of("application/json, text/event-stream")));
    }

    private static java.net.http.HttpResponse<String> postDirectBody(
            NettyHttp1TestServer netty, String credential, String body, String gateway) throws Exception {
        return netty.post(
                "/mcp",
                credential,
                body,
                Map.of(
                        "Accept", List.of("application/json, text/event-stream"),
                        "Mcp-Protocol-Version", List.of("2026-07-28"),
                        "Mcp-Method", List.of("tools/call"),
                        "Mcp-Name", List.of("echo"),
                        "X-Context-Forge-Gateway-Id", List.of(gateway)));
    }

    private static java.net.http.HttpResponse<String> post(NettyHttp1TestServer netty, String credential, String method)
            throws Exception {
        return post(netty, "/mcp", credential, method);
    }

    private static java.net.http.HttpResponse<String> post(
            NettyHttp1TestServer netty, String path, String credential, String method) throws Exception {
        return post(netty, path, credential, method, null);
    }

    private static java.net.http.HttpResponse<String> post(
            NettyHttp1TestServer netty, String path, String credential, String method, String directGateway)
            throws Exception {
        return post(netty, path, credential, method, directGateway, Duration.ofSeconds(15));
    }

    private static java.net.http.HttpResponse<String> post(
            NettyHttp1TestServer netty,
            String path,
            String credential,
            String method,
            String directGateway,
            Duration timeout)
            throws Exception {
        return post(netty, path, credential, method, directGateway, timeout, null);
    }

    private static java.net.http.HttpResponse<String> post(
            NettyHttp1TestServer netty,
            String path,
            String credential,
            String method,
            String directGateway,
            Duration timeout,
            String correlation)
            throws Exception {
        var params = JSON.createObjectNode();
        if (method.equals("tools/call")) {
            params.put("name", "echo");
            params.putObject("arguments");
        }
        params.putObject("_meta")
                .put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .putObject("io.modelcontextprotocol/clientCapabilities");
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", method);
        body.set("params", params);
        var headers = new java.util.LinkedHashMap<String, List<String>>();
        headers.put("Accept", List.of("application/json, text/event-stream"));
        headers.put("Mcp-Protocol-Version", List.of("2026-07-28"));
        headers.put("Mcp-Method", List.of(method));
        if (method.equals("tools/call")) headers.put("Mcp-Name", List.of("echo"));
        if (directGateway != null) headers.put("X-Context-Forge-Gateway-Id", List.of(directGateway));
        if (correlation != null) headers.put("X-Correlation-Id", List.of(correlation));
        return netty.post(path, credential, body.toString(), headers, timeout);
    }

    private static long metricCounter(String exposition, String name) {
        return exposition
                .lines()
                .filter(line -> line.startsWith(name + " "))
                .mapToLong(
                        line -> Long.parseLong(line.substring(name.length() + 1).trim()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing metric: " + name));
    }

    private static void awaitStatus(NettyHttp1TestServer netty, String credential, int status, int seconds)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        int actual;
        do {
            actual = post(netty, credential, "tools/list").statusCode();
            if (actual == status) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(actual).isEqualTo(status);
    }

    private static void awaitListStatus(
            NettyHttp1TestServer netty, String credential, String method, int status, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        int actual;
        do {
            actual = post(netty, credential, method).statusCode();
            if (actual == status) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(actual).isEqualTo(status);
    }

    private static GatewayRecord withStaticBearer(GatewayRecord gateway, String value) {
        return new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                gateway.enabled(),
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                Map.of("Authorization", value),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt(),
                gateway.version(),
                gateway.toolCount(),
                gateway.promptCount(),
                gateway.resourceCount(),
                gateway.mode());
    }

    private static CleverConfig config(String url) throws Exception {
        return config(url, "h2", "sa", "");
    }

    private static CleverConfig withResourceMetadata(CleverConfig base) throws Exception {
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = components[i].getName().equals("oauthProtectedResourceMetadataEnabled")
                    ? true
                    : components[i].getAccessor().invoke(base);
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static CleverConfig config(String url, String dialect, String user, String password) throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> dialect;
                case "databaseUser" -> user;
                case "databasePassword" -> password;
                case "databaseMaxPoolSize" -> 8;
                case "storageBackend" -> "jdbc";
                case "authRequired" -> true;
                case "jwtSecret" -> Optional.of("route-test-secret-at-least-32-characters");
                case "managementBootstrapToken" -> Optional.of("route-test-bootstrap-anchor");
                case "bootstrapAdminUsername", "bootstrapAdminEmail", "bootstrapAdminPassword" -> Optional.empty();
                case "oidcIssuer" -> Optional.of("https://oidc.example.invalid");
                case "oidcAudience" -> Optional.of("snapshot-route-test");
                case "oidcJwksUri", "exportSecret" -> Optional.empty();
                case "encryptionKey" ->
                    Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32]));
                case "oidcJitProvisioning" -> false;
                case "upstreamAllowedPrivateHosts" -> Set.of("127.0.0.1");
                case "upstreamAllowPrivateNetworks" -> true;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    private static boolean isAuditWorker() {
        String name = Thread.currentThread().getName();
        return name.equals("clever-data-plane-audit") || name.equals("clever-security-audit");
    }

    /** Hikari remains the authoritative pool; this test-only driver observes underlying statement execution. */
    static final class ProbeDriver implements Driver {
        private final String rawUrl;
        final AtomicBoolean pauseRefresh = new AtomicBoolean();
        final AtomicBoolean failResourceRefresh = new AtomicBoolean();
        final AtomicBoolean failToolRefresh = new AtomicBoolean();
        final AtomicBoolean failDatabaseRefresh = new AtomicBoolean();
        final AtomicBoolean failDatabaseStatements = new AtomicBoolean();
        final AtomicInteger liveTokenReadsBeforeFailure = new AtomicInteger(-1);
        final AtomicBoolean failRefresh = new AtomicBoolean();
        final AtomicBoolean measuring = new AtomicBoolean();
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();
        final AtomicInteger borrows = new AtomicInteger();
        final AtomicInteger auditExecutions = new AtomicInteger();
        final AtomicInteger refreshCommits = new AtomicInteger();
        volatile CountDownLatch toolCommits = new CountDownLatch(0);
        volatile CountDownLatch listCommits = new CountDownLatch(0);
        final AtomicReference<Gate> afterToolCommit = new AtomicReference<>();
        // A second load cannot commit until the previous refresh has published.
        // Classify each scheduler by its query because both threads share a name.
        final java.util.Set<Thread> listRefreshThreads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.concurrent.ConcurrentLinkedQueue<String> traces =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        final CountDownLatch refreshReached = new CountDownLatch(1);
        final CountDownLatch resumeRefresh = new CountDownLatch(1);

        ProbeDriver(String rawUrl) {
            this.rawUrl = rawUrl;
        }

        @Override
        public Connection connect(String url, Properties properties) throws SQLException {
            return acceptsURL(url) ? wrap(Connection.class, DriverManager.getConnection(rawUrl, properties)) : null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return ("jdbc:clever-probe:" + rawUrl).equals(url);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String u, Properties p) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }

        private <T> T wrap(Class<T> type, T delegate) {
            return type.cast(
                    Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, method, args) -> {
                        boolean refresh = Thread.currentThread().getName().equals("clever-snapshot-refresh");
                        boolean auditWorker = isAuditWorker();
                        boolean priceWorker = Thread.currentThread().getName().equals("clever-llm-price-snapshot");
                        if (type == Connection.class
                                && refresh
                                && method.getName().equals("prepareStatement")
                                && args != null
                                && args.length > 0
                                && args[0] instanceof String sql
                                && sql.contains("FROM clever_resource r LEFT JOIN clever_gateway")) {
                            listRefreshThreads.add(Thread.currentThread());
                            if (failResourceRefresh.get())
                                throw new SQLException("test resource-only snapshot failure");
                        }
                        if (Statement.class.isAssignableFrom(type)
                                && method.getName().startsWith("execute")) {
                            if (auditWorker) auditExecutions.incrementAndGet();
                            if (!refresh
                                    && !auditWorker
                                    && !priceWorker
                                    && liveTokenReadsBeforeFailure.get() >= 0
                                    && java.util.Arrays.stream(
                                                    Thread.currentThread().getStackTrace())
                                            .anyMatch(frame -> frame.getClassName()
                                                            .equals(
                                                                    "icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore")
                                                    && frame.getMethodName().equals("find"))) {
                                int remaining = liveTokenReadsBeforeFailure.getAndUpdate(
                                        value -> value > 0 ? value - 1 : value);
                                if (remaining == 0) throw new SQLException("test authorization store failure", "57P01");
                            }
                            if (refresh && pauseRefresh.get()) {
                                refreshReached.countDown();
                                if (!resumeRefresh.await(10, TimeUnit.SECONDS))
                                    throw new SQLException("refresh gate timeout");
                            }
                            if (failDatabaseStatements.get() || (refresh && failDatabaseRefresh.get())) {
                                throw new SQLException("test database shutdown", "57P01");
                            }
                            if (refresh && failRefresh.get()) throw new SQLException("test refresh failure");
                            if (refresh
                                    && failToolRefresh.get()
                                    && !listRefreshThreads.contains(Thread.currentThread()))
                                throw new SQLException("test Tool-only snapshot failure");
                            if (!refresh && !auditWorker && !priceWorker && measuring.get()) {
                                executions.incrementAndGet();
                                traces.add(java.util.Arrays.stream(
                                                Thread.currentThread().getStackTrace())
                                        .filter(frame -> frame.getClassName().startsWith("icu.funkye.clever."))
                                        .map(frame -> frame.getClassName() + "." + frame.getMethodName())
                                        .limit(12)
                                        .toList()
                                        .toString());
                            }
                        }
                        if (type == Connection.class
                                && method.getName().equals("commit")
                                && !refresh
                                && !auditWorker
                                && !priceWorker
                                && measuring.get()) {
                            commits.incrementAndGet();
                        }
                        try {
                            Object value = method.invoke(delegate, args);
                            if (type == Connection.class
                                    && method.getName().equals("commit")
                                    && refresh
                                    && java.util.Arrays.stream(
                                                    Thread.currentThread().getStackTrace())
                                            .anyMatch(
                                                    frame -> frame.getClassName()
                                                            .equals(
                                                                    "icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader"))) {
                                refreshCommits.incrementAndGet();
                                if (listRefreshThreads.contains(Thread.currentThread())) {
                                    listCommits.countDown();
                                } else {
                                    toolCommits.countDown();
                                    var gate = afterToolCommit.getAndSet(null);
                                    if (gate != null) {
                                        gate.reached.countDown();
                                        if (!gate.resume.await(10, TimeUnit.SECONDS))
                                            throw new SQLException("Tool commit gate timeout");
                                    }
                                }
                            }
                            if (value instanceof PreparedStatement statement)
                                return wrap(PreparedStatement.class, statement);
                            if (value instanceof Statement statement) return wrap(Statement.class, statement);
                            return value;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }));
        }
    }
}
