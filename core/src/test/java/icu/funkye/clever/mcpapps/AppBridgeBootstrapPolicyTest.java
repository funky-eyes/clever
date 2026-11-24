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

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeBootstrapPolicyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void optionalResourceListPolicyDoesNotBlockAuthoritativeBootstrapRead() throws Exception {
        BootstrapScopedService scoped = new BootstrapScopedService("resources/list");
        Fixture fixture = fixture(scoped);

        GatewayResponse response =
                fixture.api.createAuthorized(createRequest(principal(Set.of("resources.read", "servers.use"))));

        assertThat(response.status()).isEqualTo(201);
        assertThat(scoped.preRequestMethods).containsExactly("resources/read");
        assertThat(scoped.resourceListCalls).isEqualTo(1);
        assertThat(scoped.resourceReadCalls).isEqualTo(1);
        assertThat(fixture.store.values).hasSize(1);
    }

    @Test
    void sessionCreationReadPolicyDenialStopsBeforeCatalogPreflightOrAuthoritativeRead() throws Exception {
        BootstrapScopedService scoped = new BootstrapScopedService("resources/read");
        Fixture fixture = fixture(scoped);

        GatewayResponse response =
                fixture.api.createAuthorized(createRequest(principal(Set.of("resources.read", "servers.use"))));

        assertThat(response.status()).isEqualTo(403);
        assertThat(scoped.preRequestMethods).containsExactly("resources/read");
        assertThat(scoped.resourceListCalls).isZero();
        assertThat(scoped.resourceReadCalls).isZero();
        assertThat(fixture.store.values).isEmpty();
    }

    @Test
    void malformedInitializeDoesNotConsultToolCatalogOrAdvanceLifecycle() throws Exception {
        BootstrapScopedService scoped = new BootstrapScopedService(null);
        Fixture fixture = fixture(scoped);
        Principal principal = principal(Set.of("resources.read", "tools.read", "tools.execute", "servers.use"));
        GatewayResponse created = fixture.api.createAuthorized(createRequest(principal));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        scoped.toolListCalls = 0;

        String malformed = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                + "\"protocolVersion\":\"2026-01-26\","
                + "\"appInfo\":{\"name\":\"view-without-version\"},"
                + "\"appCapabilities\":{}}}";
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(appId, principal, malformed));

        assertThat(response.status()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
        assertThat(scoped.toolListCalls).isZero();
        assertThat(fixture.store.values.get(appId).lifecycleState()).isEqualTo(AppBridgeLifecycleState.CREATED);
    }

    private static Fixture fixture(BootstrapScopedService scoped) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore store = new InMemorySessionStore();
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, store, Duration.ofMinutes(15));
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(), serverStore(), policy, sessions, ignored -> scoped, () -> NOW);
        return new Fixture(api, store);
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("user-1", CredentialType.API_TOKEN, permissions, Set.of(), false);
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

    private record Fixture(AppBridgeApi api, InMemorySessionStore store) {}

    private static final class BootstrapScopedService implements AppBridgeScopedMcpService {
        private final String deniedMethod;
        private final List<String> preRequestMethods = new ArrayList<>();
        private int resourceListCalls;
        private int resourceReadCalls;
        private int toolListCalls;

        private BootstrapScopedService(String deniedMethod) {
            this.deniedMethod = deniedMethod;
        }

        @Override
        public void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {
            preRequestMethods.add(method);
            if (method.equals(deniedMethod)) {
                throw new McpServiceException(-32003, "blocked bootstrap " + method);
            }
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
        public ArrayNode listAppTools(GatewayRequest request) {
            toolListCalls++;
            return JSON.createArrayNode();
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            return resource(uri);
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            resourceReadCalls++;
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
