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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeNotificationSemanticsTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void unknownNotificationIsSilentlyDroppedAfterSessionAndPolicyClosure() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZED);

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "bridge-1",
                "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/size-changed\"," + "\"params\":{\"width\":100}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.store.finds).isEqualTo(1);
        assertThat(fixture.serverGets.get()).isEqualTo(1);
        assertThat(fixture.scopedFactoryCalls.get()).isEqualTo(1);
        assertThat(fixture.scoped.preRequestMethods).containsExactly("ui/notifications/size-changed");
        assertThat(fixture.scoped.resourceListCalls).isEqualTo(1);
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void requestOnlyMethodWithoutIdCrossesPolicyButNeverExecutes() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZED);

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "bridge-1",
                "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"dangerous\",\"arguments\":{}}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.store.finds).isEqualTo(1);
        assertThat(fixture.scoped.preRequestMethods).containsExactly("tools/call");
        assertThat(fixture.scoped.resourceListCalls).isEqualTo(1);
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void deniedUnknownNotificationStaysOneWayAndStopsBeforeCatalogRevalidation() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZED);
        fixture.scoped.denyPreRequest = true;

        GatewayResponse response = fixture.api.rpcAuthorized(
                rpc("bridge-1", "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/size-changed\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.store.finds).isEqualTo(1);
        assertThat(fixture.scoped.preRequestMethods).containsExactly("ui/notifications/size-changed");
        assertThat(fixture.scoped.resourceListCalls).isZero();
        assertThat(fixture.scoped.toolCalls).isZero();
    }

    @Test
    void malformedInitializedNotificationIsObservedByPolicyButCannotAdvanceLifecycle() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZING);

        GatewayResponse response = fixture.api.rpcAuthorized(
                rpc("bridge-1", "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":42}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.scoped.preRequestMethods).containsExactly("ui/notifications/initialized");
        assertThat(fixture.scoped.resourceListCalls).isZero();
        assertThat(fixture.store.values.get("bridge-1").lifecycleState())
                .isEqualTo(AppBridgeLifecycleState.INITIALIZING);
    }

    @Test
    void unknownRequestWithIdStillReturnsMethodNotFoundBeforeSessionLookup() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZED);

        GatewayResponse response = fixture.api.rpcAuthorized(
                rpc("bridge-1", "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ui/not-supported\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32601);
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
        assertThat(fixture.scopedFactoryCalls.get()).isZero();
    }

    @Test
    void declaredNotificationWithIdIsRejectedAsInvalidEnvelopeBeforeSessionLookup() throws Exception {
        Fixture fixture = fixture(AppBridgeLifecycleState.INITIALIZING);

        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "bridge-1",
                "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ui/notifications/initialized\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
    }

    private static Fixture fixture(AppBridgeLifecycleState state) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore store = new InMemorySessionStore();
        store.values.put(
                "bridge-1",
                new AppBridgeSession(
                        "bridge-1",
                        "user-1",
                        "host-1",
                        "server-1",
                        "ui://widgets/main",
                        NOW - 1_000,
                        NOW + 60_000,
                        state));
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedFactoryCalls = new AtomicInteger();
        RecordingScopedService scoped = new RecordingScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(serverGets),
                policy,
                sessions,
                ignored -> {
                    scopedFactoryCalls.incrementAndGet();
                    return scoped;
                },
                () -> NOW);
        return new Fixture(api, store, scoped, serverGets, scopedFactoryCalls);
    }

    private static GatewayRequest rpc(String appId, String body) {
        Principal principal = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.execute", "servers.use"),
                Set.of(),
                false);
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

    private static ServerStore serverStore(AtomicInteger gets) {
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
                gets.incrementAndGet();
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

    private record Fixture(
            AppBridgeApi api,
            InMemorySessionStore store,
            RecordingScopedService scoped,
            AtomicInteger serverGets,
            AtomicInteger scopedFactoryCalls) {}

    private static final class RecordingScopedService implements AppBridgeScopedMcpService {
        final List<String> preRequestMethods = new ArrayList<>();
        boolean denyPreRequest;
        int resourceListCalls;
        int toolCalls;

        @Override
        public void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {
            preRequestMethods.add(method);
            assertThat(notification).isTrue();
            if (denyPreRequest) throw new McpServiceException(-32003, "blocked notification");
        }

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
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            toolCalls++;
            return JSON.createObjectNode().put("called", name);
        }
    }

    private static final class InMemorySessionStore implements AppBridgeSessionStore {
        final Map<String, AppBridgeSession> values = new LinkedHashMap<>();
        int finds;

        @Override
        public AppBridgeSession create(AppBridgeSession session) {
            values.put(session.id(), session);
            return session;
        }

        @Override
        public Optional<AppBridgeSession> findActive(
                String id, String principalSubject, String mcpSessionId, long now) {
            finds++;
            AppBridgeSession session = values.get(id);
            if (session == null
                    || session.expiresAt() <= now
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
            AppBridgeSession session = values.get(id);
            if (session == null || session.lifecycleState() != expected) return false;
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
