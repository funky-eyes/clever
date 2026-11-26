package icu.funkye.clever.localcatalog;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.a2a.A2AMcpToolDescriptor;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcMcpToolProvider;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.plugins.PluginPipeline;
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

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LocalToolPreviewProjectedToolsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void a2aAndGrpcUseLiveSchemasButNeverDispatchAndHonorScopedCatalogs() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:preview_projected_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("preview-projection-admin", null, null, "hash", true, List.of());
        UserRecord viewer = identities.createUser("preview-projection-viewer", null, null, "hash", false, List.of());
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("tools.preview"))
                .isTrue();
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("tools.execute"))
                .isFalse();
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("a2a.read"))
                .isTrue();
        assertThat(identities.resolveSessionPrincipal(viewer.id(), null, false).hasPermission("grpc.read"))
                .isTrue();

        LocalJwtService jwt = new LocalJwtService(Optional.of("preview-projected-tools-jwt-secret-123456"));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String adminToken = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String viewerToken = sessions.issue(jwt, viewer.id(), null, viewer.version(), now, now + 3600)
                .token();

        AtomicInteger a2aNetworkCalls = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/agent", exchange -> {
            try {
                a2aNetworkCalls.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            String secretUrl = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/agent";
            A2AAgentRecord planner = agent("a2a-planner", "planner", secretUrl, true, Visibility.PUBLIC, null);
            A2AAgentRecord privateAgent =
                    agent("a2a-private", "private", secretUrl, true, Visibility.PRIVATE, admin.id());
            A2AAgentRecord disabledAgent = agent("a2a-disabled", "disabled", secretUrl, false, Visibility.PUBLIC, null);
            Map<String, A2AAgentRecord> agentRecords = Map.of(
                    planner.name(), planner, privateAgent.name(), privateAgent, disabledAgent.name(), disabledAgent);
            AtomicInteger agentReads = new AtomicInteger();
            A2AAgentStore agents = (A2AAgentStore) Proxy.newProxyInstance(
                    A2AAgentStore.class.getClassLoader(),
                    new Class<?>[] {A2AAgentStore.class},
                    (proxy, method, args) -> {
                        if ("findByName".equals(method.getName())) {
                            agentReads.incrementAndGet();
                            return Optional.ofNullable(agentRecords.get((String) args[0]));
                        }
                        throw new AssertionError(
                                "A2A preview must not mutate or refresh Agent state: " + method.getName());
                    });

            JsonNode input = JSON.readTree(
                    """
                    {"type":"object","required":["service"],"properties":{
                      "service":{"type":"string"}},"additionalProperties":false}
                    """);
            GrpcMethodDefinition unary = new GrpcMethodDefinition(
                    "grpc.health.v1.Health",
                    "Check",
                    "grpc.health.v1.Health.Check",
                    "grpc.health.v1.HealthCheckRequest",
                    "grpc.health.v1.HealthCheckResponse",
                    false,
                    false,
                    input,
                    JSON.createObjectNode());
            GrpcMethodDefinition streaming = new GrpcMethodDefinition(
                    "grpc.health.v1.Health",
                    "Watch",
                    "grpc.health.v1.Health.Watch",
                    "grpc.health.v1.HealthCheckRequest",
                    "grpc.health.v1.HealthCheckResponse",
                    false,
                    true,
                    input,
                    JSON.createObjectNode());
            GrpcServiceRecord publicGrpc = grpcService("grpc-public", "health", true, Visibility.PUBLIC, null);
            GrpcServiceRecord privateGrpc =
                    grpcService("grpc-private", "private-health", true, Visibility.PRIVATE, admin.id());
            String grpcName = GrpcMcpToolProvider.toolName(publicGrpc, unary);
            String privateGrpcName = GrpcMcpToolProvider.toolName(privateGrpc, unary);
            String streamingName = GrpcMcpToolProvider.toolName(publicGrpc, streaming);

            Map<String, GrpcDiscoverySnapshot> snapshots = new LinkedHashMap<>();
            snapshots.put(publicGrpc.id(), snapshot(publicGrpc, true, List.of(unary, streaming)));
            snapshots.put(privateGrpc.id(), snapshot(privateGrpc, true, List.of(unary)));
            AtomicReference<List<GrpcServiceRecord>> visibleGrpc =
                    new AtomicReference<>(List.of(publicGrpc, privateGrpc));
            AtomicInteger discoveryReads = new AtomicInteger();
            AtomicInteger grpcListReads = new AtomicInteger();
            AtomicInteger grpcGetReads = new AtomicInteger();
            AtomicInteger privateDiscoveryReads = new AtomicInteger();
            GrpcServiceStore grpcStore = (GrpcServiceStore) Proxy.newProxyInstance(
                    GrpcServiceStore.class.getClassLoader(),
                    new Class<?>[] {GrpcServiceStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "list" -> {
                            grpcListReads.incrementAndGet();
                            yield visibleGrpc.get();
                        }
                        case "get" -> {
                            grpcGetReads.incrementAndGet();
                            yield visibleGrpc.get().stream()
                                    .filter(service -> service.id().equals((String) args[0]))
                                    .findFirst();
                        }
                        case "discovery" -> {
                            discoveryReads.incrementAndGet();
                            if (privateGrpc.id().equals(args[0])) privateDiscoveryReads.incrementAndGet();
                            yield Optional.ofNullable(snapshots.get((String) args[0]));
                        }
                        default ->
                            throw new AssertionError(
                                    "gRPC preview must not refresh Reflection or mutate state: " + method.getName());
                    });
            AtomicInteger grpcRpcCalls = new AtomicInteger();
            GrpcMcpToolProvider grpcTools = new GrpcMcpToolProvider(grpcStore, (service, snap, method, args) -> {
                grpcRpcCalls.incrementAndGet();
                throw new AssertionError("gRPC unary invoked during Tool preview");
            });

            AtomicBoolean collisions = new AtomicBoolean(false);
            GatewayRecord gateway = new GatewayRecord(
                    "preview-gateway",
                    "safe-gateway",
                    secretUrl,
                    "streamable_http",
                    "bearer",
                    JSON.createObjectNode().put("token", "gateway-secret"),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of("X-Secret", "secret-header"),
                    List.of(),
                    1L,
                    1L,
                    0L,
                    0,
                    0,
                    0);
            ToolRecord collidingA2a = remote("federated-a2a", gateway.id(), "a2a_planner");
            ToolRecord collidingGrpc = remote("federated-grpc", gateway.id(), grpcName);
            RegistryStore registry = (RegistryStore) Proxy.newProxyInstance(
                    RegistryStore.class.getClassLoader(),
                    new Class<?>[] {RegistryStore.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "listGateways" -> throw new AssertionError("Preview must not list all Gateways");
                        case "getGatewayPreviewMetadata" ->
                            collisions.get() && gateway.id().equals(args[0])
                                    ? Optional.of(icu.funkye.clever.registry.GatewayPreviewMetadata.from(gateway))
                                    : Optional.empty();
                        case "getGateway" ->
                            throw new AssertionError("Preview must not hydrate credential-bearing Gateway");
                        case "findToolsByName" -> {
                            if (!collisions.get()) yield List.of();
                            String name = (String) args[0];
                            if ("a2a_planner".equals(name)) yield List.of(collidingA2a);
                            if (grpcName.equals(name)) yield List.of(collidingGrpc);
                            yield List.of();
                        }
                        default ->
                            throw new AssertionError("Preview must not mutate federated registry: " + method.getName());
                    });
            LocalCatalogStore local = (LocalCatalogStore) Proxy.newProxyInstance(
                    LocalCatalogStore.class.getClassLoader(),
                    new Class<?>[] {LocalCatalogStore.class},
                    (proxy, method, args) -> {
                        if ("findToolByName".equals(method.getName())) return Optional.empty();
                        throw new AssertionError("Local Tool execution or write attempted: " + method.getName());
                    });

            Map<String, ServerRecord> serverRecords = new LinkedHashMap<>();
            serverRecords.put("vs-a2a", server("vs-a2a", Set.of(), Set.of(planner.id()), Set.of()));
            serverRecords.put("vs-grpc", server("vs-grpc", Set.of(), Set.of(), Set.of(publicGrpc.id())));
            serverRecords.put("vs-empty", server("vs-empty", Set.of(), Set.of(), Set.of()));
            serverRecords.put(
                    "vs-wrong-kind",
                    server("vs-wrong-kind", Set.of(planner.id(), publicGrpc.id()), Set.of(), Set.of()));
            serverRecords.put(
                    "vs-a2a-federated", server("vs-a2a-federated", Set.of(collidingA2a.id()), Set.of(), Set.of()));
            serverRecords.put(
                    "vs-grpc-federated", server("vs-grpc-federated", Set.of(collidingGrpc.id()), Set.of(), Set.of()));
            ServerStore servers = (ServerStore) Proxy.newProxyInstance(
                    ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (proxy, method, args) -> {
                        if ("get".equals(method.getName())) {
                            return Optional.ofNullable(serverRecords.get((String) args[0]));
                        }
                        throw new AssertionError("Preview must not mutate Virtual Server state");
                    });

            Router disabled = new Router();
            new LocalToolPreviewApi(
                            local,
                            registry,
                            servers,
                            auth,
                            new McpAppsPolicy(false),
                            false,
                            PluginPipeline.disabled(),
                            agents,
                            grpcTools)
                    .register(disabled);
            assertThat(disabled.lookup("POST", "/tools/preview/a2a_planner")).isNull();

            Router router = new Router();
            new LocalToolPreviewApi(
                            local,
                            registry,
                            servers,
                            auth,
                            new McpAppsPolicy(false),
                            true,
                            PluginPipeline.disabled(),
                            agents,
                            grpcTools)
                    .register(router);

            GatewayResponse a2a = call(
                    router,
                    "/tools/preview/a2a_planner",
                    viewerToken,
                    "{\"arguments\":{\"params\":{\"query\":\"hello\"}}}");
            assertNoStore(a2a, 200);
            JsonNode a2aBody = JSON.readTree(a2a.body());
            assertThat(a2aBody.path("validated").asBoolean()).isTrue();
            assertThat(a2aBody.path("target").path("kind").asText()).isEqualTo("a2a");
            assertThat(a2aBody.path("target").path("gatewayName").isNull()).isTrue();
            assertThat(a2aBody.path("preHooksRun").isEmpty()).isTrue();
            assertThat(a2aBody.path("resolvedArguments")
                            .path("params")
                            .path("query")
                            .asText())
                    .isEqualTo("hello");
            assertThat(A2AMcpToolDescriptor.describe(planner)
                            .path("inputSchema")
                            .path("required")
                            .get(0)
                            .asText())
                    .isEqualTo("params");
            assertNoStore(
                    call(
                            router,
                            "/v1/tools/preview/a2a_planner",
                            viewerToken,
                            "{\"arguments\":{\"params\":[{\"message\":\"hello\"}]}}"),
                    200);

            JsonNode invalidA2a = JSON.readTree(
                    call(router, "/tools/preview/a2a_planner", viewerToken, "{\"arguments\":{\"params\":null}}")
                            .body());
            assertThat(invalidA2a.path("validated").asBoolean()).isFalse();
            assertThat(invalidA2a.path("warnings").get(0).path("code").asText()).isEqualTo("invalid_arguments");
            assertNoStore(
                    call(router, "/tools/preview/a2a_disabled", adminToken, "{\"arguments\":{\"params\":{}}}"), 404);
            assertNoStore(
                    call(router, "/tools/preview/a2a_private", viewerToken, "{\"arguments\":{\"params\":{}}}"), 404);
            assertNoStore(
                    call(router, "/tools/preview/a2a_private", adminToken, "{\"arguments\":{\"params\":{}}}"), 200);
            // Previewing A2A (or local/federated) tools must not scan gRPC
            // services or read any Reflection snapshot.
            assertThat(grpcListReads).hasValue(0);
            assertThat(grpcGetReads).hasValue(0);
            assertThat(discoveryReads).hasValue(0);

            GatewayResponse grpc = call(
                    router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":\"payments\"}}");
            assertNoStore(grpc, 200);
            JsonNode grpcBody = JSON.readTree(grpc.body());
            assertThat(grpcBody.path("validated").asBoolean()).isTrue();
            assertThat(grpcBody.path("target").path("kind").asText()).isEqualTo("grpc");
            assertThat(grpcBody.path("target").path("gatewayName").isNull()).isTrue();
            assertThat(grpcBody.path("resolvedArguments").path("service").asText())
                    .isEqualTo("payments");
            assertThat(grpcListReads).hasValue(1);
            assertThat(privateDiscoveryReads).hasValue(0);
            JsonNode invalidGrpc = JSON.readTree(
                    call(router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":17}}")
                            .body());
            assertThat(invalidGrpc.path("validated").asBoolean()).isFalse();
            assertNoStore(
                    call(router, "/tools/preview/" + streamingName, viewerToken, "{\"arguments\":{\"service\":\"x\"}}"),
                    404);
            assertNoStore(
                    call(
                            router,
                            "/tools/preview/" + privateGrpcName,
                            viewerToken,
                            "{\"arguments\":{\"service\":\"x\"}}"),
                    404);
            assertNoStore(
                    call(
                            router,
                            "/tools/preview/" + privateGrpcName,
                            adminToken,
                            "{\"arguments\":{\"service\":\"x\"}}"),
                    200);

            assertNoStore(
                    call(
                            router,
                            "/servers/vs-a2a/tools/preview/a2a_planner",
                            viewerToken,
                            "{\"arguments\":{\"params\":{}}}"),
                    200);
            int listReadsBeforeScoped = grpcListReads.get();
            int getReadsBeforeScoped = grpcGetReads.get();
            assertNoStore(
                    call(
                            router,
                            "/servers/vs-grpc/tools/preview/" + grpcName,
                            viewerToken,
                            "{\"arguments\":{\"service\":\"x\"}}"),
                    200);
            // A scoped lookup reads only the Server's associated Service IDs:
            // never enumerate the global gRPC catalog.
            assertThat(grpcListReads).hasValue(listReadsBeforeScoped);
            assertThat(grpcGetReads.get()).isGreaterThan(getReadsBeforeScoped);
            assertNoStore(
                    call(
                            router,
                            "/servers/vs-empty/tools/preview/a2a_planner",
                            viewerToken,
                            "{\"arguments\":{\"params\":{}}}"),
                    404);
            int getReadsBeforeEmptyScope = grpcGetReads.get();
            assertNoStore(
                    call(
                            router,
                            "/servers/vs-empty/tools/preview/" + grpcName,
                            viewerToken,
                            "{\"arguments\":{\"service\":\"x\"}}"),
                    404);
            assertThat(grpcGetReads).hasValue(getReadsBeforeEmptyScope);
            assertNoStore(
                    call(
                            router,
                            "/servers/vs-wrong-kind/tools/preview/a2a_planner",
                            viewerToken,
                            "{\"arguments\":{\"params\":{}}}"),
                    404);
            assertNoStore(
                    call(
                            router,
                            "/servers/vs-wrong-kind/tools/preview/" + grpcName,
                            viewerToken,
                            "{\"arguments\":{\"service\":\"x\"}}"),
                    404);

            collisions.set(true);
            assertNoStore(
                    call(router, "/tools/preview/a2a_planner", viewerToken, "{\"arguments\":{\"params\":{}}}"), 400);
            assertNoStore(
                    call(router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":\"x\"}}"),
                    400);
            assertThat(JSON.readTree(call(
                                            router,
                                            "/servers/vs-a2a/tools/preview/a2a_planner",
                                            viewerToken,
                                            "{\"arguments\":{\"params\":{}}}")
                                    .body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("a2a");
            assertThat(JSON.readTree(call(
                                            router,
                                            "/servers/vs-grpc/tools/preview/" + grpcName,
                                            viewerToken,
                                            "{\"arguments\":{\"service\":\"x\"}}")
                                    .body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("grpc");
            assertThat(JSON.readTree(call(
                                            router,
                                            "/servers/vs-a2a-federated/tools/preview/a2a_planner",
                                            viewerToken,
                                            "{\"arguments\":{\"params\":{}}}")
                                    .body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("federated");
            assertThat(JSON.readTree(call(
                                            router,
                                            "/servers/vs-grpc-federated/tools/preview/" + grpcName,
                                            viewerToken,
                                            "{\"arguments\":{\"service\":\"x\"}}")
                                    .body())
                            .path("target")
                            .path("kind")
                            .asText())
                    .isEqualTo("federated");
            collisions.set(false);

            snapshots.put(
                    publicGrpc.id(),
                    new GrpcDiscoverySnapshot(
                            publicGrpc.id(), publicGrpc.version() + 1, true, 1, List.of(unary), "old-secret", 1L));
            assertNoStore(
                    call(router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":\"x\"}}"),
                    404);
            snapshots.put(publicGrpc.id(), snapshot(publicGrpc, false, List.of(unary)));
            assertNoStore(
                    call(router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":\"x\"}}"),
                    404);
            snapshots.put(publicGrpc.id(), snapshot(publicGrpc, true, List.of(unary)));
            visibleGrpc.set(List.of(privateGrpc));
            assertNoStore(
                    call(router, "/tools/preview/" + grpcName, viewerToken, "{\"arguments\":{\"service\":\"x\"}}"),
                    404);

            assertThat(agentReads.get()).isGreaterThan(0);
            assertThat(discoveryReads.get()).isGreaterThan(0);
            assertThat(a2aNetworkCalls).hasValue(0);
            assertThat(grpcRpcCalls).hasValue(0);
            String exposed =
                    new String(a2a.body(), StandardCharsets.UTF_8) + new String(grpc.body(), StandardCharsets.UTF_8);
            assertThat(exposed)
                    .doesNotContain(
                            secretUrl,
                            "agent-token-secret",
                            "gateway-secret",
                            "metadata-token-secret",
                            "secret-descriptor");
        } finally {
            upstream.stop(0);
        }
    }

    private static A2AAgentRecord agent(
            String id, String name, String url, boolean enabled, Visibility visibility, String ownerId) {
        return new A2AAgentRecord(
                id,
                name,
                url,
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "bearer",
                JSON.createObjectNode().put("token", "agent-token-secret"),
                List.of(),
                1500L,
                enabled,
                visibility,
                null,
                ownerId,
                1L,
                1L,
                1L);
    }

    private static GrpcServiceRecord grpcService(
            String id, String name, boolean enabled, Visibility visibility, String ownerId) {
        return new GrpcServiceRecord(
                id,
                name,
                "127.0.0.1:55555",
                null,
                true,
                false,
                null,
                null,
                JSON.createObjectNode().put("authorization", "metadata-token-secret"),
                List.of(),
                1500L,
                8192L,
                enabled,
                visibility,
                null,
                ownerId,
                1L,
                1L,
                3L);
    }

    private static GrpcDiscoverySnapshot snapshot(
            GrpcServiceRecord service, boolean reachable, List<GrpcMethodDefinition> methods) {
        return new GrpcDiscoverySnapshot(
                service.id(), service.version(), reachable, 1, methods, "secret-descriptor", 1L);
    }

    private static ServerRecord server(String id, Set<String> toolIds, Set<String> a2aIds, Set<String> grpcIds) {
        return new ServerRecord(
                id,
                "preview-" + id,
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                toolIds,
                Set.of(),
                Set.of(),
                a2aIds,
                grpcIds,
                1L,
                1L,
                1L);
    }

    private static ToolRecord remote(String id, String gatewayId, String name) {
        return new ToolRecord(
                id,
                gatewayId,
                name,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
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
    }

    private static GatewayResponse call(Router router, String path, String bearer, String body) throws Exception {
        Map<String, List<String>> headers = bearer == null
                ? Map.of("content-type", List.of("application/json"))
                : Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + bearer));
        RouteMatch match = router.lookup("POST", path);
        assertThat(match).isNotNull();
        GatewayRequest request =
                new GatewayRequest("POST", path, null, headers, body.getBytes(StandardCharsets.UTF_8), null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }
}
