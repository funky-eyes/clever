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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeUpstreamErrorMappingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void upstreamOperationalErrorIsBadGatewayAndDoesNotLeakDetail() throws Exception {
        assertServerErrorMapsToBadGateway(-32001);
    }

    @Test
    void upstreamFallbackServerErrorIsBadGatewayAndDoesNotLeakDetail() throws Exception {
        assertServerErrorMapsToBadGateway(-32000);
    }

    @Test
    void upstreamCustomServerErrorIsBadGatewayAndDoesNotLeakDetail() throws Exception {
        assertServerErrorMapsToBadGateway(-32050);
    }

    private static void assertServerErrorMapsToBadGateway(int code) throws Exception {
        RecordingStore store = new RecordingStore();
        AppBridgeApi api = api(store, code);

        GatewayResponse response = api.createAuthorized(createRequest());
        JsonNode body = JSON.readTree(response.body());

        assertThat(response.status()).isEqualTo(502);
        assertThat(body.path("detail").asText()).isEqualTo("AppBridge resource discovery failed");
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("secret.internal");
        assertThat(store.creates).isZero();
    }

    private static AppBridgeApi api(RecordingStore store, int code) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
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
        AppBridgeScopedMcpService scoped = new AppBridgeScopedMcpService() {
            @Override
            public ArrayNode listResources(GatewayRequest request) throws Exception {
                throw new McpServiceException(code, "upstream failure host=secret.internal");
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                throw new AssertionError("discovery failure must stop before resources/read");
            }

            @Override
            public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException();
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

    private static final class RecordingStore implements AppBridgeSessionStore {
        int creates;

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            creates++;
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            return Optional.empty();
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            return false;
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
