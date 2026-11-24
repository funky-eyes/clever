package icu.funkye.clever.mcpapps;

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

class AppBridgeUnlistedResourceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;
    private static final String URI = "ui://weather/dashboard";

    @Test
    void omittedResourcesListEntryCanStillAnchorAndRevalidateSession() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore store = new InMemorySessionStore();
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        UnlistedScopedService scoped = new UnlistedScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(), serverStore(), policy, sessions, ignored -> scoped, () -> NOW);
        Principal principal = Principal.bootstrap();

        GatewayResponse created = api.createAuthorized(createRequest(principal));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        assertThat(appId).isNotBlank();
        assertThat(scoped.readCalls).isEqualTo(1);
        assertThat(scoped.validateCalls).isZero();

        GatewayResponse initialize = api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2026-01-26\","
                        + "\"appInfo\":{\"name\":\"view\",\"version\":\"1\"},"
                        + "\"appCapabilities\":{}}}"));
        assertThat(initialize.status()).isEqualTo(200);
        assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
        assertThat(store.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZE_READY);

        GatewayResponse initialized = api.rpcAuthorized(rpc(
                appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(initialized.status()).isEqualTo(202);
        assertThat(store.state(appId)).isEqualTo(AppBridgeLifecycleState.INITIALIZED);

        GatewayResponse ping = api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\",\"params\":{}}"));
        assertThat(ping.status()).isEqualTo(200);
        assertThat(JSON.readTree(ping.body()).path("result").isObject()).isTrue();

        assertThat(scoped.listCalls).isGreaterThanOrEqualTo(4);
        assertThat(scoped.validateCalls).isEqualTo(3);
        assertThat(scoped.readCalls).isEqualTo(1);
    }

    private static GatewayRequest createRequest(Principal principal) {
        String body = "{\"resourceUri\":\"" + URI + "\",\"serverId\":\"server-1\"}";
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
    }

    private static GatewayRequest rpc(String appId, Principal principal, String body) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/" + appId + "/rpc",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        Map.of("id", appId))
                .withPrincipal(principal);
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
                Set.of(),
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

    private static final class UnlistedScopedService implements AppBridgeScopedMcpService {
        int listCalls;
        int readCalls;
        int validateCalls;

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            listCalls++;
            return JSON.createArrayNode();
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            return JSON.createArrayNode();
        }

        @Override
        public void validateAppResourceAccess(String uri, GatewayRequest request) {
            validateCalls++;
            assertThat(uri).isEqualTo(URI);
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new AssertionError("AppBridge must use APP resource path");
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            readCalls++;
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", URI);
            content.put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            content.put("text", "<html>weather</html>");
            return result;
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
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
