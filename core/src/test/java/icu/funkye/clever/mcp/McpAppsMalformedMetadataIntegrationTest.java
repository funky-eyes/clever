package icu.funkye.clever.mcp;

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
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsMalformedMetadataIntegrationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void invalidFederatedUiMetadataIsHiddenFromBothAudiencesAndCannotBeInvoked() throws Exception {
        for (String metadataJson : List.of(
                "{\"ui\":\"not-an-object\"}",
                "{\"ui\":{\"visibility\":[\"model\",\"app\"],\"resourceUri\":\"https://example.test/widget\"}}",
                "{\"ui\":{\"visibility\":[\"model\",\"app\"],\"resourceUri\":null},\"ui/resourceUri\":\"ui://widgets/legacy\"}",
                "{\"ui\":{\"visibility\":[\"model\",\"app\"],\"resourceUri\":\"\"},\"ui/resourceUri\":\"ui://widgets/legacy\"}",
                "{\"ui\":{\"visibility\":[\"model\",\"app\"],\"csp\":{\"connectDomains\":[\"https://api.example.test\"]}}}",
                "{\"ui\":{\"visibility\":[\"model\",\"app\"],\"permissions\":{\"camera\":{}}}}")) {
            ObjectNode malformedMeta = (ObjectNode) JSON.readTree(metadataJson);
            ToolRecord tool = new ToolRecord(
                    "t1",
                    "g1",
                    "malformed-ui-tool",
                    null,
                    JSON.createObjectNode().put("type", "object"),
                    null,
                    null,
                    malformedMeta,
                    true,
                    Visibility.PRIVATE,
                    null,
                    "bootstrap",
                    1,
                    1,
                    0);
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    registry(tool),
                    null,
                    disabledTasks(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(true));
            GatewayRequest request = new GatewayRequest(
                            "POST",
                            "/appbridge/sessions/bridge-1/rpc",
                            null,
                            Map.of(),
                            new byte[0],
                            new InetSocketAddress("127.0.0.1", 1234))
                    .withPrincipal(Principal.bootstrap());

            assertThat(service.listTools(request)).as(metadataJson).isEmpty();
            assertThat(service.listAppTools(request)).as(metadataJson).isEmpty();

            ObjectNode params = JSON.createObjectNode().put("name", tool.name());
            params.set("arguments", JSON.createObjectNode());
            assertUnknown(metadataJson, () -> service.callTool(tool.name(), params, request));
            assertUnknown(metadataJson, () -> service.callAppTool(tool.name(), params, request));
        }
    }

    private static void assertUnknown(String description, ThrowingCall call) {
        assertThatThrownBy(call::invoke)
                .as(description)
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown tool");
    }

    private static RegistryStore registry(ToolRecord tool) {
        GatewayRecord gateway = new GatewayRecord(
                "g1",
                "gateway",
                "http://example.test/mcp",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Map.of(),
                List.of(),
                1,
                1,
                0,
                1,
                0,
                0);
        return new RegistryStore() {
            @Override
            public List<GatewayRecord> listGateways() {
                return List.of(gateway);
            }

            @Override
            public Optional<GatewayRecord> getGateway(String id) {
                return gateway.id().equals(id) ? Optional.of(gateway) : Optional.empty();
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

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke() throws Exception;
    }
}
