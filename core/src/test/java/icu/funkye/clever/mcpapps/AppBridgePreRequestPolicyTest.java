package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppBridgePreRequestPolicyTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void registryAdapterRunsMcpPreRequestWithAppAudienceAndServerScope() throws Exception {
        AtomicReference<McpPreRequestContext> seen = new AtomicReference<>();
        CleverPlugin blocker = new CleverPlugin() {
            @Override
            public String name() {
                return "app-pre-request-blocker";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.MCP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                seen.set(context);
                return PluginDecision.deny("blocked by AppBridge MCP policy");
            }
        };

        try (PluginPipeline pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(blocker)), new PluginExecutionSettings(Duration.ofMillis(200), 4))) {
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    new EmptyRegistry(),
                    null,
                    disabledTasks(),
                    null,
                    server(),
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true),
                    pipeline);
            GatewayRequest request = bareRequest(principal(Set.of("resources.read", "servers.use")));

            assertThatThrownBy(() -> service.beforeAppRequest("tools/list", false, request))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("blocked by AppBridge MCP policy");
            assertThat(seen.get()).isNotNull();
            assertThat(seen.get().method()).isEqualTo("tools/list");
            assertThat(seen.get().notification()).isFalse();
            assertThat(seen.get().serverId()).isEqualTo("server-1");
            assertThat(seen.get().audience()).isEqualTo("app");
            assertThat(seen.get().subject()).isEqualTo("user-1");
        }
    }

    @Test
    void appBridgePolicyDenialStopsDiscoveryBeforeScopedDispatch() throws Exception {
        DenyingScopedService scoped = new DenyingScopedService();
        AppBridgeApi api = api(scoped);
        Principal principal = principal(Set.of("resources.read", "tools.read", "servers.use"));
        String appId = createInitialized(api, principal);
        int resourceCallsBeforeDeniedRequest = scoped.resourceListCalls;

        GatewayResponse response = api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}"));

        JsonNode error = JSON.readTree(response.body()).path("error");
        assertThat(error.path("code").asInt()).isEqualTo(-32003);
        assertThat(error.path("message").asText()).isEqualTo("blocked by app pre-request");
        assertThat(scoped.deniedPreRequestCalls).isEqualTo(1);
        assertThat(scoped.resourceListCalls).isEqualTo(resourceCallsBeforeDeniedRequest);
        assertThat(scoped.toolListCalls).isZero();
    }

    @Test
    void deniedNotificationIsDroppedBeforeCatalogRevalidation() throws Exception {
        DenyingScopedService scoped = new DenyingScopedService();
        AppBridgeApi api = api(scoped);
        Principal principal = principal(Set.of("resources.read", "servers.use"));
        String appId = createInitialized(api, principal);
        int resourceCallsBeforeDeniedNotification = scoped.resourceListCalls;

        GatewayResponse response = api.rpcAuthorized(
                rpc(appId, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{}}"));

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(scoped.deniedPreRequestCalls).isEqualTo(1);
        assertThat(scoped.resourceListCalls).isEqualTo(resourceCallsBeforeDeniedNotification);
    }

    private static AppBridgeApi api(AppBridgeScopedMcpService scoped) {
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions =
                new AppBridgeSessionService(policy, new InMemorySessionStore(), Duration.ofMinutes(15));
        return new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(), serverStore(), policy, sessions, ignored -> scoped, () -> NOW);
    }

    private static String createInitialized(AppBridgeApi api, Principal principal) throws Exception {
        GatewayResponse created = api.createAuthorized(request(
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of(),
                principal));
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
        GatewayResponse initialized = api.rpcAuthorized(
                rpc(id, principal, "{\"jsonrpc\":\"2.0\",\"method\":\"ui/notifications/initialized\",\"params\":{}}"));
        assertThat(initialized.status()).isEqualTo(202);
        return id;
    }

    private static Principal principal(Set<String> permissions) {
        return new Principal("user-1", CredentialType.API_TOKEN, permissions, Set.of(), false);
    }

    private static GatewayRequest bareRequest(Principal principal) {
        return new GatewayRequest(
                        "POST",
                        "/servers/server-1/mcp",
                        null,
                        Map.of(),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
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
                Set.of(),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static ServerStore serverStore() {
        ServerRecord server = server();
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

    private static TaskStore disabledTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long leaseUntil, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long pollIntervalMs, long now) {}

            @Override
            public void completePoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void failPoll(String id, String owner, Long nextPollAt, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    private static final class DenyingScopedService implements AppBridgeScopedMcpService {
        int deniedPreRequestCalls;
        int resourceListCalls;
        int toolListCalls;

        @Override
        public void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {
            if ("resources/list".equals(method)
                    || "resources/read".equals(method)
                    || "ui/initialize".equals(method)
                    || "ui/notifications/initialized".equals(method)) return;
            deniedPreRequestCalls++;
            throw new McpServiceException(-32003, "blocked by app pre-request");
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
            return resource(uri);
        }

        @Override
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) {
            throw new AssertionError("tool execution must not run after pre-request denial");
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

    private static final class EmptyRegistry implements RegistryStore {
        @Override
        public List<GatewayRecord> listGateways() {
            return List.of();
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return Optional.empty();
        }

        @Override
        public GatewayRecord createGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteGateway(String id) {
            return false;
        }

        @Override
        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}

        @Override
        public List<ToolRecord> listTools() {
            return List.of();
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return Optional.empty();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return List.of();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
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
