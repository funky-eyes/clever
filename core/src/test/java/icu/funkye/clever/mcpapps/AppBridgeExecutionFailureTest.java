package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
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

class AppBridgeExecutionFailureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void sessionCreationTreatsScopedResourceValidationFailureAsServerError() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        scoped.failRead = true;
        AppBridgeApi api = api(sessions, scoped);

        GatewayResponse response = api.createAuthorized(createRequest());

        assertThat(response.status()).isEqualTo(500);
        assertThat(JSON.readTree(response.body()).path("detail").asText())
                .isEqualTo("AppBridge resource execution failed");
        assertThat(sessions.values).isEmpty();
    }

    @Test
    void sessionCreationMapsPluginTimeoutToGatewayTimeout() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        scoped.mcpFailure = new McpServiceException(-32004, "Plugin policy timed out");
        AppBridgeApi api = api(sessions, scoped);

        GatewayResponse response = api.createAuthorized(createRequest());

        assertThat(response.status()).isEqualTo(504);
        assertThat(JSON.readTree(response.body()).path("detail").asText())
                .isEqualTo("AppBridge resource execution failed");
        assertThat(sessions.values).isEmpty();
    }

    @Test
    void sessionCreationMapsDiscoveryPermissionDenialWithoutReadingOrPersisting() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        scoped.listFailure = new McpServiceException(-32003, "resource discovery denied");
        AppBridgeApi api = api(sessions, scoped);

        GatewayResponse response = api.createAuthorized(createRequest());

        assertThat(response.status()).isEqualTo(403);
        assertThat(JSON.readTree(response.body()).path("detail").asText()).isEqualTo("resource discovery denied");
        assertThat(scoped.readCalls).isZero();
        assertThat(sessions.values).isEmpty();
    }

    @Test
    void sessionCreationMapsDiscoveryTimeoutWithoutLeakingProviderDetail() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        scoped.listFailure = new McpServiceException(-32004, "internal upstream timeout host=secret.internal");
        AppBridgeApi api = api(sessions, scoped);

        GatewayResponse response = api.createAuthorized(createRequest());

        assertThat(response.status()).isEqualTo(504);
        assertThat(JSON.readTree(response.body()).path("detail").asText())
                .isEqualTo("AppBridge resource discovery failed");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("secret.internal");
        assertThat(scoped.readCalls).isZero();
        assertThat(sessions.values).isEmpty();
    }

    @Test
    void resourceRpcTreatsScopedValidationFailureAsInternalJsonRpcError() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        AppBridgeApi api = api(sessions, scoped);
        String appId = createInitialized(api);

        scoped.failRead = true;
        GatewayResponse response = api.rpcAuthorized(rpcRequest(appId));
        JsonNode body = JSON.readTree(response.body());

        assertThat(response.status()).isEqualTo(200);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(body.path("error").path("message").asText()).isEqualTo("AppBridge execution failed");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("malformed scoped resource");
    }

    private static String createInitialized(AppBridgeApi api) throws Exception {
        GatewayResponse created = api.createAuthorized(createRequest());
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        GatewayResponse initialize = api.rpcAuthorized(rpcBody(
                appId,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2026-01-26\","
                        + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                        + "\"appCapabilities\":{}}}"));
        assertThat(initialize.status()).isEqualTo(200);
        assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
        GatewayResponse initialized = api.rpcAuthorized(
                rpcBody(appId, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(initialized.status()).isEqualTo(202);
        return appId;
    }

    private static AppBridgeApi api(InMemorySessionStore store, FailingScopedService scoped) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        ServerRecord server = server();
        ServerStore servers = new ServerStore() {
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
        return new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, policy, sessions, ignored -> scoped);
    }

    private static GatewayRequest createRequest() {
        String body = "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}";
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(Principal.bootstrap());
    }

    private static GatewayRequest rpcRequest(String appId) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"r1\",\"method\":\"resources/read\","
                + "\"params\":{\"uri\":\"ui://widgets/main\"}}";
        return rpcBody(appId, body);
    }

    private static GatewayRequest rpcBody(String appId, String body) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/" + appId + "/rpc",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        Map.of("id", appId))
                .withPrincipal(Principal.bootstrap());
    }

    private static ServerRecord server() {
        return new ServerRecord(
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
    }

    private static final class FailingScopedService implements AppBridgeScopedMcpService {
        boolean failRead;
        int readCalls;
        McpServiceException mcpFailure;
        McpServiceException listFailure;

        @Override
        public ArrayNode listResources(GatewayRequest request) throws Exception {
            if (listFailure != null) throw listFailure;
            ObjectNode extension = JSON.createObjectNode();
            extension
                    .putObject(McpAppsPolicy.EXTENSION_ID)
                    .putObject("csp")
                    .putArray("resourceDomains")
                    .add("https://static.example.com");
            ((ObjectNode) extension.path(McpAppsPolicy.EXTENSION_ID))
                    .putArray("sandbox")
                    .add("allow-scripts");
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("mimeType", "text/html;profile=mcp-app");
            descriptor.set("extensionMetadata", extension);
            return JSON.createArrayNode().add(descriptor);
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
            readCalls++;
            if (mcpFailure != null) throw mcpFailure;
            if (failRead) throw new IllegalArgumentException("malformed scoped resource");
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents")
                    .addObject()
                    .put("uri", uri)
                    .put("mimeType", "text/html;profile=mcp-app")
                    .put("text", "<html>ok</html>");
            ObjectNode ui = content.putObject("_meta").putObject("ui");
            ui.putObject("csp").putArray("resourceDomains").add("https://static.example.com");
            ui.putArray("sandbox").add("allow-scripts");
            return result;
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            return JSON.createObjectNode().put("called", name);
        }
    }

    private static final class InMemorySessionStore implements AppBridgeSessionStore {
        final Map<String, AppBridgeSession> values = new LinkedHashMap<>();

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
