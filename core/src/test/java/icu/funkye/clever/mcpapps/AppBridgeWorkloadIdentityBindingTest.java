package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeWorkloadIdentityBindingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void delegatedSessionCannotBeReusedByDifferentWorkloadOrHumanOnlyPrincipal() throws Exception {
        Fixture fixture = fixture();
        Principal workloadA = delegated("workload-a");
        GatewayResponse created = fixture.api.createAuthorized(createRequest(workloadA));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        assertThat(fixture.store.values.get(appId).workloadId()).isEqualTo("workload-a");
        int factoryCallsAfterCreate = fixture.scopedFactoryCalls.get();

        GatewayResponse sameWorkload = fixture.api.rpcAuthorized(rpc(appId, workloadA, ping()));
        assertThat(sameWorkload.status()).isEqualTo(200);
        assertThat(JSON.readTree(sameWorkload.body()).has("result")).isTrue();

        int factoryCallsAfterAllowedPing = fixture.scopedFactoryCalls.get();
        GatewayResponse differentWorkload = fixture.api.rpcAuthorized(rpc(appId, delegated("workload-b"), ping()));
        assertThat(differentWorkload.status()).isEqualTo(404);
        assertThat(JSON.readTree(differentWorkload.body()).path("detail").asText())
                .isEqualTo("AppBridge session not found");
        assertThat(fixture.scopedFactoryCalls.get()).isEqualTo(factoryCallsAfterAllowedPing);

        GatewayResponse humanOnly = fixture.api.rpcAuthorized(rpc(appId, humanOnly(), ping()));
        assertThat(humanOnly.status()).isEqualTo(404);
        assertThat(JSON.readTree(humanOnly.body()).path("detail").asText()).isEqualTo("AppBridge session not found");
        assertThat(fixture.scopedFactoryCalls.get()).isEqualTo(factoryCallsAfterAllowedPing);
        assertThat(factoryCallsAfterCreate).isEqualTo(1);
    }

    @Test
    void humanOnlySessionCannotBeUpgradedIntoDelegatedWorkloadSession() throws Exception {
        Fixture fixture = fixture();
        Principal human = humanOnly();
        GatewayResponse created = fixture.api.createAuthorized(createRequest(human));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        assertThat(fixture.store.values.get(appId).workloadId()).isNull();
        int factoryCallsAfterCreate = fixture.scopedFactoryCalls.get();

        GatewayResponse delegated = fixture.api.rpcAuthorized(rpc(appId, delegated("workload-a"), ping()));

        assertThat(delegated.status()).isEqualTo(404);
        assertThat(JSON.readTree(delegated.body()).path("detail").asText()).isEqualTo("AppBridge session not found");
        assertThat(fixture.scopedFactoryCalls.get()).isEqualTo(factoryCallsAfterCreate);
    }

    private static Fixture fixture() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore store = new InMemorySessionStore();
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        AtomicInteger scopedFactoryCalls = new AtomicInteger();
        ScopedService scoped = new ScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(),
                policy,
                sessions,
                ignored -> {
                    scopedFactoryCalls.incrementAndGet();
                    return scoped;
                },
                () -> NOW);
        return new Fixture(api, store, scopedFactoryCalls);
    }

    private static Principal delegated(String workloadId) {
        UserIdentity user = new UserIdentity("user-1", "user", "user@example.test", "Test User");
        WorkloadIdentity workload =
                new WorkloadIdentity(workloadId, WorkloadKind.AGENT, workloadId, Set.of("server-1"));
        return new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("resources.read", "servers.use"),
                Map.of(),
                Set.of(),
                false,
                user,
                workload);
    }

    private static Principal humanOnly() {
        UserIdentity user = new UserIdentity("user-1", "user", "user@example.test", "Test User");
        return new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("resources.read", "servers.use"),
                Map.of(),
                Set.of(),
                false,
                user,
                null);
    }

    private static GatewayRequest createRequest(Principal principal) {
        return request(
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of(),
                principal);
    }

    private static GatewayRequest rpc(String appId, Principal principal, String body) {
        return request("/appbridge/sessions/" + appId + "/rpc", "host-1", body, Map.of("id", appId), principal);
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

    private record Fixture(AppBridgeApi api, InMemorySessionStore store, AtomicInteger scopedFactoryCalls) {}

    private static final class ScopedService implements AppBridgeScopedMcpService {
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
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
        }

        private static JsonNode resource(String uri) {
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents").addObject();
            content.put("uri", uri);
            content.put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            content.put("text", "<html>app</html>");
            content.putObject("_meta").putObject("ui");
            return result;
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
