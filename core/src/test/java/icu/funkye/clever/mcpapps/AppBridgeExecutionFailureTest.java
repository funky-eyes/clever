package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AppBridgeExecutionFailureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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
    void resourceRpcTreatsScopedValidationFailureAsInternalJsonRpcError() throws Exception {
        InMemorySessionStore sessions = new InMemorySessionStore();
        FailingScopedService scoped = new FailingScopedService();
        AppBridgeApi api = api(sessions, scoped);
        GatewayResponse created = api.createAuthorized(createRequest());
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();

        scoped.failRead = true;
        GatewayResponse response = api.rpcAuthorized(rpcRequest(appId));
        JsonNode body = JSON.readTree(response.body());

        assertThat(response.status()).isEqualTo(200);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(body.path("error").path("message").asText()).isEqualTo("AppBridge execution failed");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("malformed scoped resource");
    }

    private static AppBridgeApi api(InMemorySessionStore store, FailingScopedService scoped) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        ServerRecord server = server();
        ServerStore servers = new ServerStore() {
            @Override public List<ServerRecord> list() { return List.of(server); }
            @Override public Optional<ServerRecord> get(String id) {
                return server.id().equals(id) ? Optional.of(server) : Optional.empty();
            }
            @Override public ServerRecord create(ServerRecord value) { throw new UnsupportedOperationException(); }
            @Override public ServerRecord update(ServerRecord value) { throw new UnsupportedOperationException(); }
            @Override public boolean delete(String id) { return false; }
        };
        return new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, policy, sessions, ignored -> scoped);
    }

    private static GatewayRequest createRequest() {
        String body = "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}";
        return new GatewayRequest("POST", "/appbridge/sessions", null,
                Map.of("Mcp-Session-Id", List.of("host-1")),
                body.getBytes(StandardCharsets.UTF_8), new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(Principal.bootstrap());
    }

    private static GatewayRequest rpcRequest(String appId) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"r1\",\"method\":\"resources/read\","
                + "\"params\":{\"uri\":\"ui://widgets/main\"}}";
        return new GatewayRequest("POST", "/appbridge/sessions/" + appId + "/rpc", null,
                Map.of("Mcp-Session-Id", List.of("host-1")),
                body.getBytes(StandardCharsets.UTF_8), new InetSocketAddress("127.0.0.1", 1234),
                Map.of("id", appId)).withPrincipal(Principal.bootstrap());
    }

    private static ServerRecord server() {
        return new ServerRecord("server-1", "app-server", null, null, List.of(), true,
                Visibility.PUBLIC, null, "bootstrap", Set.of("tool-1"), Set.of("resource-1"), Set.of(), Set.of(),
                1, 1, 1);
    }

    private static final class FailingScopedService implements AppBridgeScopedMcpService {
        boolean failRead;
        McpServiceException mcpFailure;

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            ObjectNode extension = JSON.createObjectNode();
            extension.putObject(McpAppsPolicy.EXTENSION_ID)
                    .putObject("csp").putArray("resourceDomains").add("https://static.example.com");
            ((ObjectNode) extension.path(McpAppsPolicy.EXTENSION_ID)).putArray("sandbox").add("allow-scripts");
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("mimeType", "text/html;profile=mcp-app");
            descriptor.set("extensionMetadata", extension);
            return JSON.createArrayNode().add(descriptor);
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
            if (mcpFailure != null) throw mcpFailure;
            if (failRead) throw new IllegalArgumentException("malformed scoped resource");
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject()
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
        public AppBridgeSession create(AppBridgeSession session) {
            values.put(session.id(), session);
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now) {
            AppBridgeSession session = values.get(id);
            if (session == null || session.expiresAt() <= now
                    || !session.principalSubject().equals(principalSubject)
                    || !session.mcpSessionId().equals(mcpSessionId)) return Optional.empty();
            return Optional.of(session);
        }

        @Override public boolean deleteOwned(String id, String principalSubject) { return false; }
        @Override public int deleteExpired(long now, int limit) { return 0; }
    }
}
