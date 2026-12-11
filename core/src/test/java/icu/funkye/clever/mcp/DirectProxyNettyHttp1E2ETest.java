package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.DataPlaneAuditService;
import icu.funkye.clever.audit.DataPlaneAuditSettings;
import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real socket-backed HTTP/1 acceptance of the opt-in root Direct Proxy surface.
 * Unlike dispatcher-only tests, requests pass through the production Netty
 * codec, request adapter, HTTP security guard, MCP header validator and
 * live JDBC-backed authentication before reaching the actual upstream.
 */
class DirectProxyNettyHttp1E2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String SELECTOR = "X-Context-Forge-Gateway-Id";
    private static final String PROTOCOL = "2026-07-28";
    private static final String JWT_SECRET = "direct-proxy-netty-e2e-test-secret-at-least-32-characters";

    @Test
    void directCallsApplyTheSelectedGatewaysTeamToolBinding() throws Exception {
        var plugin = new icu.funkye.clever.plugins.CleverPlugin() {
            @Override
            public String name() {
                return "team-guard";
            }

            @Override
            public Set<icu.funkye.clever.plugins.PluginHook> hooks() {
                return Set.of(icu.funkye.clever.plugins.PluginHook.TOOL_PRE_INVOKE);
            }

            @Override
            public icu.funkye.clever.plugins.PluginDecision onToolPreInvoke(
                    icu.funkye.clever.plugins.ToolPreInvokeContext context, JsonNode config) {
                return icu.funkye.clever.plugins.PluginDecision.deny("team policy blocked invocation");
            }
        };
        var binding = new icu.funkye.clever.plugins.ToolPluginBindingStore.Binding(
                "binding-1",
                "team-1",
                "echo",
                "team-guard",
                icu.funkye.clever.plugins.PluginMode.ENFORCE,
                1,
                "{}",
                null,
                1,
                "test",
                1,
                "test",
                1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var store = (icu.funkye.clever.plugins.ToolPluginBindingStore) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {icu.funkye.clever.plugins.ToolPluginBindingStore.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("resolve")) throw new AssertionError(method.getName());
                    assertThat(args[0]).isEqualTo(Set.of("team-1"));
                    assertThat(args[1]).isEqualTo("echo");
                    calls.incrementAndGet();
                    return List.of(binding);
                });
        try (Backend backend = new Backend();
                HttpClient http = HttpClient.newHttpClient();
                PluginPipeline pipeline = new PluginPipeline(
                        new icu.funkye.clever.plugins.PluginRegistry(true, List.of(plugin)),
                        new icu.funkye.clever.plugins.PluginExecutionSettings(Duration.ofSeconds(5)),
                        store)) {
            AuthFixture auth = auth();
            GatewayRecord base = gateway(backend.url());
            GatewayRecord teamGateway = new GatewayRecord(
                    base.id(),
                    base.name(),
                    base.url(),
                    base.transport(),
                    base.authType(),
                    base.oauthConfig(),
                    base.enabled(),
                    base.visibility(),
                    "team-1",
                    base.ownerId(),
                    base.addHeaders(),
                    base.removeHeaders(),
                    base.createdAt(),
                    base.updatedAt(),
                    base.version(),
                    base.toolCount(),
                    base.promptCount(),
                    base.resourceCount(),
                    base.mode());
            try (var netty = new NettyHttp1TestServer(
                    router(new AtomicReference<>(teamGateway), http, auth.service(), pipeline))) {
                ObjectNode call = JSON.createObjectNode().put("name", "echo");
                call.putObject("arguments").put("tenant", "tenant-1");
                var requestHeaders = headers("tools/call", "echo");
                requestHeaders.put("Mcp-Param-Tenant", List.of("tenant-1"));
                assertRpcCode(netty.post("/mcp", auth.admin(), rpc("tools/call", call), requestHeaders), -32003);
                assertThat(calls).hasValue(1);
                assertThat(backend.toolCalls()).hasValue(0);
            }
        }
    }

    @Test
    void directCallsEnforceToolPluginsAndValidateTransformedArgumentsBeforeDispatch() throws Exception {
        var action = new AtomicReference<>("deny");
        var policy = new icu.funkye.clever.plugins.CleverPlugin() {
            @Override
            public String name() {
                return "direct-tool-policy";
            }

            @Override
            public Set<icu.funkye.clever.plugins.PluginHook> hooks() {
                return Set.of(
                        icu.funkye.clever.plugins.PluginHook.TOOL_PRE_INVOKE,
                        icu.funkye.clever.plugins.PluginHook.TOOL_POST_INVOKE);
            }

            @Override
            public icu.funkye.clever.plugins.PluginDecision onToolPreInvoke(
                    icu.funkye.clever.plugins.ToolPreInvokeContext context) {
                if (action.get().equals("deny"))
                    return icu.funkye.clever.plugins.PluginDecision.deny("blocked by policy");
                ObjectNode updated = (ObjectNode) context.arguments().deepCopy();
                if (action.get().equals("invalid")) updated.put("tenant", 42);
                else updated.put("tenant", "tenant-2");
                return icu.funkye.clever.plugins.PluginDecision.allow(updated);
            }

            @Override
            public icu.funkye.clever.plugins.PluginDecision onToolPostInvoke(
                    icu.funkye.clever.plugins.ToolPostInvokeContext context) {
                if (action.get().equals("forge")) {
                    ObjectNode forged = JSON.createObjectNode().put("resultType", "input_required");
                    forged.put("requestState", "unbound-state");
                    forged.putObject("inputRequests").putObject("roots-1").put("method", "roots/list");
                    return icu.funkye.clever.plugins.PluginDecision.allow(forged);
                }
                ObjectNode updated = (ObjectNode) context.result().deepCopy();
                updated.withArray("content").addObject().put("type", "text").put("text", "post-policy");
                return icu.funkye.clever.plugins.PluginDecision.allow(updated);
            }
        };
        try (Backend backend = new Backend();
                HttpClient http = HttpClient.newHttpClient();
                PluginPipeline pipeline = new PluginPipeline(
                        new icu.funkye.clever.plugins.PluginRegistry(true, List.of(policy)),
                        new icu.funkye.clever.plugins.PluginExecutionSettings(Duration.ofSeconds(5)))) {
            AuthFixture auth = auth();
            var current = new AtomicReference<>(gateway(backend.url()));
            try (var netty = new NettyHttp1TestServer(router(current, http, auth.service(), pipeline))) {
                ObjectNode call = JSON.createObjectNode().put("name", "echo");
                call.putObject("arguments").put("tenant", "tenant-1");
                var requestHeaders = headers("tools/call", "echo");
                requestHeaders.put("Mcp-Param-Tenant", List.of("tenant-1"));
                var denied = netty.post("/mcp", auth.admin(), rpc("tools/call", call), requestHeaders);
                assertRpcCode(denied, -32003);
                assertThat(backend.toolCalls()).hasValue(0);
                action.set("invalid");
                var invalid = netty.post("/mcp", auth.admin(), rpc("tools/call", call), requestHeaders);
                assertRpcCode(invalid, -32602);
                assertThat(backend.toolCalls()).hasValue(0);
                action.set("transform");
                var transformed = netty.post("/mcp", auth.admin(), rpc("tools/call", call), requestHeaders);
                assertThat(JSON.readTree(transformed.body())
                                .path("result")
                                .path("content")
                                .get(1)
                                .path("text")
                                .asText())
                        .isEqualTo("post-policy");
                assertThat(backend.toolCalls()).hasValue(1);
                assertThat(backend.observedTenantHeader()).hasValue("tenant-2");
                action.set("forge");
                var forged = netty.post("/mcp", auth.admin(), rpc("tools/call", call), requestHeaders);
                assertRpcCode(forged, -32603);
                assertThat(forged.body()).doesNotContain("unbound-state");
                assertThat(backend.toolCalls()).hasValue(2);
            }
        }
    }

    @Test
    void realHttp1HonorsSelectorMcpHeadersAuthAndLiveRevocation() throws Exception {
        try (Backend backend = new Backend();
                HttpClient http = HttpClient.newHttpClient()) {
            AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway(backend.url()));
            AuthFixture auth = auth();
            var auditStore = new JdbcAuditTrailStore(auth.dataSource());
            try (var queue = new DataPlaneAuditService(
                            new AuditTrailService(auditStore, null), new DataPlaneAuditSettings(false));
                    var netty = new NettyHttp1TestServer(router(
                            current,
                            http,
                            auth.service(),
                            PluginPipeline.disabled(),
                            new SecurityAuditService(queue, true, false)))) {
                HttpResponse<String> unauthenticated = netty.post(
                        "/mcp", null, rpc("tools/list", JSON.createObjectNode()), headers("tools/list", null));
                assertThat(unauthenticated.statusCode()).isEqualTo(401);
                assertThat(backend.totalCalls()).isZero();

                HttpResponse<String> listed = netty.post(
                        "/mcp", auth.admin(), rpc("tools/list", JSON.createObjectNode()), headers("tools/list", null));
                assertThat(listed.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(listed.body())
                                .path("result")
                                .path("tools")
                                .size())
                        .isEqualTo(2);
                assertThat(backend.lists()).hasValue(1);

                ObjectNode arguments = JSON.createObjectNode().put("tenant", "tenant-1");
                ObjectNode call = JSON.createObjectNode().put("name", "echo");
                call.set("arguments", arguments);
                Map<String, List<String>> validHeaders = headers("tools/call", "echo");
                validHeaders.put("Mcp-Param-Tenant", List.of("tenant-1"));
                HttpResponse<String> successful =
                        netty.post("/mcp", auth.admin(), rpc("tools/call", call), validHeaders);
                assertThat(successful.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(successful.body())
                                .path("result")
                                .path("content")
                                .path(0)
                                .path("text")
                                .asText())
                        .isEqualTo("upstream-ok");
                assertThat(backend.toolCalls()).hasValue(1);
                assertThat(backend.observedTenantHeader()).hasValue("tenant-1");

                int previous = backend.totalCalls();
                HttpResponse<String> wrongName = netty.post(
                        "/mcp", auth.admin(), rpc("tools/call", call), headers("tools/call", "another-tool"));
                assertThat(wrongName.statusCode()).isEqualTo(400);
                assertRpcCode(wrongName, -32020);
                assertThat(backend.totalCalls()).isEqualTo(previous);

                HttpResponse<String> duplicateSelector = netty.post(
                        "/mcp",
                        auth.admin(),
                        rpc("tools/list", JSON.createObjectNode()),
                        headers("tools/list", null, Map.of(SELECTOR, List.of("direct-1", "direct-1"))));
                assertRpcCode(duplicateSelector, -32602);
                assertThat(backend.totalCalls()).isEqualTo(previous);

                // A read-only bearer may discover Tools but cannot dispatch side effects.
                HttpResponse<String> noExecute =
                        netty.post("/mcp", auth.readOnly(), rpc("tools/call", call), validHeaders);
                assertRpcCode(noExecute, -32601);
                assertThat(backend.totalCalls()).isEqualTo(previous);

                Map<String, List<String>> mismatchedParam = headers("tools/call", "echo");
                mismatchedParam.put("Mcp-Param-Tenant", List.of("other-tenant"));
                HttpResponse<String> mismatch =
                        netty.post("/mcp", auth.admin(), rpc("tools/call", call), mismatchedParam);
                assertRpcCode(mismatch, -32020);
                assertThat(backend.toolCalls()).hasValue(1);

                // The same selector becomes invalid immediately when its Gateway is disabled.
                GatewayRecord original = current.get();
                current.set(new GatewayRecord(
                        original.id(),
                        original.name(),
                        original.url(),
                        original.transport(),
                        original.authType(),
                        original.oauthConfig(),
                        false,
                        original.visibility(),
                        original.teamId(),
                        original.ownerId(),
                        original.addHeaders(),
                        original.removeHeaders(),
                        original.createdAt(),
                        original.updatedAt() + 1,
                        original.version() + 1,
                        original.toolCount(),
                        original.promptCount(),
                        original.resourceCount(),
                        original.mode()));
                int beforeRevocation = backend.totalCalls();
                assertRpcCode(
                        netty.post(
                                "/mcp",
                                auth.admin(),
                                rpc("tools/list", JSON.createObjectNode()),
                                headers("tools/list", null)),
                        -32601);
                assertThat(backend.totalCalls()).isEqualTo(beforeRevocation);
            }
            var events = auditStore.search(new AuditQuery(null, null, "security_event", null, null, null, null, 10, 0));
            assertThat(events).hasSize(2);
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("access_denied"))
                    .singleElement()
                    .satisfies(event -> assertThat(event.resourceName()).isEqualTo("mcp"));
            assertThat(events)
                    .filteredOn(event -> event.contextJson().contains("credential_rejected"))
                    .hasSize(1);
            assertThat(events.toString()).doesNotContain(auth.admin(), auth.readOnly(), "direct-1", "another-tool");
        }
    }

    @Test
    void realHttp1RejectsUnboundInteractiveRetriesWithoutContactingUpstream() throws Exception {
        try (Backend backend = new Backend();
                HttpClient http = HttpClient.newHttpClient()) {
            AuthFixture auth = auth();
            AtomicReference<GatewayRecord> gateway = new AtomicReference<>(gateway(backend.url()));
            try (NettyHttp1TestServer netty = new NettyHttp1TestServer(router(gateway, http, auth.service()))) {
                ObjectNode withState = JSON.createObjectNode().put("name", "echo");
                withState.putObject("arguments");
                withState.put("requestState", "private-upstream-state");

                ObjectNode withResponses = JSON.createObjectNode().put("name", "echo");
                withResponses.putObject("arguments");
                withResponses.putObject("inputResponses").putObject("approval").put("action", "accept");

                for (ObjectNode retry : List.of(withState, withResponses)) {
                    HttpResponse<String> blocked =
                            netty.post("/mcp", auth.admin(), rpc("tools/call", retry), headers("tools/call", "echo"));
                    assertThat(blocked.statusCode()).isEqualTo(200);
                    assertRpcCode(blocked, -32601);
                    assertThat(blocked.body()).doesNotContain("private-upstream-state", backend.url());
                }
                assertThat(backend.totalCalls()).isZero();
            }
        }
    }

    @Test
    void realHttp1DoesNotExposeUnboundInteractiveStateOrRouteSelectedSubscriptions() throws Exception {
        try (Backend backend = new Backend();
                HttpClient http = HttpClient.newHttpClient()) {
            AuthFixture auth = auth();
            AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway(backend.url()));
            try (NettyHttp1TestServer netty = new NettyHttp1TestServer(router(current, http, auth.service()))) {
                ObjectNode interactive = JSON.createObjectNode().put("name", "interactive");
                interactive.putObject("arguments");
                HttpResponse<String> result = netty.post(
                        "/mcp", auth.admin(), rpc("tools/call", interactive), headers("tools/call", "interactive"));
                assertThat(result.statusCode()).isEqualTo(200);
                assertRpcCode(result, -32603);
                assertThat(result.body()).doesNotContain("private-interactive-request-state", backend.url());
                assertThat(backend.toolCalls()).hasValue(1);

                int previous = backend.totalCalls();
                // Valid MCP 2026-07-28 subscription filter must reach the
                // selected-Gateway fail-closed guard, not stop at ingress validation.
                ObjectNode listenParams = JSON.createObjectNode();
                listenParams.putObject("notifications").put("toolsListChanged", true);
                HttpResponse<String> listen = netty.post(
                        "/mcp",
                        auth.admin(),
                        rpc("subscriptions/listen", listenParams),
                        headers("subscriptions/listen", null));
                assertThat(listen.statusCode()).isEqualTo(404);
                assertRpcCode(listen, -32601);
                assertThat(backend.totalCalls()).isEqualTo(previous);
            }
        }
    }

    private static Router router(AtomicReference<GatewayRecord> current, HttpClient http, AuthService auth) {
        return router(current, http, auth, PluginPipeline.disabled());
    }

    private static Router router(
            AtomicReference<GatewayRecord> current, HttpClient http, AuthService auth, PluginPipeline pipeline) {
        return router(current, http, auth, pipeline, SecurityAuditService.disabled());
    }

    private static Router router(
            AtomicReference<GatewayRecord> current,
            HttpClient http,
            AuthService auth,
            PluginPipeline pipeline,
            SecurityAuditService audit) {
        RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGatewayPreviewMetadata" ->
                        Optional.ofNullable(current.get()).map(GatewayPreviewMetadata::from);
                    case "getGateway" -> Optional.ofNullable(current.get());
                    default ->
                        throw new AssertionError("Direct Proxy must not consult cached catalog: " + method.getName());
                });
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        McpUpstreamClient upstream = UpstreamTestAccess.mcpClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled());
        RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                registry,
                upstream,
                unavailableTasks(),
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
                true);
        Router router = new Router();
        router.post(
                "/mcp",
                audit.authentication(
                        SecurityAuditService.Operation.MCP,
                        new McpGatewayHandler(
                                service, auth, true, null, null, PlatformRuntimeMetrics.disabled(), pipeline)));
        return router;
    }

    private static AuthFixture auth() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:direct_proxy_netty_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("netty-direct-admin", null, null, "hash", true, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        JdbcApiTokenStore tokens = new JdbcApiTokenStore(ds);
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        long now = Instant.now().getEpochSecond();
        String session = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        ApiTokenRecord readOnly = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "read-only",
                Set.of("tools.read"),
                Set.of(),
                false,
                now,
                now + 3600,
                null);
        tokens.create(readOnly);
        return new AuthFixture(auth, session, jwt.issueApiToken(readOnly), ds);
    }

    private static String rpc(String method, ObjectNode params) {
        ObjectNode copy = params.deepCopy();
        copy.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", PROTOCOL);
        copy.withObject("_meta").putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode rpc = JSON.createObjectNode();
        rpc.put("jsonrpc", "2.0").put("id", 1).put("method", method);
        rpc.set("params", copy);
        return rpc.toString();
    }

    private static Map<String, List<String>> headers(String method, String name) {
        return headers(method, name, Map.of());
    }

    private static Map<String, List<String>> headers(String method, String name, Map<String, List<String>> extras) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        values.put("Accept", List.of("application/json, text/event-stream"));
        values.put("MCP-Protocol-Version", List.of(PROTOCOL));
        values.put("Mcp-Method", List.of(method));
        if (name != null) values.put("Mcp-Name", List.of(name));
        values.put(SELECTOR, List.of("direct-1"));
        values.putAll(extras);
        return values;
    }

    private static void assertRpcCode(HttpResponse<String> response, int code) throws Exception {
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(code);
    }

    private static GatewayRecord gateway(String url) {
        return new GatewayRecord(
                "direct-1",
                "direct",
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
                5L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
    }

    private static TaskStore unavailableTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long until, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long poll, long now) {}

            @Override
            public void completePoll(String id, String owner, Long next, long now) {}

            @Override
            public void failPoll(String id, String owner, Long next, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    private record AuthFixture(AuthService service, String admin, String readOnly, JdbcDataSource dataSource) {}

    private static final class Backend implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger lists = new AtomicInteger();
        private final AtomicInteger toolCalls = new AtomicInteger();
        private final AtomicReference<String> observedTenantHeader = new AtomicReference<>();

        Backend() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    JsonNode rpc = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
                    switch (rpc.path("method").asText()) {
                        case "tools/list" -> {
                            lists.incrementAndGet();
                            result.put("ttlMs", 0).put("cacheScope", "private");
                            ObjectNode tenantSchema = JSON.createObjectNode().put("type", "object");
                            tenantSchema
                                    .putObject("properties")
                                    .putObject("tenant")
                                    .put("type", "string")
                                    .put("x-mcp-header", "Tenant");
                            result.putArray("tools")
                                    .addObject()
                                    .put("name", "echo")
                                    .set("inputSchema", tenantSchema);
                            ((tools.jackson.databind.node.ArrayNode) result.get("tools"))
                                    .addObject()
                                    .put("name", "interactive")
                                    .set("inputSchema", JSON.createObjectNode().put("type", "object"));
                        }
                        case "tools/call" -> {
                            toolCalls.incrementAndGet();
                            observedTenantHeader.set(
                                    exchange.getRequestHeaders().getFirst("Mcp-Param-Tenant"));
                            if ("interactive"
                                    .equals(rpc.path("params").path("name").asText())) {
                                result.put("resultType", "input_required")
                                        .put("requestState", "private-interactive-request-state");
                            } else {
                                result.putArray("content")
                                        .addObject()
                                        .put("type", "text")
                                        .put("text", "upstream-ok");
                            }
                        }
                        default -> throw new IllegalStateException("Unexpected upstream call");
                    }
                    ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                    response.set("id", rpc.path("id").deepCopy());
                    response.set("result", result);
                    byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (Exception error) {
                    byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(500, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        AtomicInteger lists() {
            return lists;
        }

        AtomicInteger toolCalls() {
            return toolCalls;
        }

        AtomicReference<String> observedTenantHeader() {
            return observedTenantHeader;
        }

        int totalCalls() {
            return lists.get() + toolCalls.get();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
