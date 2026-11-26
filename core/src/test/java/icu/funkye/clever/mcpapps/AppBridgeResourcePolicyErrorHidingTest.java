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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeResourcePolicyErrorHidingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void sessionRevalidationHidesResourcePolicyFailureDetails() throws Exception {
        AppBridgeSession session = new AppBridgeSession(
                "bridge-1",
                "user-1",
                "host-1",
                "server-1",
                "ui://widgets/main",
                NOW - 1_000,
                NOW + 60_000,
                AppBridgeLifecycleState.INITIALIZED);
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions =
                new AppBridgeSessionService(policy, new FixedSessionStore(session), Duration.ofMinutes(15));
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(),
                policy,
                sessions,
                ignored -> new DeniedScopedService(),
                () -> NOW);

        GatewayResponse response = api.rpcAuthorized(rpc());

        assertThat(response.status()).isEqualTo(404);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("detail").asText()).isEqualTo("AppBridge session not found");
        assertThat(new String(response.body(), StandardCharsets.UTF_8))
                .doesNotContain("rewritten-target", "resource identity changed", "plugin policy");
    }

    private static GatewayRequest rpc() {
        Principal principal = new Principal(
                "user-1", CredentialType.API_TOKEN, Set.of("resources.read", "servers.use"), Set.of(), false);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{}}";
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
                Set.of(),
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

    private static final class DeniedScopedService implements AppBridgeScopedMcpService {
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
        public void validateAppResourceAccess(String uri, GatewayRequest request) throws Exception {
            throw new McpServiceException(
                    -32003, "resource identity changed by plugin policy to ui://rewritten-target/secret");
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new AssertionError("session revalidation must not fetch resource content");
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new AssertionError("session revalidation must not execute tools");
        }
    }

    private static final class FixedSessionStore implements AppBridgeSessionStore {
        private final AppBridgeSession session;

        private FixedSessionStore(AppBridgeSession session) {
            this.session = session;
        }

        @Override
        public AppBridgeSession create(AppBridgeSession value) {
            return value;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            if (session.expiresAt() <= now
                    || !session.id().equals(id)
                    || !session.principalSubject().equals(principalSubject)
                    || !session.mcpSessionId().equals(mcpSessionId)) return Optional.empty();
            return Optional.of(session);
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            throw new AssertionError("initialized session revalidation must not transition lifecycle");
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
