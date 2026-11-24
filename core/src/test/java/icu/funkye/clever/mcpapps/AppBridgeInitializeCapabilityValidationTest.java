package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeInitializeCapabilityValidationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void malformedStableAppCapabilitiesFailBeforeSessionOrServerLookup() throws Exception {
        CountingStore store = new CountingStore();
        AtomicInteger serverGets = new AtomicInteger();
        AppBridgeApi api = api(store, serverGets);
        List<String> malformedCapabilities = List.of(
                "{\"availableDisplayModes\":\"fullscreen\"}",
                "{\"availableDisplayModes\":[\"inline\",\"window\"]}",
                "{\"tools\":[]}",
                "{\"tools\":{\"listChanged\":\"yes\"}}",
                "{\"experimental\":[]}",
                "{\"experimental\":{\"feature\":true}}");

        for (String capabilities : malformedCapabilities) {
            GatewayResponse response = api.rpcAuthorized(rpc(initialize(capabilities)));
            assertThat(response.status()).isEqualTo(200);
            JsonNode error = JSON.readTree(response.body()).path("error");
            assertThat(error.path("code").asInt()).isEqualTo(-32602);
        }

        assertThat(store.finds).isZero();
        assertThat(serverGets.get()).isZero();
    }

    @Test
    void completeStableAppCapabilitiesPassProtocolValidationAndReachSessionLookup() throws Exception {
        CountingStore store = new CountingStore();
        AtomicInteger serverGets = new AtomicInteger();
        AppBridgeApi api = api(store, serverGets);
        String capabilities = "{"
                + "\"experimental\":{\"feature\":{\"enabled\":true}},"
                + "\"tools\":{\"listChanged\":true},"
                + "\"availableDisplayModes\":[\"inline\",\"fullscreen\",\"pip\"]} ";

        GatewayResponse response = api.rpcAuthorized(rpc(initialize(capabilities)));

        assertThat(response.status()).isEqualTo(404);
        assertThat(store.finds).isEqualTo(1);
        assertThat(serverGets.get()).isZero();
    }

    @Test
    void stableNotificationNameWithIdIsRejectedAsInvalidEnvelopeBeforeLookup() throws Exception {
        CountingStore store = new CountingStore();
        AtomicInteger serverGets = new AtomicInteger();
        AppBridgeApi api = api(store, serverGets);

        GatewayResponse response =
                api.rpcAuthorized(rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ui/notifications/size-changed\","
                        + "\"params\":{\"width\":320}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(store.finds).isZero();
        assertThat(serverGets.get()).isZero();
    }

    private static String initialize(String capabilities) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                + "\"protocolVersion\":\"2026-01-26\","
                + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                + "\"appCapabilities\":" + capabilities + "}}";
    }

    private static AppBridgeApi api(CountingStore store, AtomicInteger serverGets) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        ServerStore servers = new ServerStore() {
            @Override
            public List<ServerRecord> list() {
                return List.of();
            }

            @Override
            public Optional<ServerRecord> get(String id) {
                serverGets.incrementAndGet();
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
        return new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                servers,
                policy,
                new AppBridgeSessionService(policy, store, Duration.ofMinutes(15)),
                ignored -> {
                    throw new AssertionError("scoped service must not be constructed");
                },
                () -> NOW);
    }

    private static GatewayRequest rpc(String body) {
        Principal principal = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.read", "tools.execute", "servers.use"),
                Set.of(),
                false);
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

    private static final class CountingStore implements AppBridgeSessionStore {
        int finds;

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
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
            throw new AssertionError("missing session must not transition lifecycle");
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
