package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.plugins.ToolPreInvokeContext;
import icu.funkye.clever.plugins.ToolPreviewOutputBudget;
import icu.funkye.clever.plugins.ToolPreviewSafePlugin;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Socket-backed Tool Preview HTTP/1 acceptance checks using the production
 * Netty request pipeline, not the test-only JDK HttpServer as an ingress.
 */
class LocalToolPreviewNettyE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "netty-preview-test-jwt-secret-at-least-32-characters";
    private static final String VALID = """
            {"arguments":{"id":3}}
            """;
    private static final String PATH = "/tools/preview/public-tool";

    @Test
    void realNettyHttp1EnforcesAuthRbacVisibilityAliasesAndNoStoreWithoutDispatch() throws Exception {
        try (Fixture f = fixture()) {
            Router router = new Router();
            new LocalToolPreviewApi(f.catalog(), f.auth(), true).register(router);
            try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
                HttpResponse<String> successful = server.post(PATH, f.viewer(), VALID);
                assertNoStore(successful, 200);
                JsonNode data = JSON.readTree(successful.body());
                assertThat(data.path("validated").asBoolean()).isTrue();
                assertThat(data.path("resolvedArguments").path("id").asInt()).isEqualTo(3);
                assertThat(data.path("target").path("kind").asText()).isEqualTo("local");
                assertThat(data.path("target").path("gatewayName").isNull()).isTrue();
                assertThat(data.path("preHooksRun").isArray()).isTrue();
                assertThat(successful.headers().firstValue("content-length"))
                        .contains(Integer.toString(successful.body().getBytes(StandardCharsets.UTF_8).length));
                assertThat(data.has("resolved_arguments")).isFalse();
                assertThat(data.has("pre_hooks_run")).isFalse();
                assertThat(data.size()).isEqualTo(6);
                assertThat(successful.body()).doesNotContain(f.upstreamUrl(), "upstream-secret", "very-secret");

                HttpResponse<String> alias = server.post("/v1/tools/preview/public-tool", f.viewer(), VALID);
                assertNoStore(alias, 200);
                assertThat(JSON.readTree(alias.body())).isEqualTo(data);
                HttpResponse<String> namespaced = server.post("/v1/tools/preview/namespace/tool", f.viewer(), VALID);
                assertNoStore(namespaced, 200);
                assertThat(JSON.readTree(namespaced.body()).path("validated").asBoolean())
                        .isTrue();

                HttpResponse<String> missingIdentity = server.post(PATH, null, VALID);
                assertNoStore(missingIdentity, 401);
                assertThat(missingIdentity.headers().firstValue("www-authenticate"))
                        .contains("Bearer");
                assertNoStore(server.post(PATH, "invalid-token", VALID), 401);
                assertNoStore(server.post(PATH, f.readOnly(), VALID), 403);
                assertNoStore(server.post("/tools/preview/private-tool", f.viewer(), VALID), 404);
                assertNoStore(server.post("/tools/preview/inactive-tool", f.admin(), VALID), 404);
                assertNoStore(server.post("/tools/preview/not-found", f.viewer(), VALID), 404);
                assertNoStore(server.post("/tools/preview/private-tool", f.admin(), VALID), 200);

                HttpResponse<String> missingArgs = server.post(PATH, f.viewer(), "{\"arguments\":null}");
                assertNoStore(missingArgs, 200);
                assertThat(JSON.readTree(missingArgs.body())
                                .path("resolvedArguments")
                                .isEmpty())
                        .isTrue();
                assertThat(JSON.readTree(missingArgs.body()).path("validated").asBoolean())
                        .isFalse();

                HttpResponse<String> invalidSchema = server.post(PATH, f.viewer(), "{\"arguments\":{\"id\":0}}");
                assertNoStore(invalidSchema, 200);
                assertThat(JSON.readTree(invalidSchema.body()).path("validated").asBoolean())
                        .isFalse();
                assertNoStore(server.post(PATH, f.viewer(), "{"), 400);

                HttpResponse<String> directProxy = server.post(
                        PATH, f.viewer(), VALID, Map.of("X-Context-Forge-Gateway-Id", List.of("gateway-private")));
                assertNoStore(directProxy, 400);
                assertThat(JSON.readTree(directProxy.body()).path("detail").asText())
                        .isEqualTo("Direct gateway preview selection is unsupported");
                assertThat(directProxy.body()).doesNotContain(f.upstreamUrl(), "upstream-secret");
            }
            assertThat(f.upstreamCalls()).hasValue(0);
        }
    }

    @Test
    void realNettyHttp1DoesNotTrustHeadersOrRunLiveHooksDuringPreview() throws Exception {
        try (Fixture f = fixture()) {
            AtomicInteger liveCalls = new AtomicInteger();
            AtomicReference<Map<String, String>> observedHeaders = new AtomicReference<>();
            CleverPlugin live = new CleverPlugin() {
                @Override
                public String name() {
                    return "live-only";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    liveCalls.incrementAndGet();
                    throw new AssertionError("Live Tool hook must not run in preview");
                }
            };
            ToolPreviewSafePlugin preview = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "inspect-preview-headers";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    return PluginDecision.allow(context.arguments());
                }

                @Override
                public PluginDecision onToolPreview(
                        ToolPreInvokeContext context, JsonNode config, Map<String, String> headers) {
                    observedHeaders.set(headers);
                    return PluginDecision.allow(context.arguments());
                }
            };
            try (PluginPipeline policy = pipeline(live, preview)) {
                Router router = route(f, policy);
                try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
                    HttpResponse<String> response = server.post(
                            PATH,
                            f.viewer(),
                            VALID,
                            Map.of(
                                    "X-Request-Id", List.of("request-123"),
                                    "X-Custom-Tenant", List.of("tenant-other"),
                                    "Cookie", List.of("session=private-cookie"),
                                    "X-Api-Key", List.of("very-secret"),
                                    "X-Upstream-Authorization", List.of("Bearer upstream-secret")));
                    assertNoStore(response, 200);
                    assertThat(observedHeaders.get())
                            .containsOnlyKeys("x-request-id", "x-custom-tenant")
                            .containsEntry("x-request-id", "request-123")
                            .containsEntry("x-custom-tenant", "tenant-other");
                    assertThat(response.body()).doesNotContain("private-cookie", "upstream-secret", "very-secret");
                    JsonNode json = JSON.readTree(response.body());
                    assertThat(json.path("preHooksRun").get(0).asText()).isEqualTo("inspect-preview-headers");
                    assertThat(json.path("warnings").findValuesAsString("code")).contains("unsafe_hook_skipped");

                    // Duplicate fields must not become a first/last-value identity.
                    assertNoStore(
                            server.post(PATH, f.viewer(), VALID, Map.of("X-Request-Id", List.of("first", "second"))),
                            200);
                    assertThat(observedHeaders.get()).doesNotContainKey("x-request-id");

                    // Caller-supplied tenant hints never override private Tool RBAC.
                    assertNoStore(
                            server.post(
                                    "/tools/preview/private-tool",
                                    f.viewer(),
                                    VALID,
                                    Map.of("X-Custom-Tenant", List.of("administrator"))),
                            404);
                }
            }
            assertThat(liveCalls).hasValue(0);
            assertThat(f.upstreamCalls()).hasValue(0);
        }
    }

    @Test
    void realNettyHttp1EnforcesServerUseAndRechecksRemovedAssociation() throws Exception {
        try (Fixture f = fixture()) {
            AtomicReference<ServerRecord> authoritative = new AtomicReference<>(new ServerRecord(
                    "vs-public",
                    "scope-vs-public",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Set.of("tool-public-tool"),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    1L,
                    1L,
                    0L));
            ServerStore servers = (ServerStore) Proxy.newProxyInstance(
                    ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                        if ("get".equals(method.getName())) {
                            return Optional.ofNullable(authoritative.get());
                        }
                        throw new AssertionError("Preview must never mutate Server state: " + method.getName());
                    });
            Router router = new Router();
            new LocalToolPreviewApi(f.catalog(), null, servers, f.auth(), new McpAppsPolicy(false), true)
                    .register(router);
            try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
                assertNoStore(server.post(PATH, f.previewOnly(), VALID), 200);
                assertNoStore(server.post("/servers/vs-public/tools/preview/public-tool", f.previewOnly(), VALID), 403);
                assertNoStore(server.post("/v1/servers/vs-public/tools/preview/public-tool", f.viewer(), VALID), 200);
                authoritative.set(new ServerRecord(
                        "vs-public",
                        "scope-vs-public",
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
                        1L,
                        2L,
                        1L));
                assertNoStore(server.post("/servers/vs-public/tools/preview/public-tool", f.viewer(), VALID), 404);
                authoritative.set(null);
                assertNoStore(server.post("/servers/vs-public/tools/preview/public-tool", f.admin(), VALID), 404);
            }
            assertThat(f.upstreamCalls()).hasValue(0);
        }
    }

    @Test
    void realNettyHttp1MapsPluginDenialFailureAndBudgetToSafeResponses() throws Exception {
        try (Fixture f = fixture()) {
            ToolPreviewSafePlugin denied = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "denied-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    return PluginDecision.deny("private-denial-reason");
                }
            };
            HttpResponse<String> forbidden = withPolicy(f, denied);
            assertNoStore(forbidden, 403);
            assertThat(forbidden.body()).doesNotContain("private-denial-reason", "upstream-secret");

            ToolPreviewSafePlugin failed = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "failed-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    throw new IllegalStateException("private-plugin-stack-value");
                }
            };
            HttpResponse<String> unavailable = withPolicy(f, failed);
            assertNoStore(unavailable, 503);
            assertThat(unavailable.body())
                    .doesNotContain("private-plugin-stack-value", "failed-preview", "upstream-secret");

            ToolPreviewSafePlugin overBudget = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "deep-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    ObjectNode root = JSON.createObjectNode().put("id", 3);
                    ObjectNode node = root;
                    for (int i = 0; i <= ToolPreviewOutputBudget.MAX_JSON_DEPTH + 1; i++) {
                        node = node.putObject("next");
                    }
                    return PluginDecision.allow(root);
                }
            };
            HttpResponse<String> tooDeep = withPolicy(f, overBudget);
            assertNoStore(tooDeep, 413);
            assertThat(tooDeep.body())
                    .contains("Tool preview exceeds output size or complexity limit")
                    .doesNotContain("upstream-secret", "private-plugin-stack-value", "next");
            assertThat(tooDeep.body().length()).isLessThan(256);
            assertThat(f.upstreamCalls()).hasValue(0);
        }
    }

    @Test
    void realNettyFederatedPreviewReadsOnlyEligibleGatewayRowsAndNeverDispatches() throws Exception {
        try (Fixture f = fixture()) {
            GatewayRecord publicGateway =
                    gateway("public-gateway", "public-safe", f.upstreamUrl(), true, Visibility.PUBLIC, f.adminUserId());
            GatewayRecord privateGateway = gateway(
                    "private-gateway", "hidden-private", f.upstreamUrl(), true, Visibility.PRIVATE, f.adminUserId());
            GatewayRecord disabledGateway = gateway(
                    "disabled-gateway", "hidden-disabled", f.upstreamUrl(), false, Visibility.PUBLIC, f.adminUserId());
            Map<String, GatewayRecord> gateways = Map.of(
                    publicGateway.id(),
                    publicGateway,
                    privateGateway.id(),
                    privateGateway,
                    disabledGateway.id(),
                    disabledGateway);
            Map<String, List<ToolRecord>> namedTools = Map.of(
                    "remote-tool",
                            List.of(
                                    remote("r-public", "remote-tool", publicGateway.id(), true, Visibility.PUBLIC),
                                    remote("r-private", "remote-tool", privateGateway.id(), true, Visibility.PUBLIC)),
                    "hidden-gateway-tool",
                            List.of(remote(
                                    "r-hidden", "hidden-gateway-tool", privateGateway.id(), true, Visibility.PUBLIC)),
                    "hidden-child-tool",
                            List.of(remote(
                                    "r-hidden-child",
                                    "hidden-child-tool",
                                    publicGateway.id(),
                                    true,
                                    Visibility.PRIVATE)),
                    "disabled-gateway-tool",
                            List.of(remote(
                                    "r-disabled-gateway",
                                    "disabled-gateway-tool",
                                    disabledGateway.id(),
                                    true,
                                    Visibility.PUBLIC)),
                    "disabled-child-tool",
                            List.of(remote(
                                    "r-disabled-child",
                                    "disabled-child-tool",
                                    publicGateway.id(),
                                    false,
                                    Visibility.PUBLIC)),
                    "orphan-tool",
                            List.of(remote("r-orphan", "orphan-tool", "missing-gateway", true, Visibility.PUBLIC)),
                    "same-gateway",
                            List.of(
                                    remote("r-first", "same-gateway", publicGateway.id(), true, Visibility.PUBLIC),
                                    remote("r-second", "same-gateway", publicGateway.id(), true, Visibility.PUBLIC)));
            AtomicInteger getGatewayCalls = new AtomicInteger();
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "listGateways" ->
                            throw new AssertionError("Preview must never list unrelated tenant Gateways");
                        case "getGatewayPreviewMetadata" -> {
                            getGatewayCalls.incrementAndGet();
                            yield Optional.ofNullable(gateways.get((String) args[0]))
                                    .map(icu.funkye.clever.registry.GatewayPreviewMetadata::from);
                        }
                        case "getGateway" ->
                            throw new AssertionError(
                                    "Preview must not read OAuth tokens or credential-bearing Gateway");
                        case "findToolsByName" -> namedTools.getOrDefault((String) args[0], List.of());
                        default ->
                            throw new AssertionError(
                                    "Preview must never mutate or refresh registries: " + method.getName());
                    });
            Router router = new Router();
            new LocalToolPreviewApi(f.catalog(), registry, f.auth(), new McpAppsPolicy(false), true).register(router);
            try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
                HttpResponse<String> visible = server.post("/tools/preview/remote-tool", f.viewer(), VALID);
                assertNoStore(visible, 200);
                JsonNode json = JSON.readTree(visible.body());
                assertThat(json.path("target").path("kind").asText()).isEqualTo("federated");
                assertThat(json.path("target").path("gatewayName").asText()).isEqualTo("public-safe");
                assertThat(visible.body())
                        .doesNotContain(f.upstreamUrl(), "hidden-private", "upstream-secret", "very-secret");

                // The administrator owns the private Gateway in this fixture, so both
                // candidates are visible and must produce ambiguity. PRIVATE
                // remains owner-scoped even for an unrelated administrator.
                assertNoStore(server.post("/tools/preview/remote-tool", f.admin(), VALID), 400);
                assertNoStore(server.post("/tools/preview/hidden-gateway-tool", f.viewer(), VALID), 404);

                int beforeRestrictedTool = getGatewayCalls.get();
                assertNoStore(server.post("/tools/preview/hidden-child-tool", f.viewer(), VALID), 404);
                assertThat(getGatewayCalls).hasValue(beforeRestrictedTool);

                assertNoStore(server.post("/tools/preview/disabled-gateway-tool", f.viewer(), VALID), 404);
                int beforeDisabledChild = getGatewayCalls.get();
                assertNoStore(server.post("/tools/preview/disabled-child-tool", f.viewer(), VALID), 404);
                assertThat(getGatewayCalls).hasValue(beforeDisabledChild);

                assertNoStore(server.post("/tools/preview/orphan-tool", f.viewer(), VALID), 404);
                int beforeNoMatch = getGatewayCalls.get();
                assertNoStore(server.post("/tools/preview/nonexistent", f.viewer(), VALID), 404);
                assertThat(getGatewayCalls).hasValue(beforeNoMatch);

                int beforeCollision = getGatewayCalls.get();
                assertNoStore(server.post("/tools/preview/same-gateway", f.viewer(), VALID), 400);
                assertThat(getGatewayCalls.get() - beforeCollision).isEqualTo(1);

                int beforeRejected = getGatewayCalls.get();
                assertNoStore(server.post("/tools/preview/remote-tool", f.readOnly(), VALID), 403);
                assertNoStore(
                        server.post(
                                "/tools/preview/remote-tool",
                                f.viewer(),
                                VALID,
                                Map.of("X-Context-Forge-Gateway-Id", List.of("public-gateway"))),
                        400);
                assertThat(getGatewayCalls).hasValue(beforeRejected);
            }
            assertThat(getGatewayCalls.get()).isPositive();
            assertThat(f.upstreamCalls()).hasValue(0);
        }
    }

    private static GatewayRecord gateway(
            String id, String name, String url, boolean enabled, Visibility visibility, String ownerId) {
        return new GatewayRecord(
                id,
                name,
                url,
                "streamable-http",
                "open",
                null,
                enabled,
                visibility,
                null,
                ownerId,
                Map.of("X-Upstream-Secret", "secret-should-not-be-read"),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
    }

    private static ToolRecord remote(String id, String name, String gatewayId, boolean enabled, Visibility visibility) {
        return new ToolRecord(
                id,
                gatewayId,
                name,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                enabled,
                visibility,
                null,
                "netty-preview-admin",
                1L,
                1L,
                0L);
    }

    private static HttpResponse<String> withPolicy(Fixture f, ToolPreviewSafePlugin plugin) throws Exception {
        try (PluginPipeline pipeline = pipeline(plugin)) {
            Router router = route(f, pipeline);
            try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
                return server.post(PATH, f.viewer(), VALID);
            }
        }
    }

    private static PluginPipeline pipeline(CleverPlugin... plugins) {
        return new PluginPipeline(
                new PluginRegistry(true, List.of(plugins)),
                new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 2));
    }

    private static Router route(Fixture f, PluginPipeline pipeline) {
        Router router = new Router();
        new LocalToolPreviewApi(f.catalog(), null, null, f.auth(), new McpAppsPolicy(false), true, pipeline)
                .register(router);
        return router;
    }

    private static void assertNoStore(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("cache-control")).contains("no-store");
        assertThat(response.headers().firstValue("pragma")).contains("no-cache");
        assertThat(response.headers().firstValue("content-type").orElse("")).startsWith("application/json");
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:preview_netty_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("netty-preview-admin", null, null, "hash", true, List.of());
        UserRecord viewer = identities.createUser("netty-preview-viewer", null, null, "hash", false, List.of());
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("tools.preview"))
                .isTrue();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        JdbcApiTokenStore tokens = new JdbcApiTokenStore(ds);
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        long now = Instant.now().getEpochSecond();
        String adminSession = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String viewerSession = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();
        String readOnlyToken = issueApiToken(tokens, jwt, viewer, "read-only", Set.of("tools.read"), now);
        String previewOnlyToken = issueApiToken(tokens, jwt, viewer, "preview-only", Set.of("tools.preview"), now);

        AtomicInteger upstreamCalls = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/secret", exchange -> {
            try {
                upstreamCalls.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            String upstreamUrl = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/secret";
            LocalToolRecord publicTool = tool("public-tool", upstreamUrl, Visibility.PUBLIC, null, true);
            LocalToolRecord namespace = tool("namespace/tool", upstreamUrl, Visibility.PUBLIC, null, true);
            LocalToolRecord privateTool = tool("private-tool", upstreamUrl, Visibility.PRIVATE, admin.id(), true);
            LocalToolRecord inactive = tool("inactive-tool", upstreamUrl, Visibility.PUBLIC, null, false);
            Map<String, LocalToolRecord> available = Map.of(
                    publicTool.name(),
                    publicTool,
                    namespace.name(),
                    namespace,
                    privateTool.name(),
                    privateTool,
                    inactive.name(),
                    inactive);
            LocalCatalogStore catalog = (LocalCatalogStore) Proxy.newProxyInstance(
                    LocalCatalogStore.class.getClassLoader(),
                    new Class<?>[] {LocalCatalogStore.class},
                    (proxy, method, args) -> {
                        if ("findToolByName".equals(method.getName())) {
                            return Optional.ofNullable(available.get((String) args[0]));
                        }
                        throw new AssertionError("Preview must not mutate or dispatch: " + method.getName());
                    });
            return new Fixture(
                    auth,
                    catalog,
                    adminSession,
                    viewerSession,
                    admin.id(),
                    readOnlyToken,
                    previewOnlyToken,
                    upstream,
                    upstreamCalls,
                    upstreamUrl);
        } catch (Exception failure) {
            upstream.stop(0);
            throw failure;
        }
    }

    private static String issueApiToken(
            JdbcApiTokenStore store,
            LocalJwtService jwt,
            UserRecord user,
            String name,
            Set<String> permissions,
            long now)
            throws Exception {
        ApiTokenRecord record = new ApiTokenRecord(
                UUID.randomUUID().toString(), user.id(), name, permissions, Set.of(), false, now, now + 3600, null);
        store.create(record);
        return jwt.issueApiToken(record);
    }

    private static LocalToolRecord tool(String name, String url, Visibility visibility, String owner, boolean enabled)
            throws Exception {
        JsonNode inputSchema = JSON.readTree(
                """
                {"type":"object","required":["id"],
                 "properties":{"id":{"type":"integer","minimum":1}},
                 "additionalProperties":false}
                """);
        return new LocalToolRecord(
                "tool-" + name.replace("/", "-"),
                name,
                null,
                url,
                "POST",
                null,
                JSON.createObjectNode().put("x-internal-secret", "very-secret"),
                inputSchema,
                null,
                JSON.createObjectNode().put("readOnlyHint", true),
                null,
                JSON.createArrayNode(),
                "bearer",
                JSON.createObjectNode().put("token", "upstream-secret"),
                null,
                5_000L,
                enabled,
                visibility,
                null,
                owner,
                1L,
                1L,
                0L);
    }

    private record Fixture(
            AuthService auth,
            LocalCatalogStore catalog,
            String admin,
            String viewer,
            String adminUserId,
            String readOnly,
            String previewOnly,
            HttpServer upstream,
            AtomicInteger upstreamCalls,
            String upstreamUrl)
            implements AutoCloseable {
        @Override
        public void close() {
            upstream.stop(0);
        }
    }
}
