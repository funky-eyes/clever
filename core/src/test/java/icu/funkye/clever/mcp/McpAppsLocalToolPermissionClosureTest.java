package icu.funkye.clever.mcp;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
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

class McpAppsLocalToolPermissionClosureTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void localAppToolRequiresReadAndExecuteOnTheSameTeamForDiscoveryAndCall() throws Exception {
        LocalToolRecord tool = localTeamTool();
        RegistryMcpGatewayService service = service(tool);
        ObjectNode params = JSON.createObjectNode();
        params.set("arguments", JSON.createObjectNode());

        Principal readAExecuteB = principal(Map.of(
                "team-a", Set.of("tools.read"),
                "team-b", Set.of("tools.execute")));
        assertThat(readAExecuteB.hasPermission("tools.read")).isTrue();
        assertThat(readAExecuteB.hasPermission("tools.execute")).isTrue();
        assertThat(service.listAppTools(request(readAExecuteB))).isEmpty();
        assertUnknown(service, params, readAExecuteB);

        Principal executeAReadB = principal(Map.of(
                "team-a", Set.of("tools.execute"),
                "team-b", Set.of("tools.read")));
        assertThat(executeAReadB.hasPermission("tools.read")).isTrue();
        assertThat(executeAReadB.hasPermission("tools.execute")).isTrue();
        assertThat(service.listAppTools(request(executeAReadB))).isEmpty();
        assertUnknown(service, params, executeAReadB);

        Principal closed = principal(Map.of("team-a", Set.of("tools.read", "tools.execute")));
        ArrayNode visible = service.listAppTools(request(closed));
        assertThat(visible).hasSize(1);
        assertThat(visible.get(0).path("name").asText()).isEqualTo(tool.name());
        assertThatThrownBy(() -> service.callAppTool(tool.name(), params, request(closed)))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("Local Tool runtime is unavailable");
    }

    private static void assertUnknown(RegistryMcpGatewayService service, ObjectNode params, Principal principal) {
        assertThatThrownBy(() -> service.callAppTool("local-team-a", params, request(principal)))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    private static RegistryMcpGatewayService service(LocalToolRecord tool) {
        return new RegistryMcpGatewayService(
                emptyRegistry(),
                null,
                disabledTasks(),
                null,
                server(tool.id()),
                fixedCatalog(tool),
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(true));
    }

    private static LocalToolRecord localTeamTool() {
        ObjectNode extensionMetadata = JSON.createObjectNode();
        extensionMetadata
                .putObject(McpAppsPolicy.EXTENSION_ID)
                .putArray("visibility")
                .add("app");
        return new LocalToolRecord(
                "local-1",
                "local-team-a",
                null,
                "https://example.test/tool",
                "POST",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                extensionMetadata,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                2_000L,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                true,
                Visibility.TEAM,
                "team-a",
                "system",
                1,
                1,
                0);
    }

    private static Principal principal(Map<String, Set<String>> teamPermissions) {
        return new Principal(
                "user-1",
                CredentialType.API_TOKEN,
                Set.of(),
                teamPermissions,
                Set.copyOf(teamPermissions.keySet()),
                false);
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
                Set.of(),
                Set.of(),
                Set.of(),
                1,
                1,
                1);
    }

    private static GatewayRequest request(Principal principal) {
        return new GatewayRequest(
                        "POST",
                        "/appbridge/sessions/bridge-1/rpc",
                        null,
                        Map.of(),
                        new byte[0],
                        new InetSocketAddress("127.0.0.1", 1234))
                .withPrincipal(principal);
    }

    private static LocalCatalogStore fixedCatalog(LocalToolRecord tool) {
        return new LocalCatalogStore() {
            @Override
            public List<LocalToolRecord> listTools(boolean includeInactive) {
                return List.of(tool);
            }

            @Override
            public Optional<LocalToolRecord> getTool(String id) {
                return tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
            }

            @Override
            public Optional<LocalToolRecord> findToolByName(String name) {
                return tool.name().equals(name) ? Optional.of(tool) : Optional.empty();
            }

            @Override
            public LocalToolRecord createTool(LocalToolRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LocalToolRecord updateTool(LocalToolRecord value, long expectedVersion) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean deleteTool(String id) {
                return false;
            }

            @Override
            public List<LocalResourceRecord> listResources(boolean includeInactive) {
                return List.of();
            }

            @Override
            public Optional<LocalResourceRecord> getResource(String id) {
                return Optional.empty();
            }

            @Override
            public Optional<LocalResourceRecord> findResourceByUri(String uri) {
                return Optional.empty();
            }

            @Override
            public LocalResourceRecord createResource(LocalResourceRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LocalResourceRecord updateResource(LocalResourceRecord value, long expectedVersion) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean deleteResource(String id) {
                return false;
            }

            @Override
            public List<LocalPromptRecord> listPrompts(boolean includeInactive) {
                return List.of();
            }

            @Override
            public Optional<LocalPromptRecord> getPrompt(String id) {
                return Optional.empty();
            }

            @Override
            public Optional<LocalPromptRecord> findPromptByName(String name) {
                return Optional.empty();
            }

            @Override
            public LocalPromptRecord createPrompt(LocalPromptRecord value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public LocalPromptRecord updatePrompt(LocalPromptRecord value, long expectedVersion) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean deletePrompt(String id) {
                return false;
            }
        };
    }

    private static RegistryStore emptyRegistry() {
        return new RegistryStore() {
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
                    String gatewayId,
                    List<ToolRecord> tools,
                    List<ResourceRecord> resources,
                    List<PromptRecord> prompts) {}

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
}
