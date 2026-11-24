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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeConcurrentInitializationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void staleInitializingSnapshotCannotReadToolCatalogAfterAnotherReplicaCompletedHandshake() throws Exception {
        AppBridgeSession initializing = new AppBridgeSession(
                "bridge-1",
                "user-1",
                "host-1",
                "server-1",
                "ui://widgets/main",
                NOW - 1_000,
                NOW + 60_000,
                AppBridgeLifecycleState.INITIALIZING);
        RacingStore store = new RacingStore(initializing);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        RecordingScopedService scoped = new RecordingScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(), serverStore(), policy, sessions, ignored -> scoped, () -> NOW);
        Principal principal = principal();

        GatewayResponse response = api.rpcAuthorized(rpc(principal));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(error.path("message").asText()).contains("cannot be initialized");
        assertThat(store.finds).isEqualTo(2);
        assertThat(scoped.resourceListCalls).isEqualTo(1);
        assertThat(scoped.toolListCalls).isZero();
    }

    @Test
    void readySessionRejectsReinitializeBeforeToolCatalogDiscovery() throws Exception {
        AppBridgeSession ready = new AppBridgeSession(
                "bridge-1",
                "user-1",
                "host-1",
                "server-1",
                "ui://widgets/main",
                NOW - 1_000,
                NOW + 60_000,
                AppBridgeLifecycleState.INITIALIZE_READY);
        RacingStore store = new RacingStore(ready);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        RecordingScopedService scoped = new RecordingScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(), serverStore(), policy, sessions, ignored -> scoped, () -> NOW);

        GatewayResponse response = api.rpcAuthorized(rpc(principal()));

        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(error.path("message").asText()).contains("cannot be initialized");
        assertThat(store.finds).isEqualTo(1);
        assertThat(scoped.resourceListCalls).isEqualTo(1);
        assertThat(scoped.toolListCalls).isZero();
    }

    private static Principal principal() {
        return new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.read", "tools.execute", "servers.use"),
                Set.of(),
                false);
    }

    private static GatewayRequest rpc(Principal principal) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                + "\"protocolVersion\":\"2026-01-26\","
                + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                + "\"appCapabilities\":{}}}";
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        Map.of("id", "bridge-1"))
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

    private static final class RecordingScopedService implements AppBridgeScopedMcpService {
        int resourceListCalls;
        int toolListCalls;

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            resourceListCalls++;
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("name", "main")
                    .put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            descriptor.putObject("extensionMetadata").putObject(McpAppsPolicy.EXTENSION_ID);
            return JSON.createArrayNode().add(descriptor);
        }

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            toolListCalls++;
            ArrayNode tools = JSON.createArrayNode();
            ObjectNode tool = tools.addObject();
            tool.put("name", "helper");
            tool.putObject("inputSchema").put("type", "object");
            return tools;
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RacingStore implements AppBridgeSessionStore {
        private final AppBridgeSession initial;
        int finds;

        private RacingStore(AppBridgeSession initial) {
            this.initial = initial;
        }

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            finds++;
            if (!initial.id().equals(id)
                    || !initial.principalSubject().equals(principalSubject)
                    || !initial.mcpSessionId().equals(mcpSessionId)
                    || initial.expiresAt() <= now) {
                return Optional.empty();
            }
            return Optional.of(finds == 1 ? initial : initial.withLifecycleState(AppBridgeLifecycleState.INITIALIZED));
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            throw new AssertionError("refresh-only initialization paths must not attempt a CAS");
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
