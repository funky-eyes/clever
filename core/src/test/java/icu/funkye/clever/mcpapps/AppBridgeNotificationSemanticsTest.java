package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AppBridgeNotificationSemanticsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void unknownNotificationIsSilentlyDroppedBeforeSessionOrDataPlaneLookup() throws Exception {
        Fixture fixture = fixture();
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/size-changed\",\"params\":{\"width\":100}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
        assertThat(fixture.scopedFactoryCalls.get()).isZero();
    }

    @Test
    void requestOnlyMethodWithoutIdIsNeverExecutedAsFireAndForget() throws Exception {
        Fixture fixture = fixture();
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"dangerous\",\"arguments\":{}}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
        assertThat(fixture.scopedFactoryCalls.get()).isZero();
    }

    @Test
    void unknownRequestWithIdStillReturnsMethodNotFound() throws Exception {
        Fixture fixture = fixture();
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ui/not-supported\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32601);
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
    }

    @Test
    void declaredNotificationWithIdIsRejectedAsInvalidEnvelope() throws Exception {
        Fixture fixture = fixture();
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"ui/notifications/initialized\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32600);
        assertThat(fixture.store.finds).isZero();
        assertThat(fixture.serverGets.get()).isZero();
    }

    private static Fixture fixture() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        RecordingStore store = new RecordingStore();
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        AtomicInteger serverGets = new AtomicInteger();
        AtomicInteger scopedFactoryCalls = new AtomicInteger();
        AppBridgeApi api = new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), serverStore(serverGets), policy,
                sessions, ignored -> {
                    scopedFactoryCalls.incrementAndGet();
                    throw new AssertionError("discarded notification must not construct scoped data plane");
                });
        return new Fixture(api, store, serverGets, scopedFactoryCalls);
    }

    private static GatewayRequest rpc(String body) {
        Principal principal = new Principal("user-1", CredentialType.API_TOKEN,
                Set.of("resources.read", "tools.execute", "servers.use"), Set.of(), false);
        return new GatewayRequest("POST", "/appbridge/sessions/not-a-session/rpc", null,
                Map.of("Mcp-Session-Id", List.of("host-1")), body.getBytes(StandardCharsets.UTF_8),
                new InetSocketAddress("127.0.0.1", 1234), Map.of("id", "not-a-session"))
                .withPrincipal(principal);
    }

    private static ServerStore serverStore(AtomicInteger gets) {
        return new ServerStore() {
            @Override public List<ServerRecord> list() { return List.of(); }
            @Override public Optional<ServerRecord> get(String id) {
                gets.incrementAndGet();
                return Optional.empty();
            }
            @Override public ServerRecord create(ServerRecord value) { throw new UnsupportedOperationException(); }
            @Override public ServerRecord update(ServerRecord value) { throw new UnsupportedOperationException(); }
            @Override public boolean delete(String id) { return false; }
        };
    }

    private record Fixture(AppBridgeApi api, RecordingStore store, AtomicInteger serverGets,
                           AtomicInteger scopedFactoryCalls) {}

    private static final class RecordingStore implements AppBridgeSessionStore {
        int finds;

        @Override public AppBridgeSession create(AppBridgeSession session) { return session; }
        @Override
        public Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now) {
            finds++;
            return Optional.empty();
        }
        @Override
        public boolean transitionLifecycle(String id, String principalSubject, String mcpSessionId,
                                           AppBridgeLifecycleState expected, AppBridgeLifecycleState target, long now) {
            return false;
        }
        @Override public boolean deleteOwned(String id, String principalSubject) { return false; }
        @Override public int deleteExpired(long now, int limit) { return 0; }
    }
}
