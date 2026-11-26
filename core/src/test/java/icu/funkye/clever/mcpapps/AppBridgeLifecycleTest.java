package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeLifecycleTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void stableInitializeNegotiatesProtocolAndMovesSessionToReady() throws Exception {
        Fixture fixture = fixture(true);
        Principal principal = principal(Set.of("resources.read", "tools.read", "tools.execute", "servers.use"));
        String appId = fixture.create(principal);

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2026-01-26")));
        JsonNode result = JSON.readTree(response.body()).path("result");

        assertThat(response.status()).isEqualTo(200);
        assertThat(result.path("protocolVersion").asText()).isEqualTo("2026-01-26");
        assertThat(result.path("hostInfo").path("name").asText()).isEqualTo("clever");
        assertThat(result.path("hostInfo").path("version").asText()).isEqualTo(icu.funkye.clever.CleverVersion.VERSION);
        assertThat(result.path("hostCapabilities").has("serverTools")).isTrue();
        assertThat(result.path("hostCapabilities").has("serverResources")).isTrue();
        assertThat(result.path("hostCapabilities").has("openLinks")).isFalse();
        assertThat(result.path("hostCapabilities").has("downloadFile")).isFalse();
        assertThat(result.path("hostCapabilities").has("message")).isFalse();
        assertThat(result.path("hostCapabilities").has("updateModelContext")).isFalse();
        assertThat(result.path("hostCapabilities").has("sampling")).isFalse();
        assertThat(result.path("hostContext").isObject()).isTrue();
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);
    }

    @Test
    void interactiveMethodsRequireCompletedHandshakeButPingDoesNot() throws Exception {
        Fixture fixture = fixture(false);
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = fixture.create(principal);

        GatewayResponse ping = fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{}}"));
        assertThat(ping.status()).isEqualTo(200);
        assertThat(JSON.readTree(ping.body()).path("result").isObject()).isTrue();

        assertNotInitialized(fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/list\",\"params\":{}}")));

        fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2026-01-26")));
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);
        assertNotInitialized(fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"resources/list\",\"params\":{}}")));

        GatewayResponse initialized = fixture.api.rpcAuthorized(rpc(
                appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(initialized.status()).isEqualTo(202);
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZED);

        GatewayResponse resources = fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"resources/list\",\"params\":{}}"));
        assertThat(resources.status()).isEqualTo(200);
        assertThat(JSON.readTree(resources.body()).path("result").path("resources"))
                .hasSize(1);
    }

    @Test
    void unknownVersionFallsBackToLatestLikeStableSdk() throws Exception {
        Fixture fixture = fixture(true);
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = fixture.create(principal);

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2099-12-31")));
        JsonNode result = JSON.readTree(response.body()).path("result");

        assertThat(response.status()).isEqualTo(200);
        assertThat(result.path("protocolVersion").asText()).isEqualTo(McpAppsPolicy.EXTENSION_VERSION);
        assertThat(result.path("hostCapabilities").has("serverResources")).isTrue();
        assertThat(result.path("hostCapabilities").has("serverTools")).isFalse();
    }

    @Test
    void toolCapabilityRequiresBothPermissionAndAppVisibleTool() throws Exception {
        Principal full = principal(Set.of("resources.read", "tools.read", "tools.execute", "servers.use"));

        Fixture noAppTool = fixture(false);
        String noToolSession = noAppTool.create(full);
        JsonNode noToolResult = JSON.readTree(noAppTool
                        .api
                        .rpcAuthorized(rpc(noToolSession, full, initialize("2026-01-26")))
                        .body())
                .path("result");
        assertThat(noToolResult.path("hostCapabilities").has("serverTools")).isFalse();

        Fixture hasAppTool = fixture(true);
        Principal readOnly = principal(Set.of("resources.read", "tools.read", "servers.use"));
        String readOnlySession = hasAppTool.create(readOnly);
        JsonNode readOnlyResult = JSON.readTree(hasAppTool
                        .api
                        .rpcAuthorized(rpc(readOnlySession, readOnly, initialize("2026-01-26")))
                        .body())
                .path("result");
        assertThat(readOnlyResult.path("hostCapabilities").has("serverTools")).isFalse();
    }

    @Test
    void initializedNotificationCannotSkipInitializeAndRejectsIds() throws Exception {
        Fixture fixture = fixture(false);
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = fixture.create(principal);

        GatewayResponse accepted = fixture.api.rpcAuthorized(rpc(
                appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(accepted.status()).isEqualTo(202);
        assertThat(accepted.body()).isEmpty();
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.CREATED);
        assertNotInitialized(fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"resources/list\",\"params\":{}}")));

        GatewayResponse invalid = fixture.api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(invalid.status()).isEqualTo(200);
        assertThat(JSON.readTree(invalid.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);
    }

    @Test
    void successfulInitializeRejectsReentryBeforeAndAfterCompletion() throws Exception {
        Fixture fixture = fixture(false);
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = fixture.create(principal);

        GatewayResponse first = fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2026-01-26")));
        assertThat(JSON.readTree(first.body()).has("result")).isTrue();
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);

        GatewayResponse duplicate = fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2026-01-26")));
        assertThat(JSON.readTree(duplicate.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);

        fixture.api.rpcAuthorized(rpc(
                appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        GatewayResponse reinitialize = fixture.api.rpcAuthorized(rpc(appId, principal, initialize("2026-01-26")));
        assertThat(JSON.readTree(reinitialize.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZED);
    }

    @Test
    void malformedInitializeFailsWithoutAdvancingLifecycle() throws Exception {
        Fixture fixture = fixture(true);
        Principal principal = principal(Set.of("resources.read", "tools.read", "tools.execute", "servers.use"));
        String appId = fixture.create(principal);
        String malformed = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\","
                + "\"params\":{\"protocolVersion\":\"2026-01-26\",\"appInfo\":{\"name\":\"view\"},"
                + "\"appCapabilities\":{}}}";

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(appId, principal, malformed));
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(response.status()).isEqualTo(200);
        assertThat(error.path("code").asInt()).isEqualTo(-32602);
        assertThat(error.path("message").asText()).contains("appInfo");
        assertThat(fixture.sessions.state(appId)).isEqualTo(AppBridgeLifecycleState.CREATED);
    }

    private static void assertNotInitialized(GatewayResponse response) throws Exception {
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(response.status()).isEqualTo(200);
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(error.path("message").asText()).contains("not initialized");
    }

    private static String initialize(String protocolVersion) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                + "\"protocolVersion\":\"" + protocolVersion + "\","
                + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                + "\"appCapabilities\":{}}}";
    }

    private static Fixture fixture(boolean appToolVisible) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore sessions = new InMemorySessionStore();
        AppBridgeSessionService sessionService = new AppBridgeSessionService(policy, sessions, Duration.ofMinutes(15));
        LifecycleScopedService scoped = new LifecycleScopedService(appToolVisible);
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(),
                policy,
                sessionService,
                ignored -> scoped,
                () -> NOW);
        return new Fixture(api, sessions);
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("user-1", CredentialType.API_TOKEN, permissions, Set.of(), false);
    }

    private static ServerStore serverStore() {
        ServerRecord server = new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "bootstrap",
                Set.of("tool-1"),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
        return new ServerStore() {
            @Override
            public List<ServerRecord> list() {
                return List.of(server);
            }

            @Override
            public Optional<ServerRecord> get(String id) {
                return server.id().equals(id) ? Optional.of(server) : Optional.empty();
            }

            @Override
            public ServerRecord create(ServerRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ServerRecord update(ServerRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }
        };
    }

    private static GatewayRequest createRequest(Principal principal) {
        return request(
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of(),
                principal);
    }

    private static GatewayRequest rpc(String appId, Principal principal, String body) {
        return request("/appbridge/sessions/" + appId + "/rpc", "host-1", body, Map.of("id", appId), principal);
    }

    private static GatewayRequest request(
            String path, String hostSessionId, String body, Map<String, String> pathParams, Principal principal) {
        return new GatewayRequest(
                        "POST",
                        path,
                        null,
                        Map.of("Mcp-Session-Id", List.of(hostSessionId)),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        pathParams)
                .withPrincipal(principal);
    }

    private record Fixture(AppBridgeApi api, InMemorySessionStore sessions) {
        String create(Principal principal) throws Exception {
            GatewayResponse created = api.createAuthorized(createRequest(principal));
            assertThat(created.status()).isEqualTo(201);
            String id = JSON.readTree(created.body()).path("appSessionId").asText();
            assertThat(sessions.state(id)).isEqualTo(AppBridgeLifecycleState.CREATED);
            return id;
        }
    }

    private static final class LifecycleScopedService implements AppBridgeScopedMcpService {
        private final boolean appToolVisible;

        private LifecycleScopedService(boolean appToolVisible) {
            this.appToolVisible = appToolVisible;
        }

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("name", "main")
                    .put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            descriptor.putObject("extensionMetadata").putObject(McpAppsPolicy.EXTENSION_ID);
            return JSON.createArrayNode().add(descriptor);
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            ArrayNode tools = JSON.createArrayNode();
            if (appToolVisible) {
                tools.addObject().put("name", "helper").putObject("inputSchema").put("type", "object");
            }
            return tools;
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            return JSON.createObjectNode().put("called", name);
        }

        private static JsonNode resource(String uri) {
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", uri);
            content.put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            content.put("text", "<html>app</html>");
            content.putObject("_meta").putObject("ui");
            return result;
        }
    }

    private static final class InMemorySessionStore implements AppBridgeSessionStore {
        private final Map<String, AppBridgeSession> values = new LinkedHashMap<>();

        @Override
        public synchronized AppBridgeSession create(AppBridgeSession session) {
            values.put(session.id(), session);
            return session;
        }

        @Override
        public synchronized Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            AppBridgeSession session = values.get(id);
            if (session == null
                    || session.expiresAt() <= now
                    || !session.principalSubject().equals(principalSubject)
                    || !session.mcpSessionId().equals(mcpSessionId)) return Optional.empty();
            return Optional.of(session);
        }

        @Override
        public synchronized boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            AppBridgeSession session = values.get(id);
            if (session == null
                    || session.expiresAt() <= now
                    || !session.principalSubject().equals(principalSubject)
                    || !session.mcpSessionId().equals(mcpSessionId)
                    || session.lifecycleState() != expected) return false;
            values.put(id, session.withLifecycleState(target));
            return true;
        }

        synchronized AppBridgeLifecycleState state(String id) {
            AppBridgeSession session = values.get(id);
            return session == null ? null : session.lifecycleState();
        }

        @Override
        public boolean deleteOwned(String id, String principalSubject) {
            return false;
        }

        @Override
        public int deleteExpired(long now, int limit) {
            return 0;
        }
    }
}
