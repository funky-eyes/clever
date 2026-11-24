package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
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

class AppBridgePermissionClosureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void resourceAssociationRevocationInvalidatesWholeSessionBeforeToolExecution() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal(Set.of("resources.read", "tools.execute", "tools.read", "servers.use"));
        String appId = fixture.createInitialized(principal);

        fixture.scoped.resourceVisible = false;

        GatewayResponse ping = fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":\"p\",\"method\":\"ping\",\"params\":{}}"));
        assertThat(ping.status()).isEqualTo(404);

        GatewayResponse tool = fixture.api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));
        assertThat(tool.status()).isEqualTo(404);
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void dynamicResourcePolicyRevocationInvalidatesWholeSessionBeforeToolExecution() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal(Set.of("resources.read", "tools.execute", "tools.read", "servers.use"));
        String appId = fixture.createInitialized(principal);

        fixture.scoped.resourcePolicyDenied = true;

        GatewayResponse ping = fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":\"p\",\"method\":\"ping\",\"params\":{}}"));
        assertThat(ping.status()).isEqualTo(404);

        GatewayResponse tool = fixture.api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));
        assertThat(tool.status()).isEqualTo(404);
        assertThat(fixture.scoped.resourcePolicyChecks).isGreaterThanOrEqualTo(2);
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void resourceReadRevocationIsSessionLevelAndPrecedesSessionLookup() throws Exception {
        Fixture fixture = fixture();
        Principal allowed = principal(Set.of("resources.read", "tools.execute", "tools.read", "servers.use"));
        String appId = fixture.createInitialized(allowed);
        Principal revoked = principal(Set.of("tools.execute", "tools.read", "servers.use"));

        GatewayResponse known = fixture.api.rpcAuthorized(rpc(
                appId,
                revoked,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));
        GatewayResponse unknown = fixture.api.rpcAuthorized(rpc(
                "not-a-real-session",
                revoked,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));

        assertThat(known.status()).isEqualTo(403);
        assertThat(unknown.status()).isEqualTo(403);
        assertThat(JSON.readTree(known.body()).path("detail").asText()).contains("resources.read");
        assertThat(JSON.readTree(unknown.body()).path("detail").asText()).contains("resources.read");
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void toolReadRevocationPrecedesSessionLookupAndCannotBecomeAnOracle() throws Exception {
        Fixture fixture = fixture();
        Principal allowed = principal(Set.of("resources.read", "tools.execute", "tools.read", "servers.use"));
        String appId = fixture.createInitialized(allowed);
        Principal revoked = principal(Set.of("resources.read", "tools.execute", "servers.use"));

        GatewayResponse known = fixture.api.rpcAuthorized(rpc(
                appId,
                revoked,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));
        GatewayResponse unknown = fixture.api.rpcAuthorized(rpc(
                "not-a-real-session",
                revoked,
                "{\"jsonrpc\":\"2.0\",\"id\":\"t\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"helper\",\"arguments\":{}}}"));

        assertThat(known.status()).isEqualTo(403);
        assertThat(unknown.status()).isEqualTo(403);
        assertThat(JSON.readTree(known.body()).path("detail").asText()).contains("tools.read");
        assertThat(JSON.readTree(unknown.body()).path("detail").asText()).contains("tools.read");
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void descriptorThatStopsBeingAnMcpAppInvalidatesExistingSession() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = fixture.createInitialized(principal);

        fixture.scoped.mimeType = "text/plain";

        GatewayResponse ping = fixture.api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":\"p\",\"method\":\"ping\",\"params\":{}}"));
        assertThat(ping.status()).isEqualTo(404);
    }

    private static Fixture fixture() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore sessions = new InMemorySessionStore();
        AppBridgeSessionService sessionService = new AppBridgeSessionService(policy, sessions, Duration.ofMinutes(15));
        RecordingScopedService scoped = new RecordingScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(),
                policy,
                sessionService,
                ignored -> scoped,
                () -> NOW);
        return new Fixture(api, scoped);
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
        String body = "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}";
        return request("/appbridge/sessions", "host-1", body, Map.of(), principal);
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

    private record Fixture(AppBridgeApi api, RecordingScopedService scoped) {
        String createInitialized(Principal principal) throws Exception {
            GatewayResponse created = api.createAuthorized(createRequest(principal));
            assertThat(created.status()).isEqualTo(201);
            String id = JSON.readTree(created.body()).path("appSessionId").asText();
            GatewayResponse initialize = api.rpcAuthorized(rpc(
                    id,
                    principal,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                            + "\"protocolVersion\":\"2026-01-26\","
                            + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                            + "\"appCapabilities\":{}}}"));
            assertThat(initialize.status()).isEqualTo(200);
            assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
            GatewayResponse initialized = api.rpcAuthorized(rpc(
                    id, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
            assertThat(initialized.status()).isEqualTo(202);
            return id;
        }
    }

    private static final class RecordingScopedService implements AppBridgeScopedMcpService {
        boolean resourceVisible = true;
        boolean resourcePolicyDenied;
        String mimeType = McpAppsPolicy.RESOURCE_MIME_TYPE;
        int resourcePolicyChecks;
        int toolCalls;

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            ArrayNode result = JSON.createArrayNode();
            if (!resourceVisible) return result;
            ObjectNode descriptor = result.addObject();
            descriptor.put("uri", "ui://widgets/main");
            descriptor.put("name", "main");
            descriptor.put("mimeType", mimeType);
            descriptor.putObject("extensionMetadata").putObject(McpAppsPolicy.EXTENSION_ID);
            return result;
        }

        @Override
        public void validateAppResourceAccess(String uri, GatewayRequest request) throws Exception {
            resourcePolicyChecks++;
            if (!resourceVisible) throw new McpServiceException(-32601, "resource unavailable");
            if (resourcePolicyDenied) throw new McpServiceException(-32003, "resource policy revoked");
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            ObjectNode tool = JSON.createObjectNode().put("name", "helper");
            tool.putObject("inputSchema").put("type", "object");
            return JSON.createArrayNode().add(tool);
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
            toolCalls++;
            return JSON.createObjectNode().put("called", name);
        }

        private JsonNode resource(String uri) {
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
