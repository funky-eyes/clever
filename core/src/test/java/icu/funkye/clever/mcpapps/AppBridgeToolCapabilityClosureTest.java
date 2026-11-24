package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.RegistryMcpGatewayService;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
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

import static org.assertj.core.api.Assertions.assertThat;

class AppBridgeToolCapabilityClosureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final long NOW = 1_000_000L;

    @Test
    void serverToolsCapabilityRequiresReadAndExecuteOnTheSameTeam() throws Exception {
        ToolRecord teamATool = teamTool();
        ServerRecord server = server(teamATool.id());
        RegistryMcpGatewayService registry = new RegistryMcpGatewayService(
                new FixedRegistry(teamATool),
                null,
                disabledTasks(),
                null,
                server,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));
        InMemorySessionStore sessionStore = new InMemorySessionStore();
        McpAppsPolicy policy = new McpAppsPolicy(true);
        AppBridgeSessionService sessions = new AppBridgeSessionService(policy, sessionStore, Duration.ofMinutes(15));
        AppBridgeScopedMcpService scoped = new CapabilityScopedService(registry);
        AppBridgeApi api = new AppBridgeApi(
                TestAuthFactory.unauthenticatedOnly(),
                serverStore(server),
                policy,
                sessions,
                ignored -> scoped,
                () -> NOW);

        Principal split = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "servers.use"),
                Map.of(
                        "team-a", Set.of("tools.read"),
                        "team-b", Set.of("tools.execute")),
                Set.of("team-a", "team-b"),
                false);
        assertThat(split.hasPermission("tools.read")).isTrue();
        assertThat(split.hasPermission("tools.execute")).isTrue();
        JsonNode splitResult = initialize(api, split);
        assertThat(splitResult.path("hostCapabilities").has("serverTools")).isFalse();

        Principal closed = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of("resources.read", "servers.use"),
                Map.of("team-a", Set.of("tools.read", "tools.execute")),
                Set.of("team-a"),
                false);
        JsonNode closedResult = initialize(api, closed);
        assertThat(closedResult.path("hostCapabilities").has("serverTools")).isTrue();
    }

    private static JsonNode initialize(AppBridgeApi api, Principal principal) throws Exception {
        GatewayResponse created = api.createAuthorized(request(
                "/appbridge/sessions",
                "host-1",
                "{\"resourceUri\":\"ui://widgets/main\",\"serverId\":\"server-1\"}",
                Map.of(),
                principal));
        assertThat(created.status()).isEqualTo(201);
        String appId = JSON.readTree(created.body()).path("appSessionId").asText();
        GatewayResponse initialized = api.rpcAuthorized(request(
                "/appbridge/sessions/" + appId + "/rpc",
                "host-1",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ui/initialize\",\"params\":{"
                        + "\"protocolVersion\":\"2026-01-26\","
                        + "\"appInfo\":{\"name\":\"test-view\",\"version\":\"1.0.0\"},"
                        + "\"appCapabilities\":{}}}",
                Map.of("id", appId),
                principal));
        assertThat(initialized.status()).isEqualTo(200);
        JsonNode body = JSON.readTree(initialized.body());
        assertThat(body.has("result")).isTrue();
        return body.path("result");
    }

    private static ToolRecord teamTool() {
        ObjectNode meta = JSON.createObjectNode();
        meta.putObject("ui").putArray("visibility").add("app");
        return new ToolRecord(
                "tool-1",
                "g1",
                "team-a-helper",
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.TEAM,
                "team-a",
                "system",
                1,
                1,
                0);
    }

    private static ServerRecord server(String toolId) {
        return new ServerRecord(
                "server-1",
                "app-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                "system",
                Set.of(toolId),
                Set.of("resource-1"),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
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

    private static final class CapabilityScopedService implements AppBridgeScopedMcpService {
        private final RegistryMcpGatewayService registry;

        private CapabilityScopedService(RegistryMcpGatewayService registry) {
            this.registry = registry;
        }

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
        public ArrayNode listAppTools(GatewayRequest request) throws Exception {
            return registry.listAppTools(request);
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
        public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
            return registry.callAppTool(name, params, request);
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

    private static final class FixedRegistry implements RegistryStore {
        private final ToolRecord tool;

        private FixedRegistry(ToolRecord tool) {
            this.tool = tool;
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return List.of(gateway());
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return "g1".equals(id) ? Optional.of(gateway()) : Optional.empty();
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
            return List.of(tool);
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return List.of(tool);
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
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
            return tool.name().equals(name) ? List.of(tool) : List.of();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }

        private static GatewayRecord gateway() {
            return new GatewayRecord(
                    "g1",
                    "g1",
                    "http://example.test/mcp",
                    "streamable-http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    "system",
                    Map.of(),
                    List.of(),
                    1,
                    1,
                    0,
                    0,
                    0,
                    0);
        }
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
}
