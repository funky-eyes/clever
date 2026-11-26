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

class AppBridgeDiscoveryTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void discoveryUsesBoundServerAndCurrentPermissions() throws Exception {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        InMemorySessionStore sessions = new InMemorySessionStore();
        AppBridgeSessionService sessionService = new AppBridgeSessionService(policy, sessions, Duration.ofMinutes(15));
        ServerRecord server = server();
        DiscoveryScopedService scoped = new DiscoveryScopedService();
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(server),
                policy,
                sessionService,
                ignored -> scoped,
                () -> NOW);

        Principal principal =
                principal(Set.of("tools.read", "tools.execute", "resources.read", "prompts.read", "servers.use"));
        GatewayResponse created = api.createAuthorized(createRequest(principal));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        assertThat(appId).isNotBlank();
        assertThat(scoped.appReadCalls).isEqualTo(1);
        completeHandshake(api, appId, principal);
        assertThat(scoped.toolListCalls).isEqualTo(1); // initialize capability discovery

        GatewayResponse tools = api.rpcAuthorized(rpcRequest(appId, principal, "tools/list"));
        JsonNode toolsBody = JSON.readTree(tools.body());
        assertThat(tools.status()).isEqualTo(200);
        assertThat(toolsBody.path("result").path("tools")).hasSize(1);
        assertThat(toolsBody.path("result").path("tools").get(0).path("name").asText())
                .isEqualTo("app-helper");
        assertThat(scoped.toolListCalls).isEqualTo(2);

        Principal revokedToolExecute = principal(Set.of("tools.read", "resources.read", "prompts.read", "servers.use"));
        GatewayResponse hiddenTools = api.rpcAuthorized(rpcRequest(appId, revokedToolExecute, "tools/list"));
        assertThat(hiddenTools.status()).isEqualTo(200);
        assertThat(JSON.readTree(hiddenTools.body()).path("result").path("tools"))
                .isEmpty();
        assertThat(scoped.toolListCalls).isEqualTo(3);

        int beforeResourcesList = scoped.resourceListCalls;
        GatewayResponse resources = api.rpcAuthorized(rpcRequest(appId, principal, "resources/list"));
        JsonNode resourcesBody = JSON.readTree(resources.body());
        assertThat(resources.status()).isEqualTo(200);
        assertThat(resourcesBody.path("result").path("resources")).hasSize(1);
        assertThat(resourcesBody
                        .path("result")
                        .path("resources")
                        .get(0)
                        .path("uri")
                        .asText())
                .isEqualTo("ui://widgets/main");
        // Every initialized RPC revalidates the session-bound UI resource; resources/list then performs the actual
        // scoped discovery as a second catalog read. Keep this security property explicit without coupling to setup.
        assertThat(scoped.resourceListCalls - beforeResourcesList).isEqualTo(2);

        GatewayResponse read = api.rpcAuthorized(resourceReadRequest(appId, principal));
        JsonNode readBody = JSON.readTree(read.body());
        assertThat(read.status()).isEqualTo(200);
        assertThat(readBody.path("result").path("contents").get(0).path("uri").asText())
                .isEqualTo("ui://widgets/main");
        assertThat(scoped.appReadCalls).isEqualTo(2);

        GatewayResponse prompts = api.rpcAuthorized(rpcRequest(appId, principal, "prompts/list"));
        JsonNode promptsBody = JSON.readTree(prompts.body());
        assertThat(prompts.status()).isEqualTo(200);
        assertThat(promptsBody.path("result").path("prompts")).hasSize(1);
        assertThat(promptsBody
                        .path("result")
                        .path("prompts")
                        .get(0)
                        .path("name")
                        .asText())
                .isEqualTo("welcome");
        assertThat(scoped.promptListCalls).isEqualTo(1);

        Principal revokedToolRead = principal(Set.of("tools.execute", "resources.read", "prompts.read", "servers.use"));
        GatewayResponse deniedTools = api.rpcAuthorized(rpcRequest(appId, revokedToolRead, "tools/list"));
        assertThat(deniedTools.status()).isEqualTo(403);
        assertThat(scoped.toolListCalls).isEqualTo(3);

        Principal revokedPromptRead = principal(Set.of("tools.read", "tools.execute", "resources.read", "servers.use"));
        GatewayResponse deniedPrompts = api.rpcAuthorized(rpcRequest(appId, revokedPromptRead, "prompts/list"));
        assertThat(deniedPrompts.status()).isEqualTo(403);
        assertThat(scoped.promptListCalls).isEqualTo(1);
    }

    private static void completeHandshake(AppBridgeApi api, String appId, Principal principal) throws Exception {
        GatewayResponse initialize = api.rpcAuthorized(rpcBodyRequest(
                appId,
                principal,
                "{\"jsonrpc\":\"2.0\",\"id\":\"init\",\"method\":\"ui/initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2026-01-26\","
                        + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                        + "\"appCapabilities\":{}}}"));
        assertThat(initialize.status()).isEqualTo(200);
        assertThat(JSON.readTree(initialize.body()).has("result")).isTrue();
        GatewayResponse initialized = api.rpcAuthorized(rpcBodyRequest(
                appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(initialized.status()).isEqualTo(202);
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("bootstrap", CredentialType.API_TOKEN, permissions, Set.of(), false);
    }

    private static GatewayRequest createRequest(Principal principal) {
        String body = "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}";
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions",
                        null,
                        Map.of("Mcp-Session-Id", List.of("host-1")),
                        body.getBytes(StandardCharsets.UTF_8),
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
    }

    private static GatewayRequest rpcRequest(String appId, Principal principal, String method) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"d1\",\"method\":\"" + method + "\",\"params\":{}}";
        return rpcBodyRequest(appId, principal, body);
    }

    private static GatewayRequest resourceReadRequest(String appId, Principal principal) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":\"r1\",\"method\":\"resources/read\","
                + "\"params\":{\"uri\":\"ui://widgets/main\"}}";
        return rpcBodyRequest(appId, principal, body);
    }

    private static GatewayRequest rpcBodyRequest(String appId, Principal principal, String body) {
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

    private static ServerStore serverStore(ServerRecord server) {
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

    private static ServerRecord server() {
        return new ServerRecord(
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
                Set.of("prompt-1"),
                Set.of(),
                1,
                1,
                1);
    }

    private static final class DiscoveryScopedService implements AppBridgeScopedMcpService {
        int toolListCalls;
        int resourceListCalls;
        int promptListCalls;
        int appReadCalls;

        @Override
        public ArrayNode listAppTools(GatewayRequest request) {
            toolListCalls++;
            ArrayNode tools = JSON.createArrayNode();
            if (!request.principal().hasPermission("tools.execute")) return tools;
            tools.addObject().put("name", "app-helper").putObject("inputSchema").put("type", "object");
            return tools;
        }

        @Override
        public ArrayNode listResources(GatewayRequest request) {
            resourceListCalls++;
            ObjectNode extensionMetadata = JSON.createObjectNode();
            ObjectNode ui = extensionMetadata.putObject(McpAppsPolicy.EXTENSION_ID);
            ui.putObject("csp").putArray("resourceDomains").add("https://static.example.com");
            ui.putArray("sandbox").add("allow-scripts");
            ObjectNode descriptor = JSON.createObjectNode()
                    .put("uri", "ui://widgets/main")
                    .put("name", "main")
                    .put("mimeType", "text/html;profile=mcp-app");
            descriptor.set("extensionMetadata", extensionMetadata);
            return JSON.createArrayNode().add(descriptor);
        }

        @Override
        public ArrayNode listPrompts(GatewayRequest request) {
            promptListCalls++;
            ArrayNode prompts = JSON.createArrayNode();
            prompts.addObject().put("name", "welcome").put("description", "Welcome prompt");
            return prompts;
        }

        @Override
        public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
            return resourceResult(uri);
        }

        @Override
        public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) {
            appReadCalls++;
            return resourceResult(uri);
        }

        private static JsonNode resourceResult(String uri) {
            ObjectNode result = JSON.createObjectNode();
            ObjectNode content = result.putArray("contents")
                    .addObject()
                    .put("uri", uri)
                    .put("mimeType", "text/html;profile=mcp-app")
                    .put("text", "<html>ok</html>");
            ObjectNode ui = content.putObject("_meta").putObject("ui");
            ui.putObject("csp").putArray("resourceDomains").add("https://static.example.com");
            ui.putArray("sandbox").add("allow-scripts");
            return result;
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new UnsupportedOperationException();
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
