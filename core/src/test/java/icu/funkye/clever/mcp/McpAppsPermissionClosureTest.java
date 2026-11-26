package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsPermissionClosureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void appDiscoveryAndExecutionIntersectAudienceWithVirtualServerScope() throws Exception {
        ToolRecord appTool = tool("app-tool", "app-helper", "app");
        ToolRecord modelTool = tool("model-tool", "model-helper", "model");
        FixedRegistry registry = new FixedRegistry(List.of(appTool, modelTool));
        ServerRecord server = server(Set.of(appTool.id(), modelTool.id()));
        RegistryMcpGatewayService service = service(registry, server);
        GatewayRequest request = request();

        ArrayNode appTools = service.listAppTools(request);
        assertThat(appTools).hasSize(1);
        assertThat(appTools.get(0).path("name").asText()).isEqualTo("app-helper");

        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());
        assertThatThrownBy(() -> service.callAppTool("model-helper", params, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");

        RegistryMcpGatewayService outsideServer = service(registry, server(Set.of(modelTool.id())));
        assertThat(outsideServer.listAppTools(request)).isEmpty();
        assertThatThrownBy(() -> outsideServer.callAppTool("app-helper", params, request))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    @Test
    void appDiscoveryAndExecutionCannotCombinePermissionsFromDifferentTeams() throws Exception {
        ToolRecord teamATool = teamTool("team-a-tool", "team-a-helper", "team-a");
        FixedRegistry registry = new FixedRegistry(List.of(teamATool));
        RegistryMcpGatewayService service = service(registry, server(Set.of(teamATool.id())));
        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());

        Principal readAExecuteB = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of(),
                Map.of(
                        "team-a", Set.of("tools.read"),
                        "team-b", Set.of("tools.execute")),
                Set.of("team-a", "team-b"),
                false);
        assertThat(readAExecuteB.hasPermission("tools.read")).isTrue();
        assertThat(readAExecuteB.hasPermission("tools.execute")).isTrue();
        GatewayRequest readAExecuteBRequest = request(readAExecuteB);
        assertThat(service.listAppTools(readAExecuteBRequest)).isEmpty();
        assertThatThrownBy(() -> service.callAppTool("team-a-helper", params, readAExecuteBRequest))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");

        Principal executeAReadB = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of(),
                Map.of(
                        "team-a", Set.of("tools.execute"),
                        "team-b", Set.of("tools.read")),
                Set.of("team-a", "team-b"),
                false);
        assertThat(executeAReadB.hasPermission("tools.read")).isTrue();
        assertThat(executeAReadB.hasPermission("tools.execute")).isTrue();
        GatewayRequest executeAReadBRequest = request(executeAReadB);
        assertThat(service.listAppTools(executeAReadBRequest)).isEmpty();
        assertThatThrownBy(() -> service.callAppTool("team-a-helper", params, executeAReadBRequest))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");

        Principal closed = new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of(),
                Map.of("team-a", Set.of("tools.read", "tools.execute")),
                Set.of("team-a"),
                false);
        ArrayNode callable = service.listAppTools(request(closed));
        assertThat(callable).hasSize(1);
        assertThat(callable.get(0).path("name").asText()).isEqualTo("team-a-helper");
    }

    @Test
    void disabledGatewayCannotReenterAppAudienceThroughExactResolution() throws Exception {
        ToolRecord appTool = tool("app-tool", "app-helper", "app");
        FixedRegistry registry = new FixedRegistry(List.of(appTool), false);
        RegistryMcpGatewayService service = service(registry, server(Set.of(appTool.id())));
        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());

        assertThat(service.listAppTools(request())).isEmpty();
        assertThatThrownBy(() -> service.callAppTool("app-helper", params, request()))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    private static RegistryMcpGatewayService service(RegistryStore registry, ServerRecord server) {
        return new RegistryMcpGatewayService(
                registry,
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
    }

    private static ToolRecord tool(String id, String name, String audience) throws Exception {
        ObjectNode meta = (ObjectNode) JSON.readTree("{\"ui\":{\"visibility\":[\"" + audience + "\"]}}");
        return new ToolRecord(
                id,
                "g1",
                name,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.PUBLIC,
                null,
                "system",
                1,
                1,
                0);
    }

    private static ToolRecord teamTool(String id, String name, String teamId) throws Exception {
        ObjectNode meta = (ObjectNode) JSON.readTree("{\"ui\":{\"visibility\":[\"app\"]}}");
        return new ToolRecord(
                id,
                "g1",
                name,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                meta,
                true,
                Visibility.TEAM,
                teamId,
                "system",
                1,
                1,
                0);
    }

    private static ServerRecord server(Set<String> toolIds) {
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
                toolIds,
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static GatewayRequest request() {
        return request(Principal.bootstrap());
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest(
                        "POST",
                        "/servers/server-1/mcp",
                        null,
                        Map.of(),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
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

    private static final class FixedRegistry implements RegistryStore {
        private final List<ToolRecord> tools;
        private final boolean gatewayEnabled;

        FixedRegistry(List<ToolRecord> tools) {
            this(tools, true);
        }

        FixedRegistry(List<ToolRecord> tools, boolean gatewayEnabled) {
            this.tools = List.copyOf(tools);
            this.gatewayEnabled = gatewayEnabled;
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
            return tools;
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return tools;
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tools.stream().filter(tool -> tool.id().equals(id)).findFirst();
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
            return tools.stream().filter(tool -> tool.name().equals(name)).toList();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }

        private GatewayRecord gateway() {
            return new GatewayRecord(
                    "g1",
                    "g1",
                    "http://example.test/mcp",
                    "streamable-http",
                    "open",
                    null,
                    gatewayEnabled,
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
}
