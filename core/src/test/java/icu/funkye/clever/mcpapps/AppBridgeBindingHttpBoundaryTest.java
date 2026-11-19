package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeBindingHttpBoundaryTest {
    private static final long NOW = 1_000_000L;

    @Test
    void oversizedCreationBindingsAreRejectedBeforeServerOrScopedDataPlane() throws Exception {
        assertCreateRejectedBeforeDataPlane("h".repeat(513), "server-1", "ui://widgets/main", "Mcp-Session-Id");
        assertCreateRejectedBeforeDataPlane("host-1", "s".repeat(37), "ui://widgets/main", "server id");
        assertCreateRejectedBeforeDataPlane("host-1", "server-1", "ui://" + "r".repeat(2044), "resource URI");
    }

    @Test
    void oversizedRpcBindingsAreRejectedBeforeSessionLookup() throws Exception {
        Fixture oversizedId = fixture();
        GatewayResponse idResponse = oversizedId.api.rpcAuthorized(rpc("i".repeat(65), "host-1", principal(), ping()));
        assertThat(idResponse.status()).isEqualTo(400);
        assertThat(body(idResponse).path("detail").asText()).contains("bridge session id");
        assertThat(oversizedId.store.finds).isZero();
        assertThat(oversizedId.serverGets.get()).isZero();
        assertThat(oversizedId.scopedFactoryCalls.get()).isZero();

        Fixture oversizedHost = fixture();
        GatewayResponse hostResponse =
                oversizedHost.api.rpcAuthorized(rpc("valid-session", "h".repeat(513), principal(), ping()));
        assertThat(hostResponse.status()).isEqualTo(400);
        assertThat(body(hostResponse).path("detail").asText()).contains("Mcp-Session-Id");
        assertThat(oversizedHost.store.finds).isZero();
        assertThat(oversizedHost.serverGets.get()).isZero();
        assertThat(oversizedHost.scopedFactoryCalls.get()).isZero();
    }

    private static void assertCreateRejectedBeforeDataPlane(
            String hostSessionId, String serverId, String resourceUri, String field) throws Exception {
        Fixture fixture = fixture();
        GatewayResponse response =
                fixture.api.createAuthorized(createRequest(hostSessionId, serverId, resourceUri, principal()));

        assertThat(response.status()).isEqualTo(400);
        assertThat(body(response).path("detail").asText()).contains(field);
        assertThat(fixture.serverGets.get()).isZero();
        assertThat(fixture.scopedFactoryCalls.get()).isZero();
        assertThat(fixture.store.creates).isZero();
        assertThat(fixture.store.finds).isZero();
    }

    private static Fixture fixture() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        RecordingStore store = new RecordingStore();
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedFactoryCalls = new AtomicInteger();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(serverGets),
                policy,
                sessions,
                ignored -> {
                    scopedFactoryCalls.incrementAndGet();
                    throw new AssertionError("invalid binding must not construct a scoped data plane");
                },
                () -> NOW);
        return new Fixture(api, store, serverGets, scopedFactoryCalls);
    }

    private static Principal principal() {
        return new Principal(
                "user-1", CredentialType.API_TOKEN, Set.of("resources.read", "servers.use"), Set.of(), false);
    }

    private static GatewayRequest createRequest(
            String hostSessionId, String serverId, String resourceUri, Principal principal) {
        String body = "{\"resourceUri\":\"" + resourceUri + "\",\"serverId\":\"" + serverId + "\"}";
        return request("/appbridge/sessions", hostSessionId, body, Map.of(), principal);
    }

    private static GatewayRequest rpc(String appId, String hostSessionId, Principal principal, String body) {
        return request("/appbridge/sessions/" + appId + "/rpc", hostSessionId, body, Map.of("id", appId), principal);
    }

    private static String ping() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{}}";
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

    private static JsonNode body(GatewayResponse response) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
    }

    private static ServerStore serverStore(AtomicInteger gets) {
        return new ServerStore() {
            @Override
            public List<ServerRecord> list() {
                return List.of();
            }

            @Override
            public Optional<ServerRecord> get(String id) {
                gets.incrementAndGet();
                return Optional.empty();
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

    private record Fixture(
            AppBridgeApi api, RecordingStore store, AtomicInteger serverGets, AtomicInteger scopedFactoryCalls) {}

    private static final class RecordingStore implements AppBridgeSessionStore {
        int creates;
        int finds;

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            creates++;
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            finds++;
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
