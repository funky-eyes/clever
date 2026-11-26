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
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeReadValidationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void uiReadRevalidatesAuthoritativeMetadataAfterSessionCreation() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal();
        String appId = fixture.createInitialized(principal);

        fixture.scoped.unsafeMetadata = true;
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\","
                        + "\"params\":{\"uri\":\"ui://widgets/main\"}}"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32603);
        assertThat(error.path("message").asText()).contains("UI resource response is invalid");
    }

    @Test
    void uiReadRejectsExtraContentsInsteadOfPassingThroughMixedAuthority() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal();
        String appId = fixture.createInitialized(principal);

        fixture.scoped.extraContent = true;
        GatewayResponse response = fixture.api.rpcAuthorized(rpc(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\","
                        + "\"params\":{\"uri\":\"ui://widgets/main\"}}"));

        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32603);
    }

    @Test
    void malformedEnvelopeIsRejectedBeforeSessionLookup() throws Exception {
        Fixture fixture = fixture();
        Principal principal = principal();

        GatewayResponse invalidId = fixture.api.rpcAuthorized(
                rpc("missing-session", principal, "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\",\"params\":{}}"));
        assertThat(JSON.readTree(invalidId.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);

        GatewayResponse invalidParams = fixture.api.rpcAuthorized(
                rpc("missing-session", principal, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":[]}"));
        assertThat(JSON.readTree(invalidParams.body())
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32602);

        GatewayResponse missingId = fixture.api.rpcAuthorized(
                rpc("missing-session", principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"params\":{}}"));
        assertThat(missingId.status()).isEqualTo(202);
        assertThat(missingId.body()).isEmpty();
    }

    private static Fixture fixture() {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore sessions = new InMemorySessionStore();
        AppBridgeSessionService sessionService = new AppBridgeSessionService(policy, sessions, Duration.ofMinutes(15));
        ReadScopedService scoped = new ReadScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(),
                policy,
                sessionService,
                ignored -> scoped,
                () -> NOW);
        return new Fixture(api, scoped);
    }

    private static Principal principal() {
        return new Principal(
                "user-1", CredentialType.API_TOKEN, Set.of("resources.read", "servers.use"), Set.of(), false);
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

    private record Fixture(AppBridgeApi api, ReadScopedService scoped) {
        String createInitialized(Principal principal) throws Exception {
            GatewayResponse created = api.createAuthorized(createRequest(principal));
            assertThat(created.status()).isEqualTo(201);
            String id = JSON.readTree(created.body()).path("appSessionId").asText();
            GatewayResponse initialize = api.rpcAuthorized(rpc(
                    id,
                    principal,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                            + "\"protocolVersion\":\"2026-01-26\","
                            + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                            + "\"appCapabilities\":{}}}"));
            assertThat(initialize.status()).isEqualTo(200);
            assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
            GatewayResponse initialized = api.rpcAuthorized(rpc(
                    id, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
            assertThat(initialized.status()).isEqualTo(202);
            return id;
        }
    }

    private static final class ReadScopedService implements AppBridgeScopedMcpService {
        boolean unsafeMetadata;
        boolean extraContent;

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

        private JsonNode resource(String uri) {
            ObjectNode result = JSON.createObjectNode();
            ArrayNode contents = result.putArray("contents");
            ObjectNode content = contents.addObject();
            content.put("uri", uri);
            content.put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE);
            content.put("text", "<html>app</html>");
            ObjectNode ui = content.putObject("_meta").putObject("ui");
            if (unsafeMetadata) ui.putObject("csp").putArray("connectDomains").add("*");
            if (extraContent) {
                contents.addObject()
                        .put("uri", "ui://widgets/injected")
                        .put("mimeType", McpAppsPolicy.RESOURCE_MIME_TYPE)
                        .put("text", "<html>injected</html>");
            }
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
