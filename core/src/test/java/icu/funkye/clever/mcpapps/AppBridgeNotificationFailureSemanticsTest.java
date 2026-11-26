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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeNotificationFailureSemanticsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;
    private static final String BODY =
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"level\":\"info\"}}";

    @Test
    void revokedSessionPermissionIsSilentAndStopsBeforeSessionLookup() throws Exception {
        CountingStore store = storeWithLiveSession();
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedCreates = new AtomicInteger();
        AppBridgeApi api = api(store, serverStore(true, serverGets), emptyScoped(scopedCreates));
        Principal revoked = principal(Set.of("servers.use"));

        GatewayResponse response = api.rpcAuthorized(rpc(revoked));

        assertSilent(response);
        assertThat(store.finds).isZero();
        assertThat(serverGets.get()).isZero();
        assertThat(scopedCreates.get()).isZero();
    }

    @Test
    void missingSessionNotificationIsSilentAndStopsBeforeServerLookup() throws Exception {
        CountingStore store = new CountingStore(null, false);
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedCreates = new AtomicInteger();
        AppBridgeApi api = api(store, serverStore(true, serverGets), emptyScoped(scopedCreates));

        GatewayResponse response = api.rpcAuthorized(rpc(principal(Set.of("resources.read", "servers.use"))));

        assertSilent(response);
        assertThat(store.finds).isEqualTo(1);
        assertThat(serverGets.get()).isZero();
        assertThat(scopedCreates.get()).isZero();
    }

    @Test
    void sessionStoreFailureNotificationIsSilentAndStopsBeforeServerLookup() throws Exception {
        CountingStore store = new CountingStore(null, true);
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedCreates = new AtomicInteger();
        AppBridgeApi api = api(store, serverStore(true, serverGets), emptyScoped(scopedCreates));

        GatewayResponse response = api.rpcAuthorized(rpc(principal(Set.of("resources.read", "servers.use"))));

        assertSilent(response);
        assertThat(store.finds).isEqualTo(1);
        assertThat(serverGets.get()).isZero();
        assertThat(scopedCreates.get()).isZero();
    }

    @Test
    void missingServerNotificationIsSilentAndStopsBeforeScopedDataPlane() throws Exception {
        CountingStore store = storeWithLiveSession();
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedCreates = new AtomicInteger();
        AppBridgeApi api = api(store, serverStore(false, serverGets), emptyScoped(scopedCreates));

        GatewayResponse response = api.rpcAuthorized(rpc(principal(Set.of("resources.read", "servers.use"))));

        assertSilent(response);
        assertThat(store.finds).isEqualTo(1);
        assertThat(serverGets.get()).isEqualTo(1);
        assertThat(scopedCreates.get()).isZero();
    }

    @Test
    void revokedUiResourceNotificationIsSilentAndNeverDispatches() throws Exception {
        CountingStore store = storeWithLiveSession();
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedCreates = new AtomicInteger();
        AtomicInteger resourceLists = new AtomicInteger();
        AtomicInteger dispatches = new AtomicInteger();
        AppBridgeScopedMcpService scoped = new AppBridgeScopedMcpService() {
            @Override
            public ArrayNode listResources(GatewayRequest request) {
                resourceLists.incrementAndGet();
                return JSON.createArrayNode();
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                throw new AssertionError("notification must not read resource content");
            }

            @Override
            public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
                dispatches.incrementAndGet();
                throw new AssertionError("notification must not dispatch tools");
            }
        };
        AppBridgeApi api = api(store, serverStore(true, serverGets), ignored -> {
            scopedCreates.incrementAndGet();
            return scoped;
        });

        GatewayResponse response = api.rpcAuthorized(rpc(principal(Set.of("resources.read", "servers.use"))));

        assertSilent(response);
        assertThat(store.finds).isEqualTo(1);
        assertThat(serverGets.get()).isEqualTo(1);
        assertThat(scopedCreates.get()).isEqualTo(1);
        assertThat(resourceLists.get()).isEqualTo(1);
        assertThat(dispatches.get()).isZero();
    }

    private static CountingStore storeWithLiveSession() {
        return new CountingStore(
                new AppBridgeSession(
                        "bridge-1",
                        "user-1",
                        "host-1",
                        "server-1",
                        "ui://widgets/main",
                        NOW - 1_000,
                        NOW + 60_000,
                        AppBridgeLifecycleState.INITIALIZED),
                false);
    }

    private static AppBridgeApi api(
            CountingStore store, ServerStore servers, AppBridgeApi.ScopedServiceFactory scopedFactory) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        return new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                servers,
                policy,
                new AppBridgeSessionService(policy, store, Duration.ofMinutes(15)),
                scopedFactory,
                () -> NOW);
    }

    private static AppBridgeApi.ScopedServiceFactory emptyScoped(AtomicInteger creates) {
        AppBridgeScopedMcpService scoped = new AppBridgeScopedMcpService() {
            @Override
            public ArrayNode listResources(GatewayRequest request) {
                return JSON.createArrayNode();
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException();
            }
        };
        return ignored -> {
            creates.incrementAndGet();
            return scoped;
        };
    }

    private static ServerStore serverStore(boolean present, AtomicInteger gets) {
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
                return present ? List.of(server) : List.of();
            }

            @Override
            public Optional<ServerRecord> get(String id) {
                gets.incrementAndGet();
                return present && server.id().equals(id) ? Optional.of(server) : Optional.empty();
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

    private static GatewayRequest rpc(Principal principal) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        BODY.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234),
                        Map.of("id", "bridge-1"))
                .withPrincipal(principal);
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("user-1", CredentialType.API_TOKEN, permissions, Set.of(), false);
    }

    private static void assertSilent(GatewayResponse response) {
        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
    }

    private static final class CountingStore implements AppBridgeSessionStore {
        private final AppBridgeSession session;
        private final boolean failLookup;
        int finds;

        private CountingStore(AppBridgeSession session, boolean failLookup) {
            this.session = session;
            this.failLookup = failLookup;
        }

        @Override
        public AppBridgeSession create(AppBridgeSession value) {
            return value;
        }

        @Override
        public Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now)
                throws Exception {
            finds++;
            if (failLookup) throw new Exception("simulated persistence failure");
            if (session == null
                    || session.expiresAt() <= now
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
            throw new AssertionError("notification failure paths must not transition lifecycle");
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
