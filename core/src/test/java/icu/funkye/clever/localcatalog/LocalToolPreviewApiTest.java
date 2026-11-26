package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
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
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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

class LocalToolPreviewApiTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "local-tool-preview-test-jwt-secret-123456";

    @Test
    void previewHasSeparatePermissionAndNeverDispatchesOrLeaksSecrets() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:preview_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("preview-admin", null, null, "hash", true, List.of());
        UserRecord viewer = identities.createUser("preview-viewer", null, null, "hash", false, List.of());
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("tools.preview"))
                .isTrue();
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("tools.execute"))
                .isFalse();

        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String adminSession = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String viewerSession = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();

        AtomicInteger outbound = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/secret", exchange -> {
            try {
                outbound.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            String url = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/secret";
            LocalToolRecord publicTool = tool("public-tool", url, Visibility.PUBLIC, null, true);
            LocalToolRecord privateTool = tool("private-tool", url, Visibility.PRIVATE, admin.id(), true);
            LocalToolRecord inactive = tool("inactive-tool", url, Visibility.PUBLIC, null, false);
            LocalToolRecord namespaced = tool("namespace/tool", url, Visibility.PUBLIC, null, true);
            Map<String, LocalToolRecord> available = Map.of(
                    publicTool.name(),
                    publicTool,
                    privateTool.name(),
                    privateTool,
                    inactive.name(),
                    inactive,
                    namespaced.name(),
                    namespaced);
            LocalCatalogStore catalog = (LocalCatalogStore) Proxy.newProxyInstance(
                    LocalCatalogStore.class.getClassLoader(),
                    new Class<?>[] {LocalCatalogStore.class},
                    (proxy, method, args) -> {
                        if ("findToolByName".equals(method.getName())) {
                            return Optional.ofNullable(available.get((String) args[0]));
                        }
                        throw new AssertionError("Preview must not call catalog mutation: " + method.getName());
                    });

            Router disabled = new Router();
            new LocalToolPreviewApi(catalog, auth, false).register(disabled);
            assertThat(disabled.lookup("POST", "/tools/preview/public-tool")).isNull();
            assertThat(disabled.lookup("POST", "/v1/tools/preview/public-tool")).isNull();

            Router enabled = new Router();
            new LocalToolPreviewApi(catalog, auth, true).register(enabled);
            assertNoStore(call(enabled, "/tools/preview/public-tool", null, "{}"), 401);
            GatewayResponse badAuth = call(enabled, "/tools/preview/public-tool", "bad-token", "{}");
            assertNoStore(badAuth, 401);
            assertThat(badAuth.headers()).containsEntry("www-authenticate", "Bearer");
            assertNoStore(
                    call(enabled, "/tools/preview/private-tool", viewerSession, "{\"arguments\":{\"id\":3}}"), 404);
            assertNoStore(call(enabled, "/tools/preview/inactive-tool", adminSession, "{}"), 404);
            assertNoStore(call(enabled, "/tools/preview/unknown", adminSession, "{}"), 404);
            GatewayResponse unsupportedDirectProxy = callWithExtraHeaders(
                    enabled,
                    "/tools/preview/public-tool",
                    viewerSession,
                    "{\"arguments\":{\"id\":3}}",
                    Map.of("X-Context-Forge-Gateway-Id", List.of("private-upstream")));
            assertNoStore(unsupportedDirectProxy, 400);
            assertThat(JSON.readTree(unsupportedDirectProxy.body())
                            .path("detail")
                            .asText())
                    .isEqualTo("Direct gateway preview selection is unsupported");

            GatewayResponse valid =
                    call(enabled, "/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":3}}");
            assertNoStore(valid, 200);
            JsonNode preview = JSON.readTree(valid.body());
            assertThat(preview.path("validated").asBoolean()).isTrue();
            assertThat(preview.path("resolvedArguments").path("id").asInt()).isEqualTo(3);
            assertThat(preview.path("target").path("kind").asText()).isEqualTo("local");
            assertThat(preview.path("target").path("gatewayName").isNull()).isTrue();
            assertThat(preview.path("annotations").path("readOnlyHint").asBoolean())
                    .isTrue();
            assertThat(preview.path("preHooksRun").isEmpty()).isTrue();
            assertThat(preview.path("warnings").isEmpty()).isTrue();
            assertThat(new String(valid.body(), StandardCharsets.UTF_8))
                    .doesNotContain("very-secret", "bearer-secret", url);

            GatewayResponse alias =
                    call(enabled, "/v1/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":4}}");
            assertNoStore(alias, 200);
            assertThat(JSON.readTree(alias.body()).path("validated").asBoolean())
                    .isTrue();

            // ContextForge v1.0.11 serializes response models with camelCase aliases
            // on BOTH mounts. Status and body must agree for identical requests.
            GatewayResponse aliasSame =
                    call(enabled, "/v1/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":3}}");
            assertThat(JSON.readTree(aliasSame.body())).isEqualTo(preview);
            assertThat(preview.has("resolved_arguments")).isFalse();
            assertThat(preview.has("pre_hooks_run")).isFalse();
            assertThat(preview.path("target").has("gateway_name")).isFalse();
            assertThat(preview.size()).isEqualTo(6);

            RouteMatch namespacedRoute = enabled.lookup("POST", "/v1/tools/preview/namespace/tool");
            assertThat(namespacedRoute).isNotNull();
            assertThat(namespacedRoute.pathParams()).containsEntry("name", "namespace/tool");
            assertNoStore(
                    call(enabled, "/tools/preview/namespace/tool", viewerSession, "{\"arguments\":{\"id\":3}}"), 200);

            // Loopback HTTP exercises request parsing, route dispatch, JSON aliases,
            // no-store headers and body framing rather than only calling handlers.
            HttpResponse<String> onWire =
                    wireCall(enabled, "/v1/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":3}}");
            assertThat(onWire.statusCode()).isEqualTo(200);
            assertThat(onWire.headers().firstValue("cache-control")).contains("no-store");
            assertThat(onWire.headers().firstValue("content-type").orElse("")).startsWith("application/json");
            assertThat(JSON.readTree(onWire.body())).isEqualTo(preview);
            assertThat(wireCall(enabled, "/tools/preview/namespace/tool", viewerSession, "{\"arguments\":{\"id\":3}}")
                            .statusCode())
                    .isEqualTo(200);

            GatewayResponse invalidArgs =
                    call(enabled, "/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":0}}");
            assertNoStore(invalidArgs, 200);
            JsonNode invalidBody = JSON.readTree(invalidArgs.body());
            assertThat(invalidBody.path("validated").asBoolean()).isFalse();
            assertThat(invalidBody.path("warnings").get(0).path("code").asText())
                    .isEqualTo("invalid_arguments");

            GatewayResponse missingArgs = call(enabled, "/tools/preview/public-tool", viewerSession, "");
            assertNoStore(missingArgs, 200);
            assertThat(JSON.readTree(missingArgs.body()).path("validated").asBoolean())
                    .isFalse();
            // ContextForge accepts explicit JSON null the same as an omitted arguments field.
            GatewayResponse explicitNull =
                    call(enabled, "/tools/preview/public-tool", viewerSession, "{\"arguments\":null}");
            assertNoStore(explicitNull, 200);
            assertThat(JSON.readTree(explicitNull.body())
                            .path("resolvedArguments")
                            .isObject())
                    .isTrue();
            assertThat(JSON.readTree(explicitNull.body())
                            .path("resolvedArguments")
                            .isEmpty())
                    .isTrue();

            GatewayResponse privateOwner =
                    call(enabled, "/tools/preview/private-tool", adminSession, "{\"arguments\":{\"id\":5}}");
            assertNoStore(privateOwner, 200);
            assertThat(JSON.readTree(privateOwner.body()).path("validated").asBoolean())
                    .isTrue();

            for (String malformed : List.of(
                    "{\"arguments\":[1]}", "{\"arguments\":{},\"arguments\":{}}", "{\"arguments\":{}} true", "{")) {
                assertNoStore(call(enabled, "/tools/preview/public-tool", viewerSession, malformed), 400);
            }
            // Federated preview resolves ONLY the registered snapshot, never the
            // upstream endpoint. Scope both the Gateway and Tool, and reject
            // same-name ambiguity rather than selecting the first provider.
            GatewayRecord publicGateway = gateway("public-gateway", "safe-gateway", url, true, Visibility.PUBLIC, null);
            GatewayRecord privateGateway =
                    gateway("private-gateway", "private-gateway", url, true, Visibility.PRIVATE, admin.id());
            GatewayRecord disabledGateway =
                    gateway("disabled-gateway", "disabled-gateway", url, false, Visibility.PUBLIC, null);
            GatewayRecord secondGateway =
                    gateway("second-gateway", "another-gateway", url, true, Visibility.PUBLIC, null);

            ObjectNode appOnlyDescriptor = JSON.createObjectNode();
            appOnlyDescriptor
                    .putObject("extensionMetadata")
                    .putObject(McpAppsPolicy.EXTENSION_ID)
                    .putArray("visibility")
                    .add("app");
            JsonNode schema = publicTool.inputSchema();
            JsonNode annotations = publicTool.annotations();
            Map<String, List<ToolRecord>> remoteTools = Map.of(
                    "remote-tool",
                            List.of(remote(
                                    "remote-tool",
                                    publicGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null)),
                    "private-gateway-tool",
                            List.of(remote(
                                    "private-gateway-tool",
                                    privateGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null)),
                    "private-remote-tool",
                            List.of(remote(
                                    "private-remote-tool",
                                    publicGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    true,
                                    Visibility.PRIVATE,
                                    admin.id())),
                    "disabled-gateway-tool",
                            List.of(remote(
                                    "disabled-gateway-tool",
                                    disabledGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null)),
                    "disabled-remote-tool",
                            List.of(remote(
                                    "disabled-remote-tool",
                                    publicGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    false,
                                    Visibility.PUBLIC,
                                    null)),
                    "app-only-tool",
                            List.of(remote(
                                    "app-only-tool",
                                    publicGateway.id(),
                                    schema,
                                    annotations,
                                    appOnlyDescriptor,
                                    true,
                                    Visibility.PUBLIC,
                                    null)),
                    "public-tool",
                            List.of(remote(
                                    "public-tool",
                                    publicGateway.id(),
                                    schema,
                                    annotations,
                                    null,
                                    true,
                                    Visibility.PUBLIC,
                                    null)),
                    "ambiguous-remote",
                            List.of(
                                    remote(
                                            "ambiguous-remote",
                                            publicGateway.id(),
                                            schema,
                                            annotations,
                                            null,
                                            true,
                                            Visibility.PUBLIC,
                                            null),
                                    remote(
                                            "ambiguous-remote",
                                            secondGateway.id(),
                                            schema,
                                            annotations,
                                            null,
                                            true,
                                            Visibility.PUBLIC,
                                            null)));
            AtomicInteger registryReads = new AtomicInteger();
            AtomicInteger gatewayPointReads = new AtomicInteger();
            Map<String, GatewayRecord> gatewayRecords = Map.of(
                    publicGateway.id(),
                    publicGateway,
                    privateGateway.id(),
                    privateGateway,
                    disabledGateway.id(),
                    disabledGateway,
                    secondGateway.id(),
                    secondGateway);
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> {
                        registryReads.incrementAndGet();
                        return switch (method.getName()) {
                            case "listGateways" -> throw new AssertionError("Preview must not enumerate all Gateways");
                            case "getGatewayPreviewMetadata" -> {
                                gatewayPointReads.incrementAndGet();
                                yield Optional.ofNullable(gatewayRecords.get((String) args[0]))
                                        .map(icu.funkye.clever.registry.GatewayPreviewMetadata::from);
                            }
                            case "getGateway" ->
                                throw new AssertionError("Preview must not hydrate credential-bearing Gateway");
                            case "findToolsByName" -> remoteTools.getOrDefault((String) args[0], List.of());
                            default ->
                                throw new AssertionError(
                                        "Preview must never mutate or refresh the registry: " + method.getName());
                        };
                    });
            Router mixed = new Router();
            new LocalToolPreviewApi(catalog, registry, auth, new McpAppsPolicy(true), true).register(mixed);
            GatewayResponse federatedResult =
                    call(mixed, "/tools/preview/remote-tool", viewerSession, "{\"arguments\":{\"id\":7}}");
            assertNoStore(federatedResult, 200);
            JsonNode federatedBody = JSON.readTree(federatedResult.body());
            assertThat(federatedBody.path("target").path("kind").asText()).isEqualTo("federated");
            assertThat(federatedBody.path("target").path("gatewayName").asText())
                    .isEqualTo("safe-gateway");
            assertThat(federatedBody.path("validated").asBoolean()).isTrue();
            assertThat(federatedBody.path("resolvedArguments").path("id").asInt())
                    .isEqualTo(7);
            assertThat(federatedBody.path("preHooksRun").isEmpty()).isTrue();
            assertThat(new String(federatedResult.body(), StandardCharsets.UTF_8))
                    .doesNotContain(url, "very-secret", "bearer-secret", "private-gateway");

            assertNoStore(
                    call(mixed, "/tools/preview/private-gateway-tool", viewerSession, "{\"arguments\":{\"id\":7}}"),
                    404);
            assertNoStore(
                    call(mixed, "/tools/preview/private-remote-tool", viewerSession, "{\"arguments\":{\"id\":7}}"),
                    404);
            assertNoStore(
                    call(mixed, "/tools/preview/disabled-gateway-tool", adminSession, "{\"arguments\":{\"id\":7}}"),
                    404);
            int beforeHiddenTool = gatewayPointReads.get();
            assertNoStore(
                    call(mixed, "/tools/preview/disabled-remote-tool", adminSession, "{\"arguments\":{\"id\":7}}"),
                    404);
            // An inactive child Tool must not trigger any Gateway lookup.
            assertThat(gatewayPointReads).hasValue(beforeHiddenTool);
            assertNoStore(call(mixed, "/tools/preview/app-only-tool", adminSession, "{\"arguments\":{\"id\":7}}"), 404);
            assertNoStore(
                    call(mixed, "/tools/preview/private-gateway-tool", adminSession, "{\"arguments\":{\"id\":7}}"),
                    200);
            assertNoStore(
                    call(mixed, "/tools/preview/private-remote-tool", adminSession, "{\"arguments\":{\"id\":7}}"), 200);
            for (String ambiguous : List.of("public-tool", "ambiguous-remote")) {
                GatewayResponse conflict =
                        call(mixed, "/tools/preview/" + ambiguous, viewerSession, "{\"arguments\":{\"id\":7}}");
                assertNoStore(conflict, 400);
                assertThat(new String(conflict.body(), StandardCharsets.UTF_8))
                        .doesNotContain("safe-gateway", url, "very-secret", "bearer-secret");
            }
            GatewayResponse invalidRemote =
                    call(mixed, "/tools/preview/remote-tool", viewerSession, "{\"arguments\":{\"id\":0}}");
            assertNoStore(invalidRemote, 200);
            assertThat(JSON.readTree(invalidRemote.body()).path("validated").asBoolean())
                    .isFalse();
            // Server-scoped preview resolves only toolIds associated with that
            // Server. A global local+federated name conflict becomes unambiguous
            // when exactly one provider is actually associated with the Server.
            ServerRecord onlyLocal = server("vs-local", true, Visibility.PUBLIC, null, Set.of(publicTool.id()));
            ServerRecord onlyRemote =
                    server("vs-remote", true, Visibility.PUBLIC, null, Set.of("remote-public-tool-public-gateway"));
            ServerRecord both = server(
                    "vs-both",
                    true,
                    Visibility.PUBLIC,
                    null,
                    Set.of(publicTool.id(), "remote-public-tool-public-gateway"));
            ServerRecord unbound = server("vs-unbound", true, Visibility.PUBLIC, null, Set.of());
            ServerRecord privateServer =
                    server("vs-private", true, Visibility.PRIVATE, admin.id(), Set.of(publicTool.id()));
            ServerRecord disabledServer =
                    server("vs-disabled", false, Visibility.PUBLIC, null, Set.of(publicTool.id()));
            ServerRecord appOnlyServer =
                    server("vs-app-only", true, Visibility.PUBLIC, null, Set.of("remote-app-only-tool-public-gateway"));
            ServerRecord restrictedToolServer = server(
                    "vs-private-tool",
                    true,
                    Visibility.PUBLIC,
                    null,
                    Set.of("remote-private-remote-tool-public-gateway"));
            Map<String, ServerRecord> serverRecords = new java.util.LinkedHashMap<>();
            for (ServerRecord server : List.of(
                    onlyLocal,
                    onlyRemote,
                    both,
                    unbound,
                    privateServer,
                    disabledServer,
                    appOnlyServer,
                    restrictedToolServer)) {
                serverRecords.put(server.id(), server);
            }
            AtomicInteger serverReads = new AtomicInteger();
            ServerStore servers = (ServerStore) Proxy.newProxyInstance(
                    ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                        if ("get".equals(method.getName())) {
                            serverReads.incrementAndGet();
                            return Optional.ofNullable(serverRecords.get((String) args[0]));
                        }
                        throw new AssertionError("Preview must never mutate a virtual Server: " + method.getName());
                    });
            Router scopedDisabled = new Router();
            new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), false)
                    .register(scopedDisabled);
            assertThat(scopedDisabled.lookup("POST", "/servers/vs-local/tools/preview/public-tool"))
                    .isNull();

            Router scoped = new Router();
            new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), true).register(scoped);

            GatewayResponse localScoped = call(
                    scoped, "/servers/vs-local/tools/preview/public-tool", viewerSession, "{\"arguments\":{\"id\":2}}");
            assertNoStore(localScoped, 200);
            assertThat(JSON.readTree(localScoped.body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("local");
            GatewayResponse remoteScoped = call(
                    scoped,
                    "/servers/vs-remote/tools/preview/public-tool",
                    viewerSession,
                    "{\"arguments\":{\"id\":3}}");
            assertNoStore(remoteScoped, 200);
            assertThat(JSON.readTree(remoteScoped.body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("federated");
            assertThat(JSON.readTree(remoteScoped.body())
                            .path("target")
                            .path("gatewayName")
                            .asText())
                    .isEqualTo("safe-gateway");
            assertNoStore(
                    call(
                            scoped,
                            "/v1/servers/vs-remote/tools/preview/public-tool",
                            viewerSession,
                            "{\"arguments\":{\"id\":3}}"),
                    200);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-both/tools/preview/public-tool",
                            viewerSession,
                            "{\"arguments\":{\"id\":3}}"),
                    400);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-unbound/tools/preview/public-tool",
                            viewerSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/missing/tools/preview/public-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-private/tools/preview/public-tool",
                            viewerSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-private/tools/preview/public-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    200);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-disabled/tools/preview/public-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-app-only/tools/preview/app-only-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-private-tool/tools/preview/private-remote-tool",
                            viewerSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-private-tool/tools/preview/private-remote-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    200);
            assertNoStore(call(scoped, "/servers/vs-local/tools/preview/public-tool", null, "{}"), 401);
            // A normal pre-invoke plugin and a non-marker adapter advertising
            // tool_preview are never allowed to execute during preview.
            AtomicInteger unsafeHooks = new AtomicInteger();
            AtomicReference<Map<String, String>> capturedHeaders = new AtomicReference<>();
            CleverPlugin unsafe = new CleverPlugin() {
                @Override
                public String name() {
                    return "ordinary-dispatch";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PRE_INVOKE, PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
                    unsafeHooks.incrementAndGet();
                    return PluginDecision.allow(context.arguments());
                }
            };
            ToolPreviewSafePlugin trusted = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "safe-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    assertThat(context.toolName()).isEqualTo("public-tool");
                    assertThat(context.serverId()).isEqualTo("vs-remote");
                    ObjectNode changed = (ObjectNode) context.arguments().deepCopy();
                    changed.put("id", 0);
                    return PluginDecision.allow(changed);
                }

                @Override
                public PluginDecision onToolPreview(
                        ToolPreInvokeContext context, JsonNode config, Map<String, String> safeHeaders) {
                    capturedHeaders.set(safeHeaders);
                    return onToolPreview(context);
                }
            };
            try (PluginPipeline policy = new PluginPipeline(
                    new PluginRegistry(true, List.of(unsafe, trusted)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 4))) {
                Router previewWithHooks = new Router();
                new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), true, policy)
                        .register(previewWithHooks);
                GatewayResponse transformed = call(
                        previewWithHooks,
                        "/servers/vs-remote/tools/preview/public-tool",
                        viewerSession,
                        "{\"arguments\":{\"id\":3}}");
                assertNoStore(transformed, 200);
                JsonNode body = JSON.readTree(transformed.body());
                assertThat(body.path("validated").asBoolean()).isFalse();
                assertThat(body.path("resolvedArguments").path("id").asInt()).isZero();
                assertThat(body.path("preHooksRun").get(0).asText()).isEqualTo("safe-preview");
                assertThat(body.path("preHooksRun").size()).isEqualTo(1);
                assertThat(body.path("warnings").findValuesAsString("plugin")).containsExactly("ordinary-dispatch");
                assertThat(body.path("warnings").findValuesAsString("code"))
                        .contains("unsafe_hook_skipped", "invalid_arguments");
                assertThat(unsafeHooks).hasValue(0);
                assertThat(capturedHeaders.get()).isEmpty();
                GatewayResponse metadata = callWithExtraHeaders(
                        previewWithHooks,
                        "/servers/vs-remote/tools/preview/public-tool",
                        viewerSession,
                        "{\"arguments\":{\"id\":3}}",
                        Map.of(
                                "X-Request-Id", List.of("request-123"),
                                "X-Custom-Tenant", List.of("tenant-a"),
                                "Cookie", List.of("session=secret"),
                                "X-Api-Key", List.of("very-secret")));
                assertNoStore(metadata, 200);
                assertThat(capturedHeaders.get())
                        .hasSize(2)
                        .containsEntry("x-request-id", "request-123")
                        .containsEntry("x-custom-tenant", "tenant-a");
                assertThat(capturedHeaders.get()).doesNotContainKeys("authorization", "cookie", "x-api-key");
                assertThat(new String(metadata.body(), StandardCharsets.UTF_8))
                        .doesNotContain("session=secret", "very-secret");
            }

            ToolPreviewSafePlugin denied = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "preview-denial";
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
            try (PluginPipeline policy = new PluginPipeline(
                    new PluginRegistry(true, List.of(denied)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 2))) {
                Router previewWithDenial = new Router();
                new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), true, policy)
                        .register(previewWithDenial);
                GatewayResponse rejected = call(
                        previewWithDenial,
                        "/servers/vs-remote/tools/preview/public-tool",
                        viewerSession,
                        "{\"arguments\":{\"id\":3}}");
                assertNoStore(rejected, 403);
                assertThat(new String(rejected.body(), StandardCharsets.UTF_8))
                        .doesNotContain("private-denial-reason", "bearer-secret");
            }

            // A trusted preview plugin cannot turn a small valid request into
            // an unbounded response, regardless of schema validity. A string
            // that fits the node budget can still exceed 8 MiB when escaped.
            ToolPreviewSafePlugin oversizedEscaped = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "oversized-escaped-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    ObjectNode enlarged = JSON.createObjectNode().put("id", 3);
                    enlarged.put("secret-padding", "\"".repeat(ToolPreviewOutputBudget.MAX_RESPONSE_BYTES / 2 + 256));
                    return PluginDecision.allow(enlarged);
                }
            };
            try (PluginPipeline policy = new PluginPipeline(
                    new PluginRegistry(true, List.of(oversizedEscaped)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 2))) {
                Router previewWithOversized = new Router();
                new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), true, policy)
                        .register(previewWithOversized);
                GatewayResponse rejected = call(
                        previewWithOversized,
                        "/servers/vs-remote/tools/preview/public-tool",
                        viewerSession,
                        "{\"arguments\":{\"id\":3}}");
                assertNoStore(rejected, 413);
                assertThat(new String(rejected.body(), StandardCharsets.UTF_8))
                        .contains("Tool preview exceeds output size or complexity limit")
                        .doesNotContain("secret-padding", "bearer-secret", "very-secret");
                assertThat(rejected.body().length).isLessThan(256);
            }

            ToolPreviewSafePlugin deeplyNested = new ToolPreviewSafePlugin() {
                @Override
                public String name() {
                    return "deeply-nested-preview";
                }

                @Override
                public Set<PluginHook> hooks() {
                    return Set.of(PluginHook.TOOL_PREVIEW);
                }

                @Override
                public PluginDecision onToolPreview(ToolPreInvokeContext context) {
                    ObjectNode root = JSON.createObjectNode().put("id", 3);
                    ObjectNode cursor = root;
                    for (int depth = 0; depth <= ToolPreviewOutputBudget.MAX_JSON_DEPTH + 1; depth++) {
                        cursor = cursor.putObject("next");
                    }
                    return PluginDecision.allow(root);
                }
            };
            try (PluginPipeline policy = new PluginPipeline(
                    new PluginRegistry(true, List.of(deeplyNested)),
                    new PluginExecutionSettings(Duration.ofMillis(500), Duration.ofMillis(700), 2))) {
                Router previewWithDepth = new Router();
                new LocalToolPreviewApi(catalog, registry, servers, auth, new McpAppsPolicy(true), true, policy)
                        .register(previewWithDepth);
                assertNoStore(
                        call(
                                previewWithDepth,
                                "/servers/vs-remote/tools/preview/public-tool",
                                viewerSession,
                                "{\"arguments\":{\"id\":3}}"),
                        413);
            }
            assertThat(outbound).hasValue(0);

            // Every new request reads authoritative server state, so removal
            // of a Server or a child Tool association fails closed immediately.
            serverRecords.put(onlyLocal.id(), server("vs-local", true, Visibility.PUBLIC, null, Set.of()));
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-local/tools/preview/public-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            serverRecords.put(
                    onlyLocal.id(), server("vs-local", false, Visibility.PUBLIC, null, Set.of(publicTool.id())));
            assertNoStore(
                    call(
                            scoped,
                            "/servers/vs-local/tools/preview/public-tool",
                            adminSession,
                            "{\"arguments\":{\"id\":3}}"),
                    404);
            assertThat(serverReads.get()).isGreaterThan(0);

            // Workload Server grants are an independent restriction from the
            // human permissions; a workload with no Server grant cannot probe
            // a visible Server even if its role allows tools.preview.
            Principal workload = new Principal(
                    "workload-preview",
                    CredentialType.WORKLOAD_TOKEN,
                    Set.of("tools.preview", "servers.use"),
                    Map.of(),
                    Set.of(),
                    false,
                    null,
                    new WorkloadIdentity("workload-preview", WorkloadKind.AGENT, "preview-agent", Set.of("vs-remote")));
            assertThat(LocalToolPreviewApi.workloadAllowsServer(workload, "vs-remote"))
                    .isTrue();
            assertThat(LocalToolPreviewApi.workloadAllowsServer(workload, "vs-local"))
                    .isFalse();

            assertThat(registryReads.get()).isGreaterThan(0);
            assertThat(gatewayPointReads.get()).isGreaterThan(0);
            assertThat(outbound).hasValue(0);
        } finally {
            upstream.stop(0);
        }
    }

    private static LocalToolRecord tool(String name, String url, Visibility visibility, String ownerId, boolean enabled)
            throws Exception {
        JsonNode schema = JSON.readTree(
                """
                {"type":"object","required":["id"],"properties":{
                  "id":{"type":"integer","minimum":1}
                },"additionalProperties":false}
                """);
        ObjectNode headers = JSON.createObjectNode().put("x-custom-secret", "very-secret");
        ObjectNode auth = JSON.createObjectNode().put("token", "bearer-secret");
        ObjectNode annotations = JSON.createObjectNode().put("readOnlyHint", true);
        return new LocalToolRecord(
                "id-" + name,
                name,
                null,
                url,
                "POST",
                null,
                headers,
                schema,
                null,
                annotations,
                null,
                JSON.createArrayNode(),
                "bearer",
                auth,
                null,
                5_000L,
                null,
                null,
                JSON.createObjectNode(),
                JSON.createObjectNode(),
                true,
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                enabled,
                visibility,
                null,
                ownerId,
                1L,
                1L,
                0L);
    }

    private static ServerRecord server(
            String id, boolean enabled, Visibility visibility, String ownerId, Set<String> toolIds) {
        return new ServerRecord(
                id,
                "scope-" + id,
                null,
                null,
                List.of(),
                enabled,
                visibility,
                null,
                ownerId,
                toolIds,
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);
    }

    private static GatewayRecord gateway(
            String id, String name, String url, boolean enabled, Visibility visibility, String ownerId) {
        return new GatewayRecord(
                id,
                name,
                url,
                "streamable_http",
                "bearer",
                JSON.createObjectNode().put("token", "bearer-secret"),
                enabled,
                visibility,
                null,
                ownerId,
                Map.of("X-Secret", "very-secret"),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0);
    }

    private static ToolRecord remote(
            String name,
            String gatewayId,
            JsonNode schema,
            JsonNode annotations,
            JsonNode descriptor,
            boolean enabled,
            Visibility visibility,
            String ownerId) {
        return new ToolRecord(
                "remote-" + name + "-" + gatewayId,
                gatewayId,
                name,
                null,
                schema,
                null,
                annotations,
                null,
                descriptor,
                enabled,
                visibility,
                null,
                ownerId,
                1L,
                1L,
                0L);
    }

    private static GatewayResponse call(Router router, String path, String token, String body) throws Exception {
        return callWithExtraHeaders(router, path, token, body, Map.of());
    }

    private static GatewayResponse callWithExtraHeaders(
            Router router, String path, String token, String body, Map<String, List<String>> extraHeaders)
            throws Exception {
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        headers.put("content-type", List.of("application/json"));
        if (token != null) headers.put("authorization", List.of("Bearer " + token));
        headers.putAll(extraHeaders);
        RouteMatch match = router.lookup("POST", path);
        assertThat(match).isNotNull();
        GatewayRequest request =
                new GatewayRequest("POST", path, null, headers, body.getBytes(StandardCharsets.UTF_8), null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static HttpResponse<String> wireCall(Router router, String path, String token, String body)
            throws Exception {
        HttpServer inbound = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        inbound.createContext("/", exchange -> {
            try {
                RouteMatch match = router.lookup(
                        exchange.getRequestMethod(), exchange.getRequestURI().getPath());
                GatewayResponse response;
                if (match == null) {
                    response = GatewayResponse.json(404, "{\"detail\":\"not found\"}");
                } else {
                    GatewayRequest request = new GatewayRequest(
                            exchange.getRequestMethod(),
                            exchange.getRequestURI().getPath(),
                            exchange.getRequestURI().getRawQuery(),
                            exchange.getRequestHeaders(),
                            exchange.getRequestBody().readAllBytes(),
                            exchange.getRemoteAddress());
                    response = match.handler().handle(request.withPathParams(match.pathParams()));
                }
                response.headers().forEach(exchange.getResponseHeaders()::set);
                exchange.sendResponseHeaders(response.status(), response.body().length);
                exchange.getResponseBody().write(response.body());
            } catch (Exception failure) {
                byte[] error = "{\"detail\":\"loopback adapter error\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, error.length);
                exchange.getResponseBody().write(error);
            } finally {
                exchange.close();
            }
        });
        inbound.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + inbound.getAddress().getPort() + path))
                    .header("authorization", "Bearer " + token)
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } finally {
            inbound.stop(0);
        }
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }
}
