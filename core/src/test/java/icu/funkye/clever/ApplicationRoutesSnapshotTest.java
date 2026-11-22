package icu.funkye.clever;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPluginBindingStore;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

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
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the actual production route assembly through Netty using an instrumented JDBC driver. */
class ApplicationRoutesSnapshotTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void productionRoutesUseSnapshotsAndFailClosedUntilRefreshRecovers() throws Exception {
        String rawUrl = "jdbc:h2:mem:application-routes-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        var driver = new ProbeDriver(rawUrl);
        DriverManager.registerDriver(driver);
        var upstreamCalls = new AtomicInteger();
        var pauseUpstream = new AtomicBoolean();
        var upstreamReached = new CountDownLatch(1);
        var resumeUpstream = new CountDownLatch(1);
        var directDiscoveryGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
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
                            && !Thread.currentThread().getName().equals("clever-snapshot-refresh")) {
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
                    user.id(),
                    "probe",
                    Set.of("tools.read", "tools.execute", "servers.use", "resources.read", "prompts.read"),
                    Set.of(),
                    false,
                    now,
                    now + 3600,
                    null);
            identity.tokenStore().create(apiRecord);
            String api = identity.jwt().issueApiToken(apiRecord);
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
                    null,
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
                            null,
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
            var postToolGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
            var retryToolGate = new java.util.concurrent.atomic.AtomicReference<Gate>();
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
                public icu.funkye.clever.plugins.ToolRetryDirective onToolRetry(
                        icu.funkye.clever.plugins.ToolPostInvokeContext context,
                        int attempt,
                        com.fasterxml.jackson.databind.JsonNode config) {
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
                var routes = ApplicationRoutes.create(
                        core,
                        identity,
                        gateway,
                        plugins,
                        lifecycle,
                        new icu.funkye.clever.mcp.DirectProxySettings(true));
                assertThat(driver.refreshReached.await(5, TimeUnit.SECONDS)).isTrue();
                try (var netty = new NettyHttp1TestServer(routes.router())) {
                    assertThat(post(netty, session, "tools/list").statusCode()).isEqualTo(503);
                    for (String path : List.of("/mcp", "/servers/route-s/mcp")) {
                        assertThat(cancelNotification(netty, path, session, false)
                                        .statusCode())
                                .isEqualTo(503);
                    }
                    driver.resumeRefresh.countDown();
                    driver.pauseRefresh.set(false);
                    awaitStatus(netty, session, 200, 8);
                    awaitListStatus(netty, session, "resources/list", 200, 8);
                    String forgedSession = session.substring(0, session.lastIndexOf('.') + 1) + "AA";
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
                    awaitJdbcPath(netty, session, driver, true);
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
                    bindings.deleteById(binding.id());
                    awaitJdbcPath(netty, session, driver, false);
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
                    assertThat(withheld.path("attempt_completed").asBoolean()).isTrue();
                    assertThat(withheld.path("dispatched").asBoolean()).isTrue();
                    assertThat(withheld.path("response_received").asBoolean()).isTrue();
                    assertThat(withheld.path("result_withheld").asBoolean()).isTrue();
                    assertThat(withheld.path("retryable").asBoolean(true)).isFalse();
                    assertThat(changedPolicy.body()).doesNotContain("sensitive-probe-result");
                    assertThat(upstreamCalls).as("no retry after policy change").hasValue(6);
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
                    retryGate.resume.countDown();
                    var retryResponse = revokedBeforeRetry.get(10, TimeUnit.SECONDS);
                    var retryError = JSON.readTree(retryResponse.body()).path("error");
                    assertThat(retryError.path("code").asInt()).isEqualTo(-32003);
                    assertThat(retryError
                                    .path("data")
                                    .path("prior_attempt_completed")
                                    .asBoolean())
                            .isTrue();
                    assertThat(retryError
                                    .path("data")
                                    .path("prior_response_received")
                                    .asBoolean())
                            .isTrue();
                    assertThat(retryError
                                    .path("data")
                                    .path("latest_attempt_outcome")
                                    .asText())
                            .isEqualTo("not_dispatched");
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
                    postGate.resume.countDown();
                    var revokedResponse = revokedDuringPost.get(10, TimeUnit.SECONDS);
                    var revokedError = JSON.readTree(revokedResponse.body()).path("error");
                    assertThat(revokedError.path("code").asInt()).isEqualTo(-32003);
                    assertThat(JSON.readTree(revokedResponse.body()).path("id").asInt())
                            .isEqualTo(1);
                    assertThat(revokedError.path("data").path("result_withheld").asBoolean())
                            .isTrue();
                    assertThat(revokedError.path("data").path("retryable").asBoolean(true))
                            .isFalse();
                    assertThat(revokedError
                                    .path("data")
                                    .path("response_received")
                                    .asBoolean())
                            .isTrue();
                    assertThat(revokedResponse.body()).doesNotContain("sensitive-probe-result");
                    assertThat(upstreamCalls)
                            .as("no retry after Server revocation")
                            .hasValue(callsBeforePost + 1);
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

    private static final class Gate {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
    }

    private static void awaitRefreshes(ProbeDriver driver, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (driver.refreshCommits.get() < expected && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(driver.refreshCommits.get())
                .as("completed snapshot refreshes")
                .isGreaterThanOrEqualTo(expected);
    }

    private static void awaitJdbcPath(
            NettyHttp1TestServer netty, String credential, ProbeDriver driver, boolean expectedSql) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        boolean sawExpected = false;
        do {
            driver.executions.set(0);
            driver.measuring.set(true);
            var response = post(netty, credential, "tools/list");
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
        return netty.post(path, credential, body.toString(), headers);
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

    private static CleverConfig config(String url) throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> "h2";
                case "databaseUser" -> "sa";
                case "databasePassword" -> "";
                case "databaseMaxPoolSize" -> 8;
                case "storageBackend" -> "jdbc";
                case "authRequired" -> true;
                case "jwtSecret" -> Optional.of("route-test-secret-at-least-32-characters");
                case "managementBootstrapToken" -> Optional.empty();
                case "bootstrapAdminUsername", "bootstrapAdminEmail", "bootstrapAdminPassword" -> Optional.empty();
                case "oidcIssuer" -> Optional.of("https://oidc.example.invalid");
                case "oidcAudience" -> Optional.of("snapshot-route-test");
                case "oidcJwksUri", "encryptionKey", "exportSecret" -> Optional.empty();
                case "oidcJitProvisioning" -> false;
                case "upstreamAllowedPrivateHosts" -> Set.of("127.0.0.1");
                case "upstreamAllowPrivateNetworks" -> true;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    /** Hikari remains the authoritative pool; this test-only driver observes underlying statement execution. */
    private static final class ProbeDriver implements Driver {
        private final String rawUrl;
        final AtomicBoolean pauseRefresh = new AtomicBoolean();
        final AtomicBoolean failResourceRefresh = new AtomicBoolean();
        final AtomicBoolean failToolRefresh = new AtomicBoolean();
        final AtomicBoolean failRefresh = new AtomicBoolean();
        final AtomicBoolean measuring = new AtomicBoolean();
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger commits = new AtomicInteger();
        final AtomicInteger borrows = new AtomicInteger();
        final AtomicInteger refreshCommits = new AtomicInteger();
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
                            if (refresh && pauseRefresh.get()) {
                                refreshReached.countDown();
                                if (!resumeRefresh.await(10, TimeUnit.SECONDS))
                                    throw new SQLException("refresh gate timeout");
                            }
                            if (refresh && failRefresh.get()) throw new SQLException("test refresh failure");
                            if (refresh
                                    && failToolRefresh.get()
                                    && !listRefreshThreads.contains(Thread.currentThread()))
                                throw new SQLException("test Tool-only snapshot failure");
                            if (!refresh && measuring.get()) {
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
                                && measuring.get()) {
                            commits.incrementAndGet();
                        }
                        try {
                            Object value = method.invoke(delegate, args);
                            if (type == Connection.class
                                    && method.getName().equals("commit")
                                    && refresh
                                    && !listRefreshThreads.contains(Thread.currentThread())) {
                                refreshCommits.incrementAndGet();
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
