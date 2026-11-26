package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeStrictJsonParsingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void sessionCreationRejectsTrailingRootAndDuplicateKeysBeforeDependencies() throws Exception {
        AppBridgeApi api = api();
        for (String body : List.of(
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}" + "{\"serverId\":\"server-2\"}",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"," + "\"serverId\":\"server-2\"}")) {
            GatewayResponse response = api.createAuthorized(request("/appbridge/sessions", body, Map.of()));
            assertThat(response.status()).as(body).isEqualTo(400);
        }
    }

    @Test
    void rpcRejectsTrailingRootAndDuplicateKeysBeforeSessionOrPolicyLookup() throws Exception {
        AppBridgeApi api = api();
        for (String body : List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"ping\",\"params\":{}}"
                        + "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"method\":\"ping\",\"params\":{}}",
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"ping\","
                        + "\"method\":\"tools/call\",\"params\":{}}")) {
            GatewayResponse response =
                    api.rpcAuthorized(request("/appbridge/sessions/bridge-1/rpc", body, Map.of("id", "bridge-1")));
            assertThat(response.status()).as(body).isEqualTo(200);
            JsonNode error = JSON.readTree(response.body()).path("error");
            assertThat(error.path("code").asInt()).as(body).isEqualTo(-32600);
            assertThat(error.path("message").asText()).contains("Invalid JSON body");
        }
    }

    private static AppBridgeApi api() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions =
                new AppBridgeSessionService(policy, new FailSessionStore(), Duration.ofMinutes(15));
        return new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                new FailServerStore(),
                policy,
                sessions,
                server -> {
                    throw new AssertionError("scoped service must not be resolved for invalid JSON");
                },
                () -> 1L);
    }

    private static GatewayRequest request(String path, String body, Map<String, String> pathParams) {
        return new GatewayRequest(
                        "POST",
                        path,
                        null,
                        Map.of("mcp-session-id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        null,
                        pathParams)
                .withPrincipal(Principal.bootstrap());
    }

    private static final class FailServerStore implements ServerStore {
        @Override
        public List<ServerRecord> list() {
            throw unexpected();
        }

        @Override
        public Optional<ServerRecord> get(String id) {
            throw unexpected();
        }

        @Override
        public ServerRecord create(ServerRecord server) {
            throw unexpected();
        }

        @Override
        public ServerRecord update(ServerRecord server) {
            throw unexpected();
        }

        @Override
        public boolean delete(String id) {
            throw unexpected();
        }
    }

    private static final class FailSessionStore implements AppBridgeSessionStore {
        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            throw unexpected();
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            throw unexpected();
        }

        @Override
        public boolean transitionLifecycle(
                String id,
                String principalSubject,
                String mcpSessionId,
                AppBridgeLifecycleState expected,
                AppBridgeLifecycleState target,
                long now) {
            throw unexpected();
        }

        @Override
        public boolean deleteOwned(String id, String principalSubject) {
            throw unexpected();
        }

        @Override
        public int deleteExpired(long now, int limit) {
            throw unexpected();
        }
    }

    private static AssertionError unexpected() {
        return new AssertionError("business dependency must not be reached for invalid JSON");
    }
}
